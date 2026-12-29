package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeScore;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageHandler;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * 角色指派处理器（服务端，Phase 2；对应规范"玩家加入世界"事件的角色决策段）。
 * <p>
 * 客户端环境同步完成后发 {@link MessageType#ROLE_REQUEST}，本处理器决定其主/副角色，
 * 以 {@link MessageType#ROLE_ASSIGN}（携带 _rid）应答：
 * <ol>
 *   <li>定位玩家目标位置：读服务端存档 {@code playerdata/<uuid>.dat}（Pos + Dimension；
 *       环境文件同步已把同一份数据带给客户端，两侧视图一致），无存档则用主世界出生点；</li>
 *   <li>查目标区块及其四邻的占用组（{@link ChunkRegistry}）——规范"确认玩家所需要
 *       加载的未知区块是否被加载"；</li>
 *   <li>被某个在线组占用 → 指派为该组<b>副客户端</b>（json 附 primaryClientId，
 *       客户端据此发起 P2P 预连接走隧道加入）；</li>
 *   <li>未被占用 → 指派为<b>主客户端</b>（新建组，groupId == clientId）。</li>
 * </ol>
 * <b>Phase 3 收口（规范"玩家加入世界"的算力比较段）</b>：目标区块被在线组占用时
 * 比较加入者与该组主客户端的算力 ——
 * <ul>
 *   <li>加入者<b>更强</b>（单核分更高且满足内存门槛）→ 指派为<b>主客户端</b>
 *       （自建新组）。同时下发落点 joinContact 供计算端在打开游戏登录桥前主动申请。
 *       若此时仍被其他组占用，真实申请才会触发
 *       {@code MergeTriggers} → MERGE_REQUEST → {@code MergeCoordinator} 按算力
 *       选它为新主 → 原主预同步让出 —— 恰好组合出规范"与原主客户端进行预连接
 *       以及预同步 合并为一个组客户端"的完整链路，无需专用协议；</li>
 *   <li>否则 → 副客户端加入该组（Phase 2 路径）。</li>
 * </ul>
 * <p>
 * 线程模型：handle 在 Netty 事件循环，playerdata 磁盘读转 {@link ThreadPools#io()}。
 */
public final class RoleAssignHandler implements MessageHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/role");

    /** playerdata NBT 解析上限（正常玩家数据远小于此；防解压炸弹）。 */
    private static final long MAX_PLAYERDATA_BYTES = 16L * 1024 * 1024;

    private final MinecraftServer server;
    private final GlobalConfig config;
    private final ChunkRegistry registry;
    private final GroupTable groups;
    private final ComputeTable computeTable;
    private final Consumer<UUID> awaitPendingExit;
    private final ToIntFunction<UUID> abandonPendingExitNow;
    /** 玩家表：角色/组变化时同步行（HELLO 已建行；/list、/tp、/msg 都读它）。 */
    private final PlayerTable players;
    /** 权限下发：组成员变化后重推该组名单（本地权限位按名单落地）。 */
    private final PermissionRelay permissions;
    private final java.util.function.Predicate<UUID> groupExiting;

    // 冷启动意向只用于决定稍后复查，不授予读写权，也不创建虚假的区块占用。
    private record Starting(ControlConnection connection, ChunkKey landing,
                            java.util.function.BooleanSupplier tenure, long started) { }
    private final java.util.Map<UUID, Starting> starting = new java.util.HashMap<>();

    /** 由同一组表准入锁串行调用。在第一列获准之前不让相邻冷启动互相阻塞原版登录。 */
    private boolean nearLaunch(UUID peer, ChunkKey key) {
        long now = System.nanoTime();
        int radius = server == null ? 5 : Math.max(3, server.getPlayerList().getViewDistance() + 2);
        starting.entrySet().removeIf(entry -> {
            Starting intent = entry.getValue();
            var row = players.get(entry.getKey());
            return !intent.tenure().getAsBoolean() || !intent.connection().isOpen()
                    || HelloHandler.connectionOf(entry.getKey()) != intent.connection()
                    || row != null && row.positionKnown()
                    || now - intent.started() > java.util.concurrent.TimeUnit.MINUTES.toNanos(3);
        });
        for (var entry : starting.entrySet()) {
            ChunkKey other = entry.getValue().landing();
            if (!entry.getKey().equals(peer) && other.dimension().equals(key.dimension())
                    && Math.abs((long) other.x() - key.x()) <= radius
                    && Math.abs((long) other.z() - key.z()) <= radius) return true;
        }
        return false;
    }

    public RoleAssignHandler(MinecraftServer server, GlobalConfig config, ChunkRegistry registry,
                             GroupTable groups, ComputeTable computeTable,
                             Consumer<UUID> awaitPendingExit,
                             ToIntFunction<UUID> abandonPendingExitNow,
                             PlayerTable players, PermissionRelay permissions) {
        this(server, config, registry, groups, computeTable, awaitPendingExit,
                abandonPendingExitNow, players, permissions, registry::isExitFrozen);
    }

    public RoleAssignHandler(MinecraftServer server, GlobalConfig config, ChunkRegistry registry,
                             GroupTable groups, ComputeTable computeTable,
                             Consumer<UUID> awaitPendingExit,
                             ToIntFunction<UUID> abandonPendingExitNow,
                             PlayerTable players, PermissionRelay permissions,
                             java.util.function.Predicate<UUID> groupExiting) {
        this.server = server;
        this.config = config;
        this.registry = registry;
        this.groups = groups;
        this.computeTable = computeTable;
        this.awaitPendingExit = awaitPendingExit;
        this.abandonPendingExitNow = abandonPendingExitNow;
        this.players = players;
        this.permissions = permissions;
        this.groupExiting = groupExiting;
    }

    @Override
    public void handle(ControlConnection conn, ControlMessage msg) {
        UUID peer = conn.peerId();
        if (peer == null) {
            conn.send(error(msg, "not_authenticated", "须先完成 HELLO 握手"));
            return;
        }
        // playerdata 读取是磁盘 IO，转 io 池后应答
        ThreadPools.io().execute(() -> {
            try {
                // 不能持有 HELLO 会话锁等待 BEGIN：BEGIN 任务需要进入同一把锁。
                // 断连 cleanup 同样可能长期等待磁盘恢复，必须留在条带锁之外。
                if (awaitPendingExit != null) {
                    awaitPendingExit.accept(peer);
                }
            } catch (Exception e) {
                LOGGER.error("角色指派前退出恢复等待失败: {}", peer, e);
                conn.send(error(msg, "assign_failed", e.toString()));
                return;
            }
            boolean current = HelloHandler.withCurrentSession(conn, () -> {
                try {
                    // 退出恢复可能等待另一任务的组表清理，必须先于环境准入/组表事务锁。
                    abandonExitBeforeAdmission(peer);
                    ChunkKey target = locatePlayerChunk(peer);
                    String refused = EnvironmentAdmissionGate.SERVER.admit(groups, peer,
                            HelloHandler.runtimeHashOf(peer), () -> {
                                var info = EnvironmentPreflightServer.currentInfo();
                                return info == null ? "" : info.runtimeHash();
                            }, () -> assignRole(conn, msg, peer, target));
                    if (!refused.isEmpty()) {
                        // 只记固定错误码，不把环境摘要、配置路径或来自连接的内容拼进诊断日志。
                        LOGGER.warn("[P2P-DIAG] event=role_rejected peer={} code=environment_version_blocked", peer);
                        conn.send(error(msg, "environment_version_blocked", refused));
                    }
                } catch (Exception e) {
                    LOGGER.error("角色指派失败: {}", peer, e);
                    conn.send(error(msg, "assign_failed", e.toString()));
                }
                return true;
            });
            if (!current) {
                conn.send(error(msg, "stale_session", "角色申请来自已失效连接"));
            }
        });
    }

    /** 在组表写事务前完成旧退出恢复，避免等待清理future时反向持有清理所需的组表锁。 */
    private void abandonExitBeforeAdmission(UUID peer) {
        // 等待清理期间可能已被下一次 HELLO 替换。只有在当前会话锁内才能耐久消费
        // 断连恢复凭证，旧连接排队的 ROLE_REQUEST 无权放弃新连接正在恢复的退出。
        registry.discardDisconnectRecoveryDurably(peer);
        int abandoned = abandonPendingExitNow != null
                ? abandonPendingExitNow.applyAsInt(peer) : 0;
        if (abandoned > 0) {
            LOGGER.warn("客户端 {} 正常重进，已按强杀回退结束 {} 个旧退出事务，"
                    + "保留最后一次实时确认数据", peer, abandoned);
        }
    }

    /** 角色决策主流程（io线程，环境版本与组表共用准入事务；磁盘读取已在锁外完成）。 */
    void assignRole(ControlConnection conn, ControlMessage msg, UUID peer, ChunkKey target) {

        // 此处已经持有准入事务的组表锁。单组模式必须先看组表，首个主端可能尚未申请任何区块。
        // 冷启动、半开连接、退出交接都占用名额，绝不能把“暂时无法接待”解释为空世界。
        UUID memberOf = groups.groupOf(peer);
        boolean repeatSecondary = memberOf != null && !peer.equals(memberOf);
        UUID owningGroup;
        if (config.singleComputeGroup) {
            var primaries = groups.primariesSnapshot();
            if (primaries.size() > 1) {
                conn.send(error(msg, "assign_failed", "单组模式下检测到多个主端，停止新增成员"));
                return;
            }
            owningGroup = primaries.isEmpty() ? null : primaries.keySet().iterator().next();
        } else {
            owningGroup = repeatSecondary ? memberOf : findOwningGroup(target, peer);
        }

        JsonObject out = new JsonObject();
        // ROLE 应答可能迟于连接重试，玩家的磁盘坐标也可能比组内实际坐标旧。角色已发布且
        // 组表仍确认是现任主端时，只重发当前分配。重建同名组会摘掉所有副端，令在途申请
        // 的组授权失效；改投其他主端还会留下无人负责的旧占用。换主必须走正式交接。
        var current = players.get(peer);
        if ((config.singleComputeGroup || current != null && peer.equals(current.groupId()))
                && peer.equals(groups.primaryOf(peer))) {
            if (registry.isExitFrozen(peer) || groupExiting.test(peer)) {
                conn.send(error(msg, "group_exiting", "当前组正在退出，请等待交接完成"));
                return;
            }
            if (owningGroup != null && !peer.equals(owningGroup)) out.addProperty("joinContact", target.asString());
            sendPrimaryRole(conn, msg, peer, target, out);
            return;
        }
        if (!config.singleComputeGroup && owningGroup == null && nearLaunch(peer, target)) {
            conn.send(error(msg, "primary_starting", "附近计算组正在首次加载，稍后重新核对落点"));
            return;
        }
        if (owningGroup != null) {
            // ---- 3. 有在线组占用：算力比较决定加入方式（规范"玩家加入世界"）----
            UUID primary = groups.primaryOf(owningGroup);
            // TCP 半开时仍须保留现任的独占权。不能安排副端连入，也不能把存疑占用当空地。
            ControlConnection host = primary == null ? null : HelloHandler.connectionOf(primary);
            if (registry.isExitFrozen(owningGroup) || groupExiting.test(owningGroup)) {
                conn.send(error(msg, "primary_starting", "当前组正在交接，稍后重试"));
                return;
            }
            if (host == null || !host.isOpen() || !host.isResponsive()) {
                conn.send(error(msg, "primary_unresponsive", "目标主客户端暂未响应，正在核实连接"));
                return;
            }
            if (config.singleComputeGroup && !groups.worldReady(primary, host)) {
                conn.send(error(msg, "primary_starting", "正在等待本任主客户端开放游戏连接"));
                return;
            }
            if (repeatSecondary || config.singleComputeGroup || !joinerIsStronger(peer, primary)) {
                // 成员已有本任上传序号时只重发角色。不能根据可能过期的磁盘落点擅自分离。
                if (repeatSecondary || groups.addSecondary(owningGroup, peer)) {
                    out.addProperty("role", "secondary");
                    out.addProperty("groupId", owningGroup.toString());
                    out.addProperty("primaryClientId", primary.toString());
                    conn.send(msg.reply(MessageType.ROLE_ASSIGN, out, null));
                    // 玩家表同步组/角色（HELLO 已建行）+ 重推该组权限名单（成员变了）
                    players.updateGroupRole(peer, owningGroup, "secondary");
                    permissions.refreshForClient(peer);
                    LOGGER.info("[P2P-DIAG] event=role_assigned peer={} role=secondary group={} primary={} target={} 角色指派完成",
                            peer, owningGroup, primary, target.asString());
                    return;
                }
                conn.send(error(msg, "primary_starting", "目标组刚刚变更，稍后重新核对归属"));
                return;
            } else {
                // 玩家首次 tick 可能先同步读取脚下区块，等到原版登录后再申请会令
                // 计算线程卡在尚未完成的合并上。仅提示落点，不授予任何区块读写权。
                // 即使冲突来自四邻也要申请玩家自己的落点；等待新进程启动期间旧组
                // 可能已离开，是否需要合并由届时的真实申请和预同步前的复核决定。
                out.addProperty("joinContact", target.asString());
                LOGGER.info("加入者 {} 算力强于占用组 {} 的主客户端 {}，"
                        + "指派为主客户端，登录前申请落点 {}",
                        peer, owningGroup, primary, target.asString());
            }
        }

        // ---- 4. 无人占用 → 主客户端（规范：主客户端资格含剩余内存门槛）----
        ComputeScore score = computeTable.get(peer);
        if (score == null) {
            LOGGER.warn("客户端 {} 未上报算力，仍指派为主客户端（无其他候选）", peer);
        } else if (score.freeMemoryBytes() < config.minFreeMemoryBytes) {
            // 该区域没有别的组可加入，只能降级放行 —— Phase 3 合并成熟后可改为拒绝
            LOGGER.warn("客户端 {} 可用内存 {}MB 低于主客户端门槛 {}MB，降级放行",
                    peer, score.freeMemoryBytes() / (1024 * 1024),
                    config.minFreeMemoryBytes / (1024 * 1024));
        }
        groups.createGroup(peer);
        if (!config.singleComputeGroup && owningGroup == null)
            starting.put(peer, new Starting(conn, target, groups.primaryAuthority(peer), System.nanoTime()));
        sendPrimaryRole(conn, msg, peer, target, out);
    }

    private void sendPrimaryRole(ControlConnection conn, ControlMessage msg, UUID peer, ChunkKey target, JsonObject out) {
        out.addProperty("role", "primary");
        out.addProperty("groupId", peer.toString());
        out.addProperty("primaryClientId", peer.toString());
        conn.send(msg.reply(MessageType.ROLE_ASSIGN, out, null));
        players.updateGroupRole(peer, peer, "primary");
        permissions.refreshForClient(peer);
        LOGGER.info("[P2P-DIAG] event=role_assigned peer={} role=primary group={} primary={} target={} "
                        + "join_contact={} 角色指派完成",
                peer, peer, peer, target.asString(), out.has("joinContact"));
    }

    /** 稳定组仅在新候选明显更合适时主动合并，任一方内存不达标时先按门槛裁决。 */
    private boolean joinerIsStronger(UUID joiner, UUID incumbentPrimary) {
        return computeTable.shouldReplace(joiner, incumbentPrimary,
                config.minFreeMemoryBytes, config.primaryScoreMarginPercent);
    }

    /**
     * 查目标区块及其四邻的占用组；只认<b>在线</b>组（组表存在且主客户端连接活跃）。
     * 排除请求方自己残留的占用（快速重进时注册表可能还挂着旧占用，等断连清理）。
     */
    private UUID findOwningGroup(ChunkKey target, UUID peer) {
        UUID owner = onlineOwnerOf(target, peer);
        if (owner != null) {
            return owner;
        }
        for (ChunkKey neighbor : target.neighbors4()) {
            owner = onlineOwnerOf(neighbor, peer);
            if (owner != null) {
                return owner;
            }
        }
        return null;
    }

    /** 单区块的在线占用组；空闲/离线/是请求方自己则返回 null。 */
    private UUID onlineOwnerOf(ChunkKey key, UUID peer) {
        UUID owner = registry.ownerOf(key);
        // 退出清单已固定，不能再向即将停服的旧主塞入未收到等待通知的新成员。
        if (owner == null || owner.equals(peer) || !groups.exists(owner)
                || registry.isExitFrozen(owner) || groupExiting.test(owner)) {
            return null;
        }
        UUID primary = groups.primaryOf(owner);
        if (primary == null) {
            return null; // 查询间隙组恰被解散
        }
        ControlConnection primaryConn = HelloHandler.connectionOf(primary);
        return primaryConn != null && primaryConn.isOpen() ? owner : null;
    }

    /**
     * 定位玩家目标区块：读 {@code playerdata/<uuid>.dat} 的 Pos/Dimension；
     * 文件缺失或解析失败回退主世界出生点（首次加入的新玩家）。
     */
    private ChunkKey locatePlayerChunk(UUID player) {
        Path dataFile = server.getWorldPath(LevelResource.PLAYER_DATA_DIR)
                .resolve(player.toString() + ".dat");
        try {
            if (Files.isRegularFile(dataFile)) {
                CompoundTag tag = NbtIo.readCompressed(dataFile,
                        NbtAccounter.create(MAX_PLAYERDATA_BYTES));
                ListTag pos = tag.getList("Pos", Tag.TAG_DOUBLE);
                String dimension = tag.getString("Dimension");
                if (pos.size() == 3 && !dimension.isEmpty()) {
                    int chunkX = ((int) Math.floor(pos.getDouble(0))) >> 4;
                    int chunkZ = ((int) Math.floor(pos.getDouble(2))) >> 4;
                    return new ChunkKey(dimension, chunkX, chunkZ);
                }
            }
        } catch (Exception e) {
            LOGGER.warn("玩家存档解析失败，按出生点处理: {}", dataFile, e);
        }
        BlockPos spawn = server.overworld().getSharedSpawnPos();
        return new ChunkKey(server.overworld().dimension().location().toString(),
                spawn.getX() >> 4, spawn.getZ() >> 4);
    }

    /** 构造保留 _rid 的 ERROR 应答。 */
    private static ControlMessage error(ControlMessage request, String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("code", code);
        out.addProperty("message", message);
        return request.reply(MessageType.ERROR, out, null);
    }
}
