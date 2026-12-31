package imsng.player_to_player.client.session;

import com.google.gson.JsonObject;
import imsng.player_to_player.client.boot.ClientBootstrap;
import imsng.player_to_player.client.group.GroupHost;
import imsng.player_to_player.client.group.LocalWorldLauncher;
import imsng.player_to_player.client.group.MergeClient;
import imsng.player_to_player.client.group.SecondaryJoiner;
import imsng.player_to_player.client.group.WorldSwitcher;
import imsng.player_to_player.client.net.PortSyncClient;
import imsng.player_to_player.client.env.EnvironmentPreflightClient;
import imsng.player_to_player.runtime.WorkerProcess;
import imsng.player_to_player.compute.ComputeScore;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.config.WorldConfig;
import imsng.player_to_player.core.ClientRole;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.ChatRelay;
import imsng.player_to_player.group.CommandRelayClient;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.group.GroupHandoffPreparation;
import imsng.player_to_player.group.HandoffInbox;
import imsng.player_to_player.group.ExitTransactionClient;
import imsng.player_to_player.group.LocalPermissions;
import imsng.player_to_player.group.PlayerDataClient;
import imsng.player_to_player.group.PearlHandoff;
import imsng.player_to_player.group.PortalPreloader;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.p2p.NatInfo;
import imsng.player_to_player.p2p.P2PSessions;
import imsng.player_to_player.p2p.RelayConnector;
import imsng.player_to_player.util.DiagnosticThrottle;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 世界会话（客户端侧，对应规范"玩家加入世界"事件的完整客户端流程；
 * DESIGN.md 第 2/4/7 节）。由 {@link ClientBootstrap} 的 JOIN/DISCONNECT 钩子开合：
 * <ol>
 *   <li>解析目标服务端 IP（单人世界/本地联机没有 P2P 服务端，直接跳过）；</li>
 *   <li>连接服务端控制端口并 HELLO 握手（version, clientId=玩家 UUID, playerName,
 *       mode, compute（就绪则带上，最多等 20 秒）, nat）；</li>
 *   <li>按 HELLO_ACK 下发的世界名建立 {@code <IP>+<世界名>} 世界文件夹与世界配置；</li>
 *   <li>核对登录前已同步的主副角色环境并启动在线更新。独立中转只提供文件块，
 *       清单和准入版本始终由中心确认（见 {@link EnvironmentPreflightClient}）；</li>
 *   <li>挂接 P2P 撮合处理器（P2P_ENDPOINT_EXCHANGE）并上报算力（COMPUTE_REPORT）。</li>
 * </ol>
 * <p>
 * 线程模型：onJoin 在客户端主线程被调，立刻转交 {@link ThreadPools#io()} 全程后台执行，
 * 绝不阻塞渲染；onLeave 关闭控制连接与全部 P2P 会话（异步安全）。
 * 静态单例会话，open/close 幂等。
 */
public final class WorldSession {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/session");

    /** HELLO 前等待算力检测结果的最长时间（秒）；超时则不携带算力信息降级握手。 */
    private static final long COMPUTE_WAIT_SECONDS = 20;

    /**
     * 会话锁：把 {代数校验 + controlClient 发布} 与 onLeave 的
     * {generation++ + 摘取关闭} 两组复合操作各自原子化（竞态时序见 openSession 内注释）。
     */
    private static final Object SESSION_LOCK = new Object();

    /** 当前活跃会话的控制客户端；null = 无会话。读写均在 {@link #SESSION_LOCK} 内。 */
    private static volatile ControlClient controlClient;
    private static volatile RuntimeReporter reporter;
    private static volatile boolean automaticRecovery;
    private static final imsng.player_to_player.group.SecondaryRecoveryWindow<ControlConnection> RECOVERY =
            new imsng.player_to_player.group.SecondaryRecoveryWindow<>(System::nanoTime);

    /** 退出事务断线重连所需的物理服会话身份；均在 SESSION_LOCK 内读写。 */
    private static String sessionHost;
    /** 本次会话实际使用的控制端口（服务端同步/本地配置回退）；耐久退出重连复用。 */
    private static int sessionControlPort;
    private static UUID sessionPlayerId;
    private static String sessionPlayerName;
    /** 只在中心已确认关联原版登录后保存。仅用于本代退出重连，不写磁盘、不复制到计算服。 */
    private static UUID sessionExitBinding;
    /** 由登录预检绑定版本的中心游戏设置，只供独立 worker 生成受控 server.properties。 */
    private static volatile java.util.Map<String, String> runtimeProperties = java.util.Map.of();

    public static java.util.Map<String, String> runtimeProperties() { return runtimeProperties; }

    /**
     * 会话代数：快速离开再加入时，旧的后台建连/重试流程据此发现自己已过期。
     * 写入在 {@link #SESSION_LOCK} 内；保留 volatile 供重试循环无锁读取
     * （读到瞬时旧值最多多跑一轮判断，不影响正确性）。
     */
    private static volatile long generation;

    private WorldSession() {
    }

    /** 后台准备任务在投递切换前后均验证连接，旧世界迟到任务不得切走新世界。 */
    public static boolean isCurrentConnection(ControlConnection conn) {
        // 合并处理器可能持有 MergeClient.class 调用此方法；只读volatile快照，
        // 避免与拆除期间 SESSION_LOCK→MergeClient.reset 的锁顺序形成环。
        ControlClient active = controlClient;
        return conn != null && conn.isOpen() && active != null && active.connection() == conn;
    }

    /** 面板仅允许使用已登录的当前控制会话，不能自建连接或绕过切服代次。 */
    public static ControlConnection monitorConnection() {
        var active = controlClient;
        var connection = active == null ? null : active.connection();
        return isCurrentConnection(connection) && pendingSplit == null && !ClientExitCoordinator.isActive()
                ? connection : null;
    }

    // ------------------------------------------------------------------ 加入

    /** 分离等待只属于当前物理服会话；迟到通知不能把其他世界切走。 */
    private static volatile UUID pendingSplit;
    /** 只有明确要求源组重载的分离才能复用本机 worker；普通晋升/退出不得借此重连旧主。 */
    private static volatile UUID pendingSourceReload;
    private static volatile long pendingSplitDeadline;
    private static final GroupHandoffPreparation HANDOFF_PREPARATION = new GroupHandoffPreparation();
    private static final HandoffInbox<ControlConnection> HANDOFFS = new HandoffInbox<>();
    private static final DiagnosticThrottle REJECTED_HANDOFF = new DiagnosticThrottle(30);

    private static void clearPendingTransition() {
        pendingSplit = null;
        pendingSourceReload = null;
        HANDOFF_PREPARATION.clear();
    }

    /**
     * 原版 disconnect 会调用 dropAllTasks 和 runAllTasks。这里借 execute 尽早唤醒，
     * 通知本身始终留在控制会话中，不能因旧游戏世界清理或第三方模组的退服回调而丢失。
     */
    private static void submitHandoff(ControlConnection conn, Runnable action) {
        var outcome = HANDOFFS.offer(conn, () -> {
            if (!isCurrentConnection(conn)) return;
            try {
                action.run();
            } catch (RuntimeException error) {
                // 不能带着一半的切换状态继续激活后续角色，沿用断线保存和重新接入流程。
                LOGGER.error("交接通知执行失败，终止本次控制连接", error);
                conn.close();
            }
        });
        if (outcome == HandoffInbox.Offer.WAKE) Minecraft.getInstance().execute(WorldSession::drainHandoffs);
        else if (outcome == HandoffInbox.Offer.FULL) {
            LOGGER.warn("[P2P-DIAG] event=handoff_overflow 交接通知积压，停止当前控制会话");
            conn.close();
        }
    }

    /** 断开的连接无法通过 isCurrentConnection。保留原来的连接身份和代数检查，优先结束等待。 */
    private static void disconnected(ControlConnection conn, long expectedGeneration) {
        if (HANDOFFS.disconnected(conn, () -> controlLost(conn, expectedGeneration)))
            Minecraft.getInstance().execute(WorldSession::drainHandoffs);
    }

    private static void drainHandoffs() {
        if (!WorldSwitcher.isSwitching()) HANDOFFS.drain();
    }

    private static void handleSplitPrepare(ControlConnection conn, ControlMessage message) {
        if (!isCurrentConnection(conn)) return;
        UUID id;
        UUID source;
        try {
            id = UUID.fromString(JsonUtil.getString(message.json(), "splitId", ""));
            source = UUID.fromString(JsonUtil.getString(message.json(), "groupId", ""));
        } catch (IllegalArgumentException invalid) { return; }
        String reason = JsonUtil.getString(message.json(), "reason", "");
        boolean primaryLost = "primary_lost".equals(reason);
        boolean primaryExit = primaryLost || "primary_exit".equals(reason);
        boolean reloadSource = JsonUtil.getBoolean(message.json(), "reloadSource", false);
        Minecraft client = Minecraft.getInstance();
        submitHandoff(conn, () -> {
            NodeContext context = NodeContext.get();
            if (primaryExit) {
                if (!isCurrentConnection(conn)) return;
                boolean accepted = false;
                try {
                    // ConnectScreen 的半登录连接由原版界面管理，level=null 时切走界面
                    // 不会取消它；先拒绝本轮，让 EXIT_BEGIN 重试等待登录完成。已完成的
                    // 普通分离等待也没有 level，但允许同源退出接替；同一退出重试幂等 ACK。
                    // 突发断线时旧游戏通道可能先于控制通知关闭。只接受本次成功 JOIN 的
                    // 原组，不能让旧服的迟到消息从主菜单或另一个登录界面拉回玩家。
                    boolean sameWait = id.equals(pendingSplit) && HANDOFF_PREPARATION.isPrepared();
                    // 游戏隧道可能先断。旧主通过退出专线交回最终数据时，和突发失联一样，
                    // 只有本次成功加入且未主动离开的成员才可以从等待页转入交接。
                    boolean waiting = pendingSplit == null && recoveryReady(conn, source)
                            && RECOVERY.waiting() && !leftDisconnectScreen(client);
                    boolean canPrepare = primaryLost
                            ? sameWait || waiting || (pendingSplit == null && recoveryReady(conn, source) && client.level != null)
                            : client.level != null || HANDOFF_PREPARATION.isPrepared() || waiting;
                    if (context.clientRole() == ClientRole.SECONDARY && source.equals(context.groupId()) && canPrepare) {
                        accepted = HANDOFF_PREPARATION.prepare(id, source, () -> {
                            RECOVERY.clear();
                            pendingSplit = id;
                            pendingSourceReload = null;
                            pendingSplitDeadline = System.currentTimeMillis() + 180_000;
                            SwitchTelemetry.begin(reason, id.toString());
                            // 必须先在切换作用域内断开旧游戏连接，保留中心控制会话；
                            // ACK 之后旧主才可停服，不能让普通 DISCONNECT 抢先拆掉本会话。
                            WorldSwitcher.disconnectForSwitchNow(client);
                            client.setScreen(new JoinProgressScreen());
                        });
                    }
                } catch (RuntimeException failure) {
                    clearPendingTransition();
                    LOGGER.warn("主客户端退出交接准备失败，尚未允许原主停服", failure);
                }
                if (!isCurrentConnection(conn)) return;
                // EXIT_BEGIN 可重复询问；记录实际拒绝条件，已确认的重放由同一事务的计时日志覆盖。
                if (!accepted) {
                    long skipped = REJECTED_HANDOFF.sample();
                    if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=handoff_rejected tx={} source={} group={} "
                                    + "role={} has_level={} prepared={} suppressed={}",
                            id, source, context.groupId(), context.clientRole(), client.level != null,
                            HANDOFF_PREPARATION.isPrepared(), skipped);
                }
                JsonObject acknowledgement = new JsonObject();
                acknowledgement.addProperty("accepted", accepted);
                acknowledgement.addProperty("splitId", id.toString());
                acknowledgement.addProperty("groupId", source.toString());
                conn.send(message.reply(MessageType.SPLIT_PREPARE, acknowledgement, null));
                return;
            }
            // 完整加载岛相连时，中心会要求源组全部玩家暂离，连原主的游戏连接也要关闭。
            // 原主只能关闭其当前 worker 对应的游戏连接；计算进程和中心连接仍负责最终
            // 写回/排空，不能误走退出或再次创建一个写者。普通分离仍只通知副客户端。
            boolean sourcePrimary = reloadSource && context.clientRole() == ClientRole.PRIMARY
                    && source.equals(context.clientId()) && WorkerProcess.isManagedWorld()
                    && source.equals(WorkerProcess.activeGroupId()) && WorkerProcess.connection() == conn
                    && !ClientExitCoordinator.isActive();
            if (!isCurrentConnection(conn)
                    || (context.clientRole() != ClientRole.SECONDARY && !sourcePrimary)
                    || !source.equals(context.groupId()) || id.equals(pendingSplit)) return;
            HANDOFF_PREPARATION.prepareSplit(id, source, () -> {
                RECOVERY.clear();
                pendingSplit = id;
                pendingSourceReload = sourcePrimary ? id : null;
                pendingSplitDeadline = System.currentTimeMillis() + 180_000;
                SwitchTelemetry.begin("split", id.toString());
                // 普通分离关闭离组成员；源组重载还包括原主与留组成员。所有被通知的
                // 玩家都先撤销 PLAYER 票据，避免等待新主就绪的循环依赖。
                // 与退出使用同一状态机，迟到的普通分离不能覆盖更优先的退出等待。
                WorldSwitcher.disconnectForSwitchNow(client);
                client.setScreen(new JoinProgressScreen());
            });
        });
    }

    static boolean recoveryReady(ControlConnection conn, UUID group) {
        return automaticRecovery && isCurrentConnection(conn) && RECOVERY.eligible(conn, group);
    }

    /** 暂停菜单的退出和关闭窗口都属于用户意图，不能在主端随后崩溃时擅自重连。 */
    static void manualLeave() { RECOVERY.clear(); }

    private static boolean leftDisconnectScreen(Minecraft client) {
        return client.screen instanceof net.minecraft.client.gui.screens.TitleScreen
                || client.screen instanceof net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen
                || client.screen instanceof net.minecraft.client.gui.screens.ConnectScreen;
    }

    /** 即使控制连接或服务端通知丢失，等待界面也有明确失败终点。 */
    static void tickPendingSplit(Minecraft client) {
        // 即使原版清空了唤醒任务，下一次正常渲染刻也能继续交接，且不会重复执行。
        drainHandoffs();
        ControlConnection expired = RECOVERY.dismiss(leftDisconnectScreen(client));
        if (expired != null) teardownSession(expired);
        RuntimeReporter current = reporter;
        if (current != null && pendingSplit == null && (client.level != null || RECOVERY.waiting())
                && !ClientExitCoordinator.isActive()) current.tick();
        if (pendingSplit != null && System.currentTimeMillis() > pendingSplitDeadline) {
            LOGGER.warn("[P2P-DIAG] event=handoff_timeout tx={} group={}", pendingSplit, NodeContext.get().groupId());
            transitionFailed(null, "等待组世界交接超时，请稍后重新连接。");
        }
    }

    public static void cancelWaiting() {
        Minecraft client = Minecraft.getInstance();
        LOGGER.info("[P2P-DIAG] event=switch_cancelled generation={} tx={}", generation, pendingSplit);
        clearPendingTransition();
        teardownSession();
        if (client.level != null) {
            client.level.disconnect();
            client.disconnect();
        }
        client.setScreen(new net.minecraft.client.gui.screens.TitleScreen());
    }

    /** 失败仅结束本客户端会话，不在提交结果不明时恢复旧世界写者。 */
    private static void controlLost(ControlConnection conn, long expectedGeneration) {
        ControlClient current = controlClient;
        if (expectedGeneration != generation || current == null || !current.ownsConnection(conn)
                || ClientExitCoordinator.isActive()) return;
        Minecraft client = Minecraft.getInstance();
        var screen = new net.minecraft.client.gui.screens.DisconnectedScreen(
                new net.minecraft.client.gui.screens.TitleScreen(),
                net.minecraft.network.chat.Component.literal("中心连接已断开"),
                net.minecraft.network.chat.Component.literal("与中心服的连接已中断，请重新加入。"));
        if (WorkerProcess.connection() == conn && WorkerProcess.isManagedWorld()) {
            // 先保留最终数据再销毁计算服。切换中的短暂旁路不能触发普通清理。
            ClientExitCoordinator.interceptDisconnect(client, screen);
            return;
        }
        teardownSession();
        if (client.level != null) {
            client.level.disconnect();
            client.disconnect();
        }
        client.setScreen(screen);
    }

    /** 已交权旧主的停服失败可能发生在切换角色之前。只清理属于本次提交的会话，不恢复旧写权。 */
    public static void committedRedirectFailed(ControlConnection conn, UUID transaction) {
        if (!isCurrentConnection(conn) || WorkerProcess.isManagedWorld()) return;
        boolean failedStop = WorkerProcess.retirementFailed(conn, transaction);
        if (!failedStop && NodeContext.get().clientRole() != ClientRole.SECONDARY) return;
        Minecraft client = Minecraft.getInstance();
        teardownSession(conn);
        if (client.level != null) {
            client.level.disconnect();
            client.disconnect();
        }
        client.setScreen(new net.minecraft.client.gui.screens.DisconnectedScreen(
                new net.minecraft.client.gui.screens.TitleScreen(),
                net.minecraft.network.chat.Component.literal("无法进入新主客户端"),
                net.minecraft.network.chat.Component.literal(failedStop
                        ? "组已完成交接，但旧计算服未能正常停止。请等待回收完成后重新加入。"
                        : "组已完成交接，但连接新主客户端失败，请重新加入。")));
    }

    public static void transitionFailed(ControlConnection conn, String reason) {
        transitionFailed(conn, reason, generation);
    }

    /** 把失败绑定到发起操作的会话代数，排队期间重连也不得关闭新会话。 */
    private static void transitionFailed(ControlConnection conn, String reason, long expectedGeneration) {
        Minecraft client = Minecraft.getInstance();
        client.execute(() -> {
            if (expectedGeneration != generation) return;
            // 准备落点期间中心连接也可能断开。此时仍需回收本次启动的计算进程，
            // 只校验会话归属；新连接或新一代会话不受旧失败回调影响。
            ControlClient active = controlClient;
            if (conn != null && (active == null || !active.ownsConnection(conn))) return;
            // 已经进入目标世界后不接受迟到准备错误；实际断开错误由原版网络界面呈现。
            ServerData currentServer = client.getCurrentServer();
            boolean inGroupWorld = client.isLocalServer() || (currentServer != null
                    && WorldSwitcher.isTunnel(currentServer));
            if (client.level != null && inGroupWorld
                    && !(client.screen instanceof JoinProgressScreen)) return;
            // reason 可能来自远端，保持界面提示原样，日志仅关联本次失败上下文。
            LOGGER.warn("[P2P-DIAG] event=switch_failed generation={} tx={} group={} role={} worker_running={}",
                    expectedGeneration, pendingSplit, NodeContext.get().groupId(),
                    NodeContext.get().clientRole(), WorkerProcess.isRunning());
            clearPendingTransition();
            teardownSession();
            if (client.level != null) {
                client.level.disconnect();
                client.disconnect();
            }
            client.setScreen(new net.minecraft.client.gui.screens.DisconnectedScreen(
                    new net.minecraft.client.gui.screens.TitleScreen(),
                    net.minecraft.network.chat.Component.literal("无法完成世界交接"),
                    net.minecraft.network.chat.Component.literal(reason)));
        });
    }

    /** 加入世界（客户端主线程回调；立即转后台）。 */
    public static void onJoin(Minecraft client, net.minecraft.network.Connection game) {
        // 其他模组也可能不经主菜单直接切服，旧的候选窗口在任何下一次 JOIN 时都应关闭。
        ControlConnection abandoned = RECOVERY.dismiss(true);
        if (abandoned != null) teardownSession(abandoned);
        RECOVERY.clear();
        // 单人/本地联机世界没有 P2P 服务端可连，直接忽略。
        // 注意主客户端自己的本地组世界也命中 isLocalServer —— 正确：它的会话
        // 早在加入物理服务端时就建立了，切换期间被切换旗标保住，无需重建。
        ServerData serverData = client.getCurrentServer();
        WorldSwitcher.bindGroupGame(null);
        if (serverData == null || client.isLocalServer()) {
            if (WorkerProcess.isRunning()) {
                clearPendingTransition();
                SwitchTelemetry.joined();
            }
            LOGGER.info("单人或本地联机世界，P2P 会话不启动");
            return;
        }
        String rawAddress = serverData.ip != null ? serverData.ip : "";
        // 副客户端经 127.0.0.1 隧道口连接主客户端（Phase 2）：这是组内连接，
        // 与物理服务端的会话仍然活跃，绝不能对隧道口再开一个会话
        int bridgePort = WorldSwitcher.matchingTunnelPort(serverData);
        if (bridgePort > 0) {
            WorldSwitcher.bindGroupGame(game);
            MergeClient.joined(bridgePort);
            UUID transaction = pendingSplit;
            clearPendingTransition();
            SwitchTelemetry.joined();
            NodeContext context = NodeContext.get();
            ControlConnection worker = WorkerProcess.connection();
            UUID group = context.groupId();
            if (context.clientRole() == ClientRole.PRIMARY && group != null && group.equals(context.clientId())
                    && isCurrentConnection(worker) && !ClientExitCoordinator.isActive()) {
                GroupHost.onHostJoined(worker, group, bridgePort);
            }
            if (context.clientRole() == ClientRole.SECONDARY) {
                ControlClient active = controlClient;
                if (active != null) {
                    if (automaticRecovery) RECOVERY.joined(active.connection(), game, group);
                    prewarmSecondary(active.connection(), context);
                }
            }
            LOGGER.info("[P2P-DIAG] event=group_joined generation={} tx={} client={} group={} role={}",
                    generation, transaction, context.clientId(), group, context.clientRole());
            return;
        }
        // 普通/旧版服务器没有环境登录查询，不能猜测其 25580 端口，更不能盖住正常游戏界面。
        if (EnvironmentPreflightClient.preparedFor(rawAddress) == null) {
            LOGGER.debug("此连接没有 P2P 环境预检票据，保留普通服务器行为");
            return;
        }
        // 玩家身份：clientId 使用玩家 UUID（规范；服务端/中转端才用随机 UUID）
        UUID playerId = client.getUser().getProfileId();
        String playerName = client.getUser().getName();

        // 物理服加入：开启新一代端口等待。服务端会在收到本端的频道注册包后，
        // 经 MC 自定义通道下发它实际绑定的 controlPort/relayPort（见 PortSyncClient）；
        // 本方法仍在主线程，真正的等待发生在下面的 join-flow 阻塞线程里。
        // 注意必须在 SESSION_LOCK 的代数自增之后开启：旧 join-flow 若因新加入而
        // 从等待中返回，必须能看到"自己的代数已过期"，从而不再配置中转/建连。
        long myGeneration;
        synchronized (SESSION_LOCK) {
            // 代数自增与 onLeave 的"++并摘取关闭"同锁，使 openSession 的
            // "校验代数+发布连接"能与离开流程严格互斥
            WorldSwitcher.rememberDestination(serverData);
            myGeneration = ++generation;
        }
        PortSyncClient.beginJoin();
        // 只在有预检结果的原版物理服 JOIN 时配对一次。两条消息可按任意顺序到达；
        // 启用 PLAY 核验时中心也用它确认控制连接身份。切换组时绝不交给计算子进程。
        UUID binding = UUID.randomUUID();
        try {
            net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking.send(
                    new imsng.player_to_player.netproto.MonitorLoginPacket(binding));
        } catch (RuntimeException unavailable) {
            LOGGER.debug("本次物理服登录配对未发送，要求配对的中心将拒绝 HELLO");
        }
        SwitchTelemetry.begin("join", Long.toString(myGeneration));
        client.setScreen(new JoinProgressScreen());
        // 加入流程是一条长工作流（环境同步/角色申请/本地存档准备，含 .join() 等待 io 池上的
        // 子任务）：走专用阻塞线程，避免"池内任务等池内任务"占用名额（见 ThreadPools#startBlocking）
        ThreadPools.startBlocking("join-flow", () -> openSession(myGeneration, rawAddress, playerId, playerName, binding));
    }

    /** 离开世界；Fabric 的 channelInactive 回调也可能直接来自 Netty 线程。 */
    public static void onLeave(Minecraft client, net.minecraft.network.Connection connection) {
        // Phase 2 世界切换：主/副客户端从物理服务端"编排性断开"再进组世界，
        // 只豁免本次编排关闭的旧连接；消费事件不能撤销渲染线程的同步切换保护。
        if (WorldSwitcher.consumeSwitchDisconnect(connection)) {
            LOGGER.info("[P2P-DIAG] event=game_disconnect cause=switch generation={} tx={} group={}",
                    generation, pendingSplit, NodeContext.get().groupId());
            return;
        }
        if (controlClient != null || WorkerProcess.isRunning()) {
            LOGGER.info("[P2P-DIAG] event=game_disconnect cause={} generation={} tx={} group={} role={} worker_starting={}",
                    ClientExitCoordinator.isActive() ? "durable_exit" : "ordinary", generation, pendingSplit,
                    NodeContext.get().groupId(), NodeContext.get().clientRole(), WorkerProcess.isStarting());
        }
        if (ClientExitCoordinator.isActive()) {
            return;
        }
        if (WorkerProcess.isStarting()) {
            // 玩家在进程准备期间离开必须立即撤销本次意图；不能等待迟到READY再把玩家切回世界。
            teardownSession();
            return;
        }
        // 主客户端退出本地组世界：DISCONNECT 事件先于集成服务端完全停止，
        // 而停服 saveAll 的区块上行还要走控制连接 —— 延迟到 SERVER_STOPPED
        // 后由 GroupRuntime 的停止回调（ClientBootstrap 挂接）执行拆除
        if (WorkerProcess.isRunning()) {
            LOGGER.info("独立计算进程仍在运行，延迟拆除 P2P 会话");
            return;
        }
        if (pendingSplit == null && NodeContext.get().clientRole() == ClientRole.SECONDARY
                && RECOVERY.lost(connection)) {
            LOGGER.info("[P2P-DIAG] event=secondary_wait_center generation={} group={}",
                    generation, NodeContext.get().groupId());
            return;
        }
        teardownSession();
    }

    /**
     * 拆除世界会话（幂等；主线程/io 线程/服务器线程均可调）：关闭控制连接、
     * 全部 P2P 会话、中转连接，清空组上下文。
     */
    public static void teardownSession() {
        teardownSession(null);
    }

    /** 停止回调只可拆除其来源会话；身份核对、失效、全局资源清理与新连接发布同锁串行。 */
    public static void teardownSession(ControlConnection expected) {
        synchronized (SESSION_LOCK) {
            if (expected != null && (controlClient == null || controlClient.connection() != expected)) return;
            SwitchTelemetry.finish("session_closed");
            reporter = null;
            automaticRecovery = false;
            RECOVERY.clear();
            EnvironmentLiveUpdates.stop();
            WorkerProcess.closeSession();
            clearPendingTransition();
            generation++; // 使仍在后台跑的建连/重试流程过期
            ControlClient cc = controlClient;
            HANDOFFS.bind(null);
            controlClient = null;
            sessionHost = null;
            sessionControlPort = 0;
            sessionPlayerId = null;
            sessionPlayerName = null;
            sessionExitBinding = null;
            runtimeProperties = java.util.Map.of();
            if (cc != null) {
                cc.close();
                LOGGER.info("P2P 世界会话已关闭");
            }
            // 全局子系统也在发布锁内清理，不能在释放锁后把新会话的P2P/分组状态一起清掉。
            GroupHost.reset();
            LocalPermissions.reset();
            P2PSessions.closeAll();
            RelayConnector.closeAll();
            MergeClient.reset();
            CommandRelayClient.reset();
            PearlHandoff.reset();
            PortalPreloader.reset();
            WorldSwitcher.reset();
            NodeContext ctx = NodeContext.get();
            ctx.setGroupId(null);
            ctx.setClientRole(ClientRole.UNASSIGNED);
        }
    }

    // ------------------------------------------------------------ 会话主流程

    /** 副端已经进入组世界，后台准备未来分离或主端退出时需要的 JVM，不占用任何区块。 */
    private static void prewarmSecondary(ControlConnection connection, NodeContext context) {
        var ready = EnvironmentPreflightClient.prepared();
        if (ready == null || !isCurrentConnection(connection)) return;
        long threshold = context.config().workerPrewarmMinFreeBytes;
        if (threshold <= 0 || imsng.player_to_player.compute.MemoryInfo.freeMemoryBytes() < threshold
                || !EnvironmentPreflightClient.supportsWorkerPrewarm(ready)) return;
        Path folder = ready.worldFolder();
        P2PPaths paths = context.paths();
        synchronized (SESSION_LOCK) {
            if (!isCurrentConnection(connection) || context.clientRole() != ClientRole.SECONDARY) return;
            WorkerProcess.prewarm(folder, paths.environmentDir(folder, ClientRole.PRIMARY),
                    ready.info().worldPath(), paths.dataDir(folder, ClientRole.PRIMARY),
                    P2PPaths.sanitize(ready.info().worldName()), connection, runtimeProperties,
                    ready.environments().primaryManifest(), ready.info().runtimeHash());
        }
    }

    /** 会话建立主流程（io 线程，可阻塞）；连接资源的清理由本方法自理。 */
    private static void openSession(long myGeneration, String rawAddress,
                                    UUID playerId, String playerName, UUID binding) {
        NodeContext ctx = NodeContext.get();
        GlobalConfig config = ctx.config();
        P2PPaths paths = ctx.paths();
        if (config == null || paths == null) {
            LOGGER.error("公共引导未完成（config/paths 为空），会话不启动");
            return;
        }
        ctx.setClientId(playerId);
        ctx.setPlayerName(playerName); // 日志上传等落盘命名用（Phase 4）

        // ---- 1. 解析服务端主机（地址可能是 "host:MC端口"，控制端口独立于 MC 端口）----
        EnvironmentPreflightClient.Prepared preflight = EnvironmentPreflightClient.preparedFor(rawAddress);
        if (preflight == null) {
            LOGGER.warn("[P2P-DIAG] event=preflight_missing generation={} stale={}", myGeneration, myGeneration != generation);
            return;
        }
        String host = preflight.host();
        if (host.isEmpty()) {
            LOGGER.warn("服务器地址为空，P2P 会话不启动");
            return;
        }

        // ---- 2. 解析控制端口（优先服务端经 MC 通道同步）+ 连接 + HELLO 握手 ----
        ResolvedPorts ports = new ResolvedPorts(preflight.info().controlPort(), preflight.info().relayPort(), true);
        if (myGeneration != generation) {
            // 等待端口期间玩家已离开/重进：旧 join-flow 绝不能再用旧 host 建连，
            // 更不能改写 RelayConnector —— 新会话可能已经用新端口建立了自己的配置。
            LOGGER.info("会话已过期，放弃本次控制面建连");
            return;
        }
        // 同步到的 relayPort 稍后预填给 RelayConnector；这里先只解析端口。
        // （预填动作放在会话发布之后，避免过期 join-flow 改写新会话的中转配置。）
        int controlPort = ports.controlPort();
        ControlClient cc = new ControlClient(host, controlPort);
        try {
            ControlConnection connected;
            try {
                connected = cc.connect();
            } catch (IOException first) {
                // 兼容旧部署：服务端可能经 NAT/端口转发把控制面映射成另一个外部端口，
                // 同步下发的"实际监听端口"在外网不可达。此时用本地配置端口重试一次
                // （仅当确有同步值且与本地配置不同；1:1 部署不会走到这里）。
                int fallbackPort = config.controlPort;
                if (!ports.synced() || fallbackPort <= 0 || fallbackPort == controlPort) {
                    throw first;
                }
                LOGGER.warn("[P2P-DIAG] event=control_port_fallback generation={} error={}",
                        myGeneration, first.getClass().getSimpleName());
                cc.close();
                cc = new ControlClient(host, fallbackPort);
                connected = cc.connect();
                controlPort = fallbackPort;
            }
            // ROLE_ASSIGN 推送处理器会捕获该引用，故发布后不再重新赋值
            final ControlConnection conn = connected;

            // —— 竞态时序（为何"校验+发布"必须持锁）——
            // 旧实现先无锁校验代数、通过后再写 controlClient，存在竞窗：
            //   io 线程: 校验 myGeneration == generation → 通过
            //   主线程 : onLeave → generation++ → 摘取 controlClient（此刻还是 null）→ 无可关闭
            //   io 线程: controlClient = cc → 过期连接（含其 NioEventLoopGroup）被发布，从此无人关闭
            // 现把"校验+发布"放进 SESSION_LOCK，与 onLeave 的"++代数+摘取关闭"互斥，竞窗消除。
            boolean expired;
            synchronized (SESSION_LOCK) {
                expired = myGeneration != generation;
                if (!expired) {
                    HANDOFFS.bind(conn);
                    controlClient = cc;
                    sessionHost = host;
                    sessionControlPort = controlPort;
                    sessionPlayerId = playerId;
                    sessionPlayerName = playerName;
                    sessionExitBinding = null;
                }
            }
            if (expired) {
                cc.close(); // 玩家已经离开世界：立即关闭刚建的连接（尚未发布，不影响新会话）
                return;
            }
            // 会话已确认发布：用同步到的端口预填中转端点。HELLO_ACK 到达后仍会以
            // 服务端下发的 relayAddress/relayPort 覆盖（含独立中转地址的场景）。
            if (ports.synced()) {
                RelayConnector.configure(host, ports.relayPort());
            }

            JsonObject hello = buildHello(playerId, playerName, ctx);
            hello.addProperty("monitorBinding", binding.toString());
            ControlMessage ack = requestHello(conn, hello);
            JsonObject ackJson = ack.json();
            if (!JsonUtil.getBoolean(ackJson, "accepted", false)) {
                LOGGER.warn("[P2P-DIAG] event=hello_rejected generation={} client={} type={}", myGeneration, playerId, ack.type());
                closeLocalConnection(cc);
                transitionFailed(null,
                        "服务端拒绝连接：" + JsonUtil.getString(ackJson, "reason", "请检查两端版本与配置"), myGeneration);
                return;
            }
            if (JsonUtil.getBoolean(ackJson, "playBound", false)) {
                synchronized (SESSION_LOCK) {
                    if (myGeneration != generation || cc != controlClient) return;
                    sessionExitBinding = binding;
                }
            }
            String worldName = JsonUtil.getString(ackJson, "worldName", "world");
            if (!worldName.equals(preflight.info().worldName()))
                throw new IOException("服务器世界在预检后发生变化，请重新连接");
            runtimeProperties = preflight.info().worldProperties();
            boolean envReady = JsonUtil.getBoolean(ackJson, "envReady", false);
            LOGGER.info("[P2P-DIAG] event=hello_accepted generation={} client={} server={} env_ready={} external_relay={}",
                    myGeneration, playerId, preflight.info().serverInstanceId(), envReady,
                    !JsonUtil.getString(ackJson, "relayAddress", "").isEmpty());

            // 服务端能力位：只有它声明支持"全量上链"语义，本端才在本地执行前拦截
            CommandRelayClient.setServerRoutingSupported(
                    JsonUtil.getInt(ackJson, "commandRouting", 0) >= 1);
            LOGGER.info("服务端指令路由能力: {}", CommandRelayClient.isServerRoutingSupported()
                    ? "支持（全量上链）" : "不支持（保持原版本地执行语义）");

            // ---- 3. 世界文件夹（<IP>+<世界名>）与世界配置 ----
            Path worldFolder = preflight.worldFolder();
            WorldConfig worldConfig = WorldConfig.loadOrCreate(
                    paths.worldConfig(worldFolder), preflight.address(), worldName);
            worldConfig.lastJoinedEpochMillis = System.currentTimeMillis();
            worldConfig.save(paths.worldConfig(worldFolder));

            // ---- 4. 挂接 P2P 撮合处理器（服务端可能随时推 P2P_ENDPOINT_EXCHANGE）
            //         并配置游戏中转端点（打洞失败降级用，环境下载使用独立只读连接）----
            P2PSessions.register(cc, conn);
            // 合并/分离客户端（Phase 3）：MERGE_PLAN/ABORT/COMMIT 处理器 +
            // 区块拒绝触发面（服务端可能在角色指派后的任意时刻下发合并计划）
            MergeClient.register(cc, conn);
            // 世界逻辑消息由实际运行独立服务端的 worker 消费，渲染进程仅持有中心会话。
            synchronized (SESSION_LOCK) {
                if (myGeneration != generation || !isCurrentConnection(conn)) return;
                var options = WorkerProcess.SessionOptions.negotiate(ctx.config(), ackJson);
                automaticRecovery = options.recover();
                WorkerProcess.registerForwarders(cc, conn, options);
            }
            // 控制断线与本地游戏 TCP 无关。不要继续停在一个只剩本机画面、无法提交的世界。
            // 只处理正式会话；退出专用连接的重连由退出事务自己负责。
            cc.onDisconnect(closed -> {
                if (closed == conn) disconnected(conn, myGeneration);
            });
            if (!conn.isOpen()) {
                disconnected(conn, myGeneration);
                return;
            }
            WorkerProcess.setMetadataRestartListener((connection, fields) -> Minecraft.getInstance().execute(() -> {
                if (!isCurrentConnection(connection)) return;
                Minecraft client = Minecraft.getInstance();
                String reason = "世界启动设置已更新（" + fields + "）。已暂停模拟并保存世界，请重新连接以应用最新快照。";
                var screen = new net.minecraft.client.gui.screens.DisconnectedScreen(
                        new net.minecraft.client.gui.screens.TitleScreen(),
                        net.minecraft.network.chat.Component.literal("世界需要重新加载"),
                        net.minecraft.network.chat.Component.literal(reason));
                // 沿用EXIT_BEGIN/最终尾部/EXIT_COMMIT屏障，不能直接杀掉正在写世界的子进程。
                if (!ClientExitCoordinator.interceptDisconnect(client, screen)) transitionFailed(connection, reason);
            }));
            // 分离晋升（Phase 3）：服务端主动推送的 ROLE_ASSIGN（不带 _rid，
            // 不会与 requestRoleAndSwitch 的 reply 路径冲突 —— 带 _rid 的应答
            // 在连接层被 pending future 消费，永远不进处理器分发）
            cc.on(MessageType.ROLE_ASSIGN, (c, m) ->
                    submitHandoff(conn, () -> handleUnsolicitedRoleAssign(conn, worldFolder, worldName, m)));
            cc.on(MessageType.SPLIT_PREPARE, (c, m) -> handleSplitPrepare(conn, m));
            cc.on(MessageType.SPLIT_ABORT, (c, m) -> {
                if (!isCurrentConnection(conn)) return;
                try { WorkerProcess.cancelSplit(
                        UUID.fromString(JsonUtil.getString(m.json(), "splitId", ""))); }
                catch (IllegalArgumentException ignored) { }
            });
            cc.on(MessageType.SPLIT_FAILED, (c, m) -> {
                UUID waitingWhenReceived = pendingSplit;
                // 必须在渲染线程真正处理时复核事务号：Netty 收到失败到界面任务执行
                // 之间，普通分离可能已被主客户端退出接替，旧失败不能拆掉新等待会话。
                submitHandoff(conn, () -> {
                    if (!isCurrentConnection(conn) || pendingSplit == null) return;
                    String id = JsonUtil.getString(m.json(), "splitId", "");
                    // 新主未就绪的全组通知沿用无事务号协议，只能结束接收时的那轮等待。
                    if (id.isEmpty() ? !pendingSplit.equals(waitingWhenReceived)
                            : !pendingSplit.toString().equals(id)) return;
                    transitionFailed(conn, JsonUtil.getString(m.json(), "message", "分离交接失败"));
                });
            });
            String relayAddress = JsonUtil.getString(ackJson, "relayAddress", "");
            int relayPort = JsonUtil.getInt(ackJson, "relayPort", 0);
            // relayAddress 空串 = 服务端兼任中转：复用已知可达的服务端主机
            RelayConnector.configure(relayAddress.isEmpty() ? host : relayAddress, relayPort);

            // ---- 5. 接续已经完成的登录前环境校验，并挂接运行期更新服务 ----
            // 登录前已经下载并完整校验两套目录。这里复用其同一 snapshot，绝不在通过
            // 模组/注册表校验后再换一套新环境；静态更新由后台 pending 目录等待重连生效。
            if (myGeneration != generation) return;
            worldConfig.lastEnvironmentHash = preflight.environments().snapshotId();
            worldConfig.save(paths.worldConfig(worldFolder));
            imsng.player_to_player.client.env.ClientRuntimeProfile.afterLogin(worldFolder);
            EnvironmentLiveUpdates.start(cc, conn, worldFolder, preflight.info(), preflight.environments());
            synchronized (SESSION_LOCK) {
                if (myGeneration != generation || !isCurrentConnection(conn)) return;
                if (JsonUtil.getBoolean(ackJson, "liveCompute", false)) reporter = new RuntimeReporter(conn);
            }

            // ---- 6. 角色申请与世界切换（Phase 2）----
            requestRoleAndSwitch(conn, worldFolder, worldName, myGeneration);
        } catch (Exception e) {
            LOGGER.error("P2P 世界会话建立失败 generation={} client={}", myGeneration, playerId, e);
            // cc 是本方法局部创建的连接，此处无条件关闭：会话过期时它必然不是
            // 新会话的 controlClient（新会话自建实例），关闭不会误伤新会话；
            // 未过期时摘除发布引用再关闭，避免半初始化连接悬挂
            closeLocalConnection(cc);
            transitionFailed(null, "连接或准备组世界失败，请检查日志后重试。", myGeneration);
        }
    }

    /** 仅运行于加入或退出的后台工作线程。只对中心明确给出的配对等待状态重发，
     * 使用总超时预算。普通拒绝、断线或结果未知都不能盲目重登。 */
    private static ControlMessage requestHello(ControlConnection connection, JsonObject hello) throws Exception {
        long started = System.nanoTime();
        long budget = TimeUnit.MILLISECONDS.toNanos(Protocol.REQUEST_TIMEOUT_MILLIS);
        for (int attempt = 0; ; attempt++) {
            long left = budget - (System.nanoTime() - started);
            if (left <= 0 || !connection.isOpen()) throw new IOException("登录配对超时或连接已关闭");
            var reply = connection.request(ControlMessage.of(MessageType.HELLO, hello.deepCopy()))
                    .get(left, TimeUnit.NANOSECONDS);
            if (reply.type() != MessageType.HELLO_ACK) throw new IOException("控制连接未返回 HELLO_ACK");
            if (!JsonUtil.getBoolean(reply.json(), "playBindingPending", false) || attempt >= 24) return reply;
            TimeUnit.MILLISECONDS.sleep(Math.min(250, 25L << Math.min(attempt, 4)));
        }
    }

    /** 组装 HELLO 消息体（compute 未就绪时限时等待，超时降级为不携带）。 */
    private static JsonObject buildHello(UUID playerId, String playerName, NodeContext ctx) {
        JsonObject hello = new JsonObject();
        hello.addProperty("version", Protocol.VERSION);
        hello.addProperty("clientId", playerId.toString());
        hello.addProperty("playerName", playerName);
        hello.addProperty("mode", ctx.mode().id());
        // 环境版本贯穿正式控制会话，服务端选主/合并只能组合实际运行同一静态版本的节点。
        hello.addProperty("runtimeHash", EnvironmentPreflightClient.activeRuntimeHash());
        // 指令路由能力位：服务端据此决定是否按"全量上链"语义处理上送
        //（缺省 0 = 老客户端语义；新服务端会忽略未声明的上送，避免重复执行）
        hello.addProperty("commandRouting", Protocol.COMMAND_ROUTING);
        // 本进程可在计算服重载期间继续接收跨组公聊。旧中心忽略此能力位。
        hello.addProperty("directChat", true);
        hello.addProperty("simulationLinks", Protocol.SIMULATION_LINKS_VERSION);
        hello.addProperty("simulationNetworks", Protocol.SIMULATION_NETWORKS_VERSION);

        // 算力：规范"玩家加入世界时向服务端给出算力能力"——未就绪则限时等待检测完成
        ComputeScore score = ctx.computeScore();
        if (score == null) {
            try {
                score = ClientBootstrap.computeScoreFuture()
                        .get(COMPUTE_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (Exception e) {
                LOGGER.warn("等待算力检测超时/失败，HELLO 不携带算力信息: {}", e.toString());
            }
        }
        if (score != null) {
            hello.add("compute", score.withCurrentMemory().toJson());
        }
        NatInfo nat = ClientBootstrap.natForHello();
        if (nat != null) {
            hello.add("nat", nat.toJson());
        }
        return hello;
    }

    /**
     * 解析本次会话的控制端口（io 线程，可阻塞）。
     * <p>
     * 优先使用服务端经 MC 自定义通道同步的端口：服务端可能把 {@code controlPort}
     * 配成非默认值，客户端本地配置无从得知，旧实现会因此完全连不上控制面。
     * 服务端未运行本模组 / 版本过旧 / 超过等待上限时，回退本地配置（保持旧行为）。
     * <p>
     * 本方法<b>不产生任何副作用</b>（不配置 RelayConnector、不建连）：等待期间
     * 会话可能已经过期，副作用必须由调用方在代数校验之后执行。
     */
    private static ResolvedPorts resolvePorts(GlobalConfig config) {
        PortSyncClient.Ports ports = PortSyncClient.awaitForJoin();
        if (ports != null) {
            LOGGER.info("使用服务端同步的端口: controlPort={}, relayPort={}",
                    ports.controlPort(), ports.relayPort());
            return new ResolvedPorts(ports.controlPort(), ports.relayPort(), true);
        }
        LOGGER.warn("未收到服务端端口同步（服务端未运行本模组或超时），回退本地 controlPort={}",
                config.controlPort);
        return new ResolvedPorts(config.controlPort, 0, false);
    }

    /** 解析结果：{@code synced=false} 表示回退本地配置，调用方不得预填中转端点。 */
    private record ResolvedPorts(int controlPort, int relayPort, boolean synced) {
    }

    // ------------------------------------------------------ 角色申请与世界切换

    /**
     * 服务端主动推送的 ROLE_ASSIGN（渲染线程核对交接意图，再将重活转后台）。
     * <p>
     * 单端分离达标后服务端把离组副客户端晋升为主（SplitMonitor → SPLIT_ACK →
     * 服务端直发 ROLE_ASSIGN(primary)）：本端此刻还连着原主的隧道世界，需要
     * 切到自己的本地组世界。区块数据由服务端供给（原主的实时上行保证新鲜），
     * 走 LocalWorldLauncher 的既有管线。
     */
    private static void handleUnsolicitedRoleAssign(ControlConnection conn, Path worldFolder,
                                                    String worldName, ControlMessage msg) {
        if (!isCurrentConnection(conn)) return;
        String role = JsonUtil.getString(msg.json(), "role", "");
        if (!"secondary".equals(role) && !"primary".equals(role)) return;
        NodeContext ctx = NodeContext.get();
        boolean reuseWorker = JsonUtil.getBoolean(msg.json(), "reuseWorker", false);
        UUID assignedGroup;
        UUID primary;
        try {
            assignedGroup = UUID.fromString(JsonUtil.getString(msg.json(), "groupId", ""));
            primary = UUID.fromString(JsonUtil.getString(msg.json(), "primaryClientId", ""));
        } catch (IllegalArgumentException invalid) { return; }
        UUID transaction = pendingSplit;
        if (transaction == null) return;
        String assignedTransaction = JsonUtil.getString(msg.json(), "splitId", "");
        if (!assignedTransaction.isEmpty() && !transaction.toString().equals(assignedTransaction)) return;
        if (reuseWorker) {
            // 中心只有收到原 worker 解锁后的 source_ready 才会发送此分支。必须带精确
            // 事务号，并且只能恢复本轮已暂离的同源原主，不能把一般角色指派当作复用许可。
            if (!"primary".equals(role) || !primary.equals(assignedGroup)
                    || !transaction.toString().equals(assignedTransaction)
                    || !isSourceReloadCurrent(conn, transaction, assignedGroup)) return;
        } else if ("primary".equals(role) && ctx.clientRole() == ClientRole.PRIMARY) {
            return;
        }
        // 跟随新主的旧协议没有splitId，绑定当前等待；退出等待仍禁止重连原source。
        // 在隧道准备阶段保留旧组身份，退出通知才能核对来源并接替尚未登录的回滚。
        var intent = HANDOFF_PREPARATION.reserveConnection(transaction, assignedGroup);
        if (intent == null) return;
        LOGGER.info("[P2P-DIAG] event=handoff_assigned tx={} client={} source={} group={} primary={} role={} reuse_worker={}",
                transaction, ctx.clientId(), ctx.groupId(), assignedGroup, primary, role, reuseWorker);
        if (reuseWorker) {
            resumeSourceWorker(conn, transaction, assignedGroup, intent);
            return;
        }
        if ("secondary".equals(role)) {
            ThreadPools.startBlocking("split-follow", () -> {
                try {
                    if (!isCurrentConnection(conn) || !HANDOFF_PREPARATION.isCurrentConnection(intent)) return;
                    var prepared = SecondaryJoiner.prepare(conn, primary, UUID.randomUUID());
                    SecondaryJoiner.activate(Minecraft.getInstance(), conn, primary, prepared, () -> {
                        // 这一段紧邻原版ConnectScreen启动，且与退出准备同在渲染线程。
                        // 若旧后台任务已被退出接替，既不连接旧主，也不覆盖NodeContext。
                        if (!HANDOFF_PREPARATION.beginConnecting(intent)) return false;
                        ctx.setGroupId(assignedGroup);
                        ctx.setClientRole(ClientRole.SECONDARY);
                        return true;
                    }, () -> { });
                } catch (Exception failure) {
                    LOGGER.error("分离副客户端连接失败", failure);
                    failConnectionIntent(conn, intent, "无法连接组内主客户端，请稍后重新连接。");
                }
            });
            return;
        }
        // 新主的worker启动即开始接管，不能再被旧组的迟到准备通知覆盖。
        if (!HANDOFF_PREPARATION.beginConnecting(intent)) return;
        // 只有新主走到此处。沿用准备阶段的 split / primary_exit 事务及其起点，
        // 避免正常晋升被标成 superseded，同时保留旧组排空、退出等待的耗时。
        SwitchTelemetry.mark("promotion_begin");
        ThreadPools.startBlocking("split-promote", () -> {
            try {
                LocalWorldLauncher.PreparedWorld prepared = prepareAuthoritativeWorld(
                        conn, worldFolder, worldName);
                if (!isCurrentConnection(conn) || !HANDOFF_PREPARATION.isCurrentConnection(intent)) return;
                ctx.setGroupId(assignedGroup);
                ctx.setClientRole(ClientRole.PRIMARY);
                LocalWorldLauncher.launchPrepared(
                        Minecraft.getInstance(), conn, prepared, assignedGroup, true);
            } catch (Exception e) {
                LOGGER.error("分离晋升前准备权威玩家状态失败", e);
                failConnectionIntent(conn, intent, "准备分离后的世界失败，请检查日志后重新连接。");
            }
        });
    }

    /** 原主重连的三重绑定：当前控制会话、明确暂离事务、仍在运行的同源计算实例。 */
    private static boolean isSourceReloadCurrent(ControlConnection conn, UUID transaction, UUID group) {
        NodeContext context = NodeContext.get();
        return isCurrentConnection(conn) && transaction.equals(pendingSplit)
                && transaction.equals(pendingSourceReload) && context.clientRole() == ClientRole.PRIMARY
                && group.equals(context.clientId()) && group.equals(context.groupId())
                && WorkerProcess.isManagedWorld() && group.equals(WorkerProcess.activeGroupId())
                && WorkerProcess.connection() == conn && !ClientExitCoordinator.isActive();
    }

    /**
     * 源组排空后复用原 worker。这里只更新运行中元数据并重新建立房主的本地登录桥，
     * 不调用 prepareAuthoritativeWorld/launchPrepared，不覆盖仍打开的世界文件或另开写者。
     * 后台准备不消耗连接意图；最终原版登录仍紧邻渲染线程上的 beginConnecting。
     */
    private static void resumeSourceWorker(ControlConnection conn, UUID transaction, UUID group,
                                           GroupHandoffPreparation.ConnectionIntent intent) {
        ThreadPools.startBlocking("split-source-resume", () -> {
            try {
                if (!isSourceReloadCurrent(conn, transaction, group)
                        || !HANDOFF_PREPARATION.isCurrentConnection(intent)) return;
                WorkerProcess.synchronizeMetadata().get(30, TimeUnit.SECONDS);
                if (!isSourceReloadCurrent(conn, transaction, group)
                        || !HANDOFF_PREPARATION.isCurrentConnection(intent)) return;
                int bridgePort = WorkerProcess.openLocalPlayerBridge();
                Minecraft client = Minecraft.getInstance();
                client.execute(() -> {
                    // 换服、取消等待、原主真正退出或新交接接替，都使旧后台结果失效。
                    if (!isSourceReloadCurrent(conn, transaction, group)
                            || !HANDOFF_PREPARATION.beginConnecting(intent)) return;
                    try {
                        LOGGER.info("源组分离排空已完成，原主复用现有计算进程重连: split={} group={}",
                                transaction, group);
                        WorldSwitcher.switchToTunnel(client, bridgePort);
                    } catch (RuntimeException failure) {
                        LOGGER.error("分离后原主恢复游戏连接失败", failure);
                        failConnectionIntent(conn, intent, "无法恢复原组游戏连接，请检查日志后重新连接。");
                    }
                });
            } catch (Exception failure) {
                LOGGER.error("分离后原主复用计算进程准备失败", failure);
                failConnectionIntent(conn, intent, "无法恢复原组游戏连接，请检查日志后重新连接。");
            }
        });
    }

    /** 旧隧道/旧角色准备的迟到失败不能关闭已被新退出事务接替的等待。 */
    private static void failConnectionIntent(ControlConnection conn,
                                             GroupHandoffPreparation.ConnectionIntent intent, String reason) {
        Minecraft.getInstance().execute(() -> {
            if (isCurrentConnection(conn) && HANDOFF_PREPARATION.isCurrentConnection(intent))
                transitionFailed(conn, reason);
        });
    }

    /** 取得物理服实时玩家状态，并把本地主缓存准备到可直接启动的状态。 */
    private static LocalWorldLauncher.PreparedWorld prepareAuthoritativeWorld(
            ControlConnection conn, Path worldFolder, String worldName) throws Exception {
        NodeContext ctx = NodeContext.get();
        SwitchTelemetry.mark("player_state_begin");
        CompoundTag playerState = PlayerDataClient.requestAuthoritative(conn, ctx.clientId());
        SwitchTelemetry.mark("player_state_ready");
        return LocalWorldLauncher.prepare(
                conn, worldFolder, worldName, ctx.clientId(), playerState);
    }

    /**
     * 角色申请与世界切换（Phase 2 主流程收尾；io 线程）。
     * <p>
     * ROLE_REQUEST → ROLE_ASSIGN：服务端按玩家存档位置查区块注册表/组表决定主副 ——
     * <ul>
     *   <li>primary → {@link LocalWorldLauncher}：构建本地存档并打开（集成服务端接管）；</li>
     *   <li>secondary → {@link SecondaryJoiner}：P2P 连接主客户端，经隧道加入其世界。</li>
     * </ul>
     * 失败时结束当前准备会话并显示原因，避免永久停留在准备界面；
     * 过期会话的失败不得影响新连接。
     */
    private static void requestRoleAndSwitch(ControlConnection conn, Path worldFolder,
                                             String worldName, long myGeneration) {
        NodeContext ctx = NodeContext.get();
        LocalWorldLauncher.PreparedWorld prepared;
        try {
            // 必须在 ROLE_REQUEST 前完成：失败时服务端尚未创建组，玩家仍留在物理服。
            prepared = prepareAuthoritativeWorld(conn, worldFolder, worldName);
        } catch (Exception e) {
            LOGGER.error("主客户端切换前无法取得或准备物理服务器权威玩家状态", e);
            transitionFailed(conn, "无法取得或准备服务器玩家状态，请稍后重新连接。", myGeneration);
            return;
        }
        if (myGeneration != generation) {
            return;
        }

        try {
            SwitchTelemetry.mark("role_request");
            ControlMessage assign;
            // 等待中心探活或完成旧组释放。每次重新查询落点，只接受本代会话的应答。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            long bootDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            while (true) {
                assign = conn.request(ControlMessage.of(MessageType.ROLE_REQUEST, new JsonObject()))
                        .get(Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                if (myGeneration != generation || !isCurrentConnection(conn)) return;
                if (assign.type() != MessageType.ERROR) break;
                String status = JsonUtil.getString(assign.json(), "code", "");
                boolean booting = "primary_starting".equals(status);
                if ((!booting && !"primary_unresponsive".equals(status))
                        || System.nanoTime() >= (booting ? bootDeadline : deadline)) break;
                SwitchTelemetry.mark(booting ? "waiting_first_claim" : "waiting_primary");
                TimeUnit.SECONDS.sleep(1);
                if (myGeneration != generation || !isCurrentConnection(conn)) return;
            }
            if (assign.type() != MessageType.ROLE_ASSIGN) {
                // 中心的 message 可能含磁盘路径或地址，只记录已知错误码。
                String code = JsonUtil.getString(assign.json(), "code", "");
                LOGGER.warn("[P2P-DIAG] event=role_rejected generation={} client={} type={} code={}",
                        myGeneration, ctx.clientId(), assign.type(), switch (code) {
                            case "primary_starting", "primary_unresponsive", "not_authenticated", "environment_version_blocked", "assign_failed", "stale_session" -> code;
                            default -> "unknown";
                        });
                transitionFailed(conn, "primary_unresponsive".equals(code) || "primary_starting".equals(code)
                        ? "目标主客户端暂未恢复，已保留原区块归属，请稍后重新加入。"
                        : "服务端拒绝角色分配，请检查日志后重新连接。", myGeneration);
                return;
            }
            String role = JsonUtil.getString(assign.json(), "role", "");
            UUID groupId = UUID.fromString(JsonUtil.getString(assign.json(), "groupId", ""));
            UUID primaryId = UUID.fromString(
                    JsonUtil.getString(assign.json(), "primaryClientId", ""));
            if (myGeneration != generation) {
                return; // 玩家已离开世界，指派作废（服务端断连清理会收回组登记）
            }
            Minecraft minecraft = Minecraft.getInstance();
            switch (role) {
                case "primary" -> {
                    ctx.setGroupId(groupId);
                    ctx.setClientRole(ClientRole.PRIMARY);
                    LOGGER.info("[P2P-DIAG] event=role_assigned generation={} client={} group={} primary={} role=primary",
                            myGeneration, ctx.clientId(), groupId, primaryId);
                    String contact = JsonUtil.getString(assign.json(), "joinContact", "");
                    LocalWorldLauncher.launchPrepared(minecraft, conn, prepared, groupId, false,
                            contact.isBlank() ? null : ChunkKey.parse(contact));
                }
                case "secondary" -> {
                    ctx.setGroupId(groupId);
                    ctx.setClientRole(ClientRole.SECONDARY);
                    LOGGER.info("[P2P-DIAG] event=role_assigned generation={} client={} group={} primary={} role=secondary",
                            myGeneration, ctx.clientId(), groupId, primaryId);
                    SecondaryJoiner.join(minecraft, conn, primaryId);
                }
                default -> transitionFailed(conn, "服务端返回未知角色，请确认各端版本一致。", myGeneration);
            }
        } catch (Exception e) {
            LOGGER.error("角色申请失败", e);
            transitionFailed(conn, "角色分配或组世界启动失败，请检查日志后重新连接。", myGeneration);
        }
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 关闭 openSession 局部创建的连接：先在会话锁内摘除发布引用（若它恰是当前会话的），
     * 再无条件 close —— cc 是局部对象，会话过期时它必然不等于新会话的 controlClient，
     * 无条件关闭不会误伤新会话。
     */
    private static void closeLocalConnection(ControlClient cc) {
        synchronized (SESSION_LOCK) {
            if (controlClient == cc) {
                HANDOFFS.bind(null);
                controlClient = null;
            }
        }
        cc.close();
    }

    /**
     * 创建耐久退出发送器。连接工厂优先复用当前控制连接；断线时用保存的物理服端点
     * 重新 TCP 建连并完成 HELLO。重试预算由退出事务控制，等待器提供封顶退避。
     */
    public static ExitTransactionClient createExitTransactionClient() {
        return new ExitTransactionClient(new ExitTransactionClient.ConnectionFactory() {
            @Override
            public ControlConnection connect() throws Exception {
                return ensureExitConnection();
            }

            @Override
            public void invalidate(ControlConnection connection) {
                invalidateExitConnection();
            }
        }, WorldSession::waitBeforeExitRetry);
    }

    private static ControlConnection ensureExitConnection() throws Exception {
        ControlClient existing;
        String host;
        UUID playerId;
        String playerName;
        UUID binding;
        int controlPort;
        synchronized (SESSION_LOCK) {
            existing = controlClient;
            host = sessionHost;
            playerId = sessionPlayerId;
            playerName = sessionPlayerName;
            binding = sessionExitBinding;
            controlPort = sessionControlPort;
        }
        if (existing != null) {
            ControlConnection open = existing.connection();
            if (open != null && open.isOpen()) {
                return open;
            }
        }
        if (host == null || host.isBlank() || playerId == null || playerName == null) {
            throw new IllegalStateException("退出重连缺少物理服会话身份");
        }

        NodeContext ctx = NodeContext.get();
        // 复用会话建立时实际生效的端口（可能是服务端同步值，本地配置并不相同）
        int reconnectPort = controlPort > 0 ? controlPort : ctx.config().controlPort;
        ControlClient replacement = new ControlClient(host, reconnectPort);
        try {
            ControlConnection connection = replacement.connect();
            JsonObject hello = buildHello(playerId, playerName, ctx);
            hello.addProperty("exitOnly", true);
            if (binding != null) hello.addProperty("exitBinding", binding.toString());
            ControlMessage ack = requestHello(connection, hello);
            if (!JsonUtil.getBoolean(ack.json(), "accepted", false)
                    || binding != null && !JsonUtil.getBoolean(ack.json(), "exitOnly", false)) {
                throw new IllegalStateException("退出重连 HELLO 被物理服务端拒绝");
            }
            // 新连接只恢复退出事务及其世界字段核对，旧模拟组的其他请求仍绑定断开的连接。
            WorkerProcess.verifyExitConnection(connection, playerId);
            ControlClient previous;
            synchronized (SESSION_LOCK) {
                if (controlClient != existing || !playerId.equals(sessionPlayerId))
                    throw new IllegalStateException("退出重连期间原会话已切换");
                previous = controlClient;
                HANDOFFS.bind(null); // 退出专用连接不接受角色和分离通知。
                controlClient = replacement;
                sessionControlPort = reconnectPort;
            }
            if (previous != null && previous != replacement) {
                previous.close();
            }
            LOGGER.info("[P2P-DIAG] event=exit_reconnected client={} group={}", playerId, ctx.groupId());
            return connection;
        } catch (Exception e) {
            replacement.close();
            throw e;
        }
    }

    private static void invalidateExitConnection() {
        ControlClient failed;
        synchronized (SESSION_LOCK) {
            failed = controlClient;
            HANDOFFS.bind(null);
            controlClient = null;
        }
        if (failed != null) {
            failed.close();
        }
    }

    /** 单轮等待从 1 秒起，次数由退出事务统一限制，避免关窗时跳过本地保护。 */
    private static void waitBeforeExitRetry(int attempt) {
        long delayMillis = Math.min(30_000L,
                1_000L << Math.min(5, Math.max(0, attempt - 1)));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis);
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(remaining);
            } catch (InterruptedException ignored) {
                // 清除中断并继续等满退避时间；退出事务只有服务端 committed 才结束。
            }
        }
    }

    /**
     * 从 "host:port" 剥掉端口，仅当恰有一个冒号时拆分
     * （与 HelloHandler.appendRelayInfo 同策略，避免误截 IPv6 多冒号地址）。
     */
    private static String stripPort(String address) {
        String trimmed = address == null ? "" : address.trim();
        int colon = trimmed.lastIndexOf(':');
        if (colon > 0 && trimmed.indexOf(':') == colon) {
            return trimmed.substring(0, colon);
        }
        return trimmed;
    }
}
