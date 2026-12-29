package imsng.player_to_player.client.boot;

import imsng.player_to_player.client.group.GroupHost;
import imsng.player_to_player.client.net.PortSyncClient;
import imsng.player_to_player.client.net.CooldownProgressClient;
import imsng.player_to_player.client.session.WorldSession;
import imsng.player_to_player.client.session.ClientExitCoordinator;
import imsng.player_to_player.client.session.SwitchTelemetry;
import imsng.player_to_player.client.session.SessionMessageDisplay;
import imsng.player_to_player.compute.ComputeScore;
import imsng.player_to_player.compute.ComputeScoreProvider;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.p2p.NatDetector;
import imsng.player_to_player.p2p.NatInfo;
import imsng.player_to_player.p2p.P2PSessions;
import imsng.player_to_player.util.ThreadPools;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/**
 * 客户端引导（对应规范"玩家加载模组"与"玩家加入世界"事件的客户端部分，
 * 见 player_to_player-prompt.txt 第 54/55 行与 DESIGN.md 第 6/7 节）。
 * <p>
 * 职责：
 * <ul>
 *   <li>模组加载：异步算力检测（CPU 单核 + 可用内存）、NAT 类型探测，
 *       结果写入 {@link NodeContext}，供加入世界时 HELLO 握手上报；</li>
 *   <li>加入世界：注册 Fabric 的 JOIN / DISCONNECT 钩子，把世界会话的
 *       开合转交 {@link WorldSession}（连接控制端口、环境同步、算力上报等）。</li>
 * </ul>
 * <p>
 * 所有探测都在后台线程进行，本方法自身瞬间返回，绝不拖慢客户端启动；
 * 任何探测失败只降级（日志告警 + 缺省值），不影响玩家正常游玩。
 */
public final class ClientBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/client_boot");

    /**
     * 算力检测结果 future。{@link WorldSession} 在 HELLO 握手前若发现
     * {@link NodeContext#computeScore()} 尚未就绪，会在此 future 上限时等待
     * （最多 20 秒；规范：玩家加入世界时向服务端给出算力能力）。
     */
    private static volatile CompletableFuture<ComputeScore> computeScoreFuture;
    private static volatile CompletableFuture<NatInfo> natProbe;

    /** HELLO 在登录后台线程组装。重启后首连可能比探测快几百毫秒，只做有界等待。
     * 超时不取消探测，稍后经已认证的 P2P_KEY_REPORT 补报，避免整个会话都沿用空端点。 */
    public static NatInfo natForHello() {
        NatInfo current = NodeContext.get().natInfo();
        var probe = natProbe;
        if (current != null || probe == null) return current;
        try {
            return probe.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException ignored) {
            // 探测失败由下方完成回调统一记录。
        }
        return NodeContext.get().natInfo();
    }

    private ClientBootstrap() {
    }

    /** 客户端入口（ClientModInitializer.onInitializeClient）调用。 */
    public static void onClientInit() {
        NodeContext ctx = NodeContext.get();
        GlobalConfig config = ctx.config();
        if (config == null) {
            // 公共引导（P2PBootstrap.onCommonInit）理应先于客户端入口执行；
            // 走到这里说明公共初始化失败，客户端引导整体跳过 —— 模组降级为
            // "什么都不做"，玩家仍可正常游玩原版内容。
            LOGGER.error("总配置未初始化（公共引导失败？），客户端引导跳过，模组功能不可用");
            return;
        }

        // ---------------------------------------------------------------
        // a. 异步算力检测（规范：模组检查该玩家的 cpu 得出其单核算力）。
        //    ComputeScoreProvider 内部自行调度到 ThreadPools（Geekbench API
        //    查询走 io、本地跑分走 compute），这里只挂回调。
        // ---------------------------------------------------------------
        CompletableFuture<ComputeScore> scoreFuture;
        try {
            scoreFuture = ComputeScoreProvider.detect(config);
        } catch (Throwable t) {
            // detect 同步抛异常也不能打断客户端启动，包成失败 future 统一走降级路径
            scoreFuture = CompletableFuture.failedFuture(t);
        }
        computeScoreFuture = scoreFuture;
        scoreFuture.whenComplete((score, err) -> {
            if (err != null || score == null) {
                LOGGER.warn("算力检测失败（降级：HELLO 将不携带算力信息，本客户端可能只被指派为副客户端）", err);
                return;
            }
            NodeContext.get().setComputeScore(score);
            LOGGER.info("算力检测完成: cpu=\"{}\" 单核={} 来源={} 可用内存={}MB/总内存{}MB",
                    score.cpuModel(), score.singleCoreScore(), score.source(),
                    score.freeMemoryBytes() / (1024 * 1024),
                    score.totalMemoryBytes() / (1024 * 1024));
        });

        // ---------------------------------------------------------------
        // b. 异步 NAT 探测（规范：检查玩家路由器的 nat 类型以及是否可以 p2p 链接）。
        //    失败按 UNKNOWN 处理：服务端打洞协助时会倾向直接走中转降级。
        // ---------------------------------------------------------------
        try {
            natProbe = NatDetector.detect(config.p2pUdpPort).whenComplete((nat, err) -> {
                if (err != null || nat == null) {
                    LOGGER.warn("NAT 探测失败（降级：按 UNKNOWN 上报，P2P 可能改走中转）", err);
                    NodeContext.get().setNatInfo(NatInfo.UNKNOWN);
                    return;
                }
                NodeContext.get().setNatInfo(nat);
                P2PSessions.onNatReady();
                LOGGER.info("[P2P-DIAG] event=nat_detected type={} mapped={}",
                        nat.type(), nat.publicPort() > 0);
            });
        } catch (Throwable t) {
            LOGGER.warn("NAT 探测启动失败（降级：按 UNKNOWN 上报）", t);
            NodeContext.get().setNatInfo(NatInfo.UNKNOWN);
        }

        // ---------------------------------------------------------------
        // c. 服务端端口同步（MC 自定义通道）：接收服务端在加入时下发的
        //    controlPort/relayPort。必须在任何连接建立前注册；WorldSession
        //    会在建控制连接前短暂等待本通道的数据。
        // ---------------------------------------------------------------
        PortSyncClient.register();
        CooldownProgressClient.register();
        imsng.player_to_player.client.env.EnvironmentPreflightClient.register();

        // ---------------------------------------------------------------
        // d. 加入/离开世界钩子 → 世界会话开合（具体流程全部在 WorldSession）。
        //    JOIN 在客户端主线程触发，WorldSession 内部立刻转交 io 线程，
        //    保证不阻塞渲染。
        // ---------------------------------------------------------------
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) ->
                WorldSession.onJoin(client, handler.getConnection()));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
                WorldSession.onLeave(client, handler.getConnection()));

        // 组服就绪、游戏登录和首列地形到达是三个不同的时刻。加载完成的回执独立于界面计时。
        ClientTickEvents.END_CLIENT_TICK.register(imsng.player_to_player.client.group.WorldSwitcher::reportTerrainReady);
        ClientTickEvents.END_CLIENT_TICK.register(SwitchTelemetry::tick);
        SessionMessageDisplay.register();
        imsng.player_to_player.client.monitor.MonitorCommand.register();

        // ---------------------------------------------------------------
        // e. Phase 2：主客户端退出本地组世界时，DISCONNECT 事件先于集成服务端
        //    完全停止，而停服 saveAll 的最终区块上行必须赶在控制连接关闭之前 ——
        //    onLeave 对此延迟拆除，由 GroupRuntime 在 SERVER_STOPPED（detach）后
        //    经本回调补拆。回调在服务器线程触发，拆除转 io 线程执行。
        // ---------------------------------------------------------------
        imsng.player_to_player.runtime.WorkerProcess.setStopListener(
                (imsng.player_to_player.netproto.ControlConnection connection) -> WorldSession.teardownSession(connection));
        imsng.player_to_player.runtime.WorkerProcess.setExitBundleListener(ClientExitCoordinator::onExitBundle);

        LOGGER.info("客户端引导完成：算力/NAT 探测已在后台进行，世界加入钩子已注册");
    }

    /**
     * 算力检测 future（永不返回 null）。
     * <p>
     * 引导尚未执行（或执行失败）时返回"已完成、值为 null"的 future，
     * 调用方按"无算力信息"降级处理即可，不需要判空 future 本身。
     */
    public static CompletableFuture<ComputeScore> computeScoreFuture() {
        CompletableFuture<ComputeScore> future = computeScoreFuture;
        return future != null ? future : CompletableFuture.completedFuture(null);
    }
}
