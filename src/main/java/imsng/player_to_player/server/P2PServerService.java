package imsng.player_to_player.server;

import imsng.player_to_player.compute.ComputeHandlers;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.env.EnvSyncServerHandlers;
import imsng.player_to_player.env.EnvironmentPathPolicy;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.proxy.RelayCore;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.JsonRegistryStore;
import imsng.player_to_player.registry.MysqlRegistryStore;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.registry.RegionFileProbe;
import imsng.player_to_player.registry.RegistryHandlers;
import imsng.player_to_player.registry.RegistryMutationJournal;
import imsng.player_to_player.registry.RegistryStore;
import imsng.player_to_player.world.WorldIdentityMarker;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 服务端主服务（{@code mode=server}，DESIGN.md 第 8 节）。
 * <p>
 * 规范"服务端"：装载 MC 服务端但不承担世界主线程运算（tick 挂起由 Mixin 门控），
 * 职责收敛为：区块注册表、玩家表、算力表、环境文件分发、打洞协助、日志收集、
 * （可选）兼任中转。本类在 SERVER_STARTED 时由 {@link imsng.player_to_player.core.P2PBootstrap}
 * 调用 {@link #start}，SERVER_STOPPING 时调用 {@link #stop}，完成上述子系统的组装：
 * <ol>
 *   <li>异步扫描环境清单（规范：服务端的哈希值在服务端启动时计算 —— 扫描含全量文件
 *       SHA-256，可能长达数十秒，绝不能阻塞 MC 启动线程，故丢给 IO 池并以
 *       volatile 字段发布，未就绪期间 HELLO_ACK 的 envReady=false）；</li>
 *   <li>区块注册表（本地 JSON 持久化 + 定期落盘）、玩家表、算力表；</li>
 *   <li>控制服务器（独立 TCP 端口，默认 25580）并挂接全部消息处理器；</li>
 *   <li>按配置兼任中转（规范：服务端可以选择自己是否作为中转服务端）。</li>
 * </ol>
 * <p>
 * 静态单例状态：volatile 保证可见性，start/stop 以类锁串行化，两者均幂等。
 */
public final class P2PServerService {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/server");

    // ---------------------------------------------------------- 运行期单例状态

    /** 服务是否已启动（volatile：stop 与 start 可能来自不同线程）。 */
    private static volatile boolean running;

    /** 实时环境快照管理器；首轮不可变快照发布前 HELLO 返回 envReady=false。 */
    private static volatile EnvironmentSnapshotManager environmentSnapshots;
    private static volatile AutoCloseable environmentUpdates;
    /** 独立于环境文件版本的权威世界字段服务。 */
    private static volatile imsng.player_to_player.metadata.MetadataService worldMetadata;

    private static volatile ControlServer controlServer;
    private static volatile DisconnectCleanupQueue disconnectQueue;
    private static volatile ChunkRegistry chunkRegistry;
    /** 按世界实例保存的珍珠交接记录，关服时排空写入队列。 */
    private static volatile PearlHandlers pearlHandlers;
    /** 区块归属变化的批量提示；关闭时清空尚未发送的旧世界事件。 */
    private static volatile OwnershipChangeBroadcaster ownershipChanges;
    private static volatile DurableChunkJournal durableChunkJournal;
    private static volatile ChunkDataHandlers tickMaterializer;
    private static volatile PlayerTable playerTable;
    private static volatile ComputeTable computeTable;
    private static volatile GroupTable groupTable;
    /** 合并/分离协调器（Phase 3）。 */
    private static volatile MergeCoordinator mergeCoordinator;
    /** 权限下发（Phase 4 收口：本地权限位按 ops 名单落地）。 */
    private static volatile PermissionRelay permissionRelay;
    /** 兼任中转时的中转核心；不兼任则为 null。 */
    private static volatile RelayCore relayCore;

    private P2PServerService() {
    }

    /** 全局事件派发不得穿过合并/分离的尾部快照窗口。 */
    public static boolean isGroupTransitioning(UUID group) {
        MergeCoordinator coordinator = mergeCoordinator;
        return coordinator != null && coordinator.isTransitioning(group);
    }

    // ------------------------------------------------------------------ 启动

    /**
     * 启动服务端主服务（SERVER_STARTED 事件回调；幂等）。
     *
     * @param server 已完成启动的 MC 服务器实例（世界目录/存档名此时已就绪）
     */
    public static synchronized void start(MinecraftServer server) {
        if (running) {
            return;
        }

        NodeContext ctx = NodeContext.get();
        GlobalConfig config = ctx.config();
        P2PPaths paths = ctx.paths();

        // a. 服务端根 = 游戏目录（环境文件定义基于它）；世界根 = 存档根目录（region 文件在其下）
        Path serverRoot = FabricLoader.getInstance().getGameDir();
        Path worldRoot = server.getWorldPath(LevelResource.ROOT);

        // a2. 世界身份校验：本模组的运行期状态目录（chunk-journal/registry/exit-*）不随
        //     世界名分割，世界被替换/重置后旧 WAL 仍会被 RegionFileProbe 当作"服务端已有
        //     数据"，把旧世界区块下发给新世界。必须在这些状态被加载前完成识别与隔离。
        WorldIdentityMarker worldMarker;
        imsng.player_to_player.metadata.MetadataStore recovered;
        try {
            worldMarker = WorldIdentityMarker.bind(paths, worldRoot,
                    server.getWorldData().getLevelName(), server.getWorldData().worldGenOptions().seed());
            recovered = imsng.player_to_player.metadata.MetadataRecovery.open(server, worldMarker, paths.metadataDir());
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("世界身份核验或旧状态隔离失败，停止加载 P2P 世界数据", failure);
        }

        // b. 版本化不可变环境快照：排除表 = 管理员配置 + 实际存档的维度数据。
        //    管理器后台构建首版，随后 WatchService 变化监听 + 60 秒校验实时更新；
        //    清单与文件内容均绑定同一 snapshotId，运行中的 level.dat 不再造成失配。
        List<String> scanExclusions = new ArrayList<>();
        if (config.nonEnvironmentPaths != null) {
            scanExclusions.addAll(config.nonEnvironmentPaths); // GSON 反序列化可能为 null，防御
        }
        scanExclusions.addAll(worldDataExclusions(serverRoot, worldRoot));
        var enabledPacks = new java.util.HashSet<String>();
        for (var pack : recovered.snapshot().data().getCompound("DataPacks").getList("Enabled", 8))
            enabledPacks.add(pack.getAsString());
        // 对每一份新发行环境执行统一的依赖、数据包与分发检查。损坏的服主策略禁止退回无规则模式。
        imsng.player_to_player.env.pack.PackRules rules;
        imsng.player_to_player.env.EnvironmentIdentity publisher;
        try {
            rules = imsng.player_to_player.env.pack.PackRules.load(paths.environmentRules());
            publisher = imsng.player_to_player.env.EnvironmentIdentity.open(paths.publisherIdentity());
            LOGGER.info("环境发布者公钥 SHA-256 {}", publisher.fingerprint());
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("环境分发配置读取失败", invalid);
        }
        String loaderVersion = FabricLoader.getInstance().getModContainer("fabricloader").orElseThrow()
                .getMetadata().getVersion().getFriendlyString();
        EnvironmentSnapshotManager snapshots = new EnvironmentSnapshotManager(
                serverRoot, paths.environmentSnapshotsDir(), scanExclusions, config.envSnapshotRetentionMinutes,
                new imsng.player_to_player.env.EnvironmentPublisher(rules, enabledPacks, loaderVersion, paths.environmentReport()));
        snapshots.start();

        // c. 运行期区块 WAL 先恢复，再创建注册表。WAL 是 MCA 的领先视图，服务端
        // 重启后即使后台物化尚未完成，新的 claim 也必须走服务端数据读取路径。
        DurableChunkJournal durableJournal = new DurableChunkJournal(
                paths.durableChunkJournalDir());

        // c. 区块注册表：后端选择（Phase 4：MySQL 可选，连接失败回退 JSON —— 注册表
        //    可用性优先于后端偏好）+ 世界 region 文件探测器（hasServerData 判定用）
        RegistryStore store = null;
        if (config.mysql != null && config.mysql.enabled) {
            try {
                store = MysqlRegistryStore.connect(config.mysql, worldMarker.registryNamespace);
                LOGGER.info("区块注册表使用 MySQL 后端: {}", store.describe());
            } catch (Exception e) {
                LOGGER.error("MySQL 注册表后端连接失败，回退 JSON 文件后端", e);
            }
        }
        if (store == null) {
            store = new JsonRegistryStore(paths.registryDir());
        }
        ChunkRegistry registry = new ChunkRegistry(
                store, new RegionFileProbe(worldRoot, durableJournal::contains),
                new RegistryMutationJournal(paths.registryMutationJournal()));
        registry.load();            // 恢复上次运行的占用状态（服务端重启不丢注册表）
        registry.startAutoPersist(); // 定期落盘（scheduler 驱动，崩溃最多丢一个周期）
        PlayerTable players = new PlayerTable();
        ComputeTable computes = new ComputeTable();
        GroupTable groups = new GroupTable(durableJournal::durableEpoch);
        OwnershipChangeBroadcaster ownershipBroadcaster = new OwnershipChangeBroadcaster(groups);
        registry.setOwnershipChangeListener(ownershipBroadcaster::changed);

        // 世界名：HELLO_ACK 下发，客户端据此拼 <IP>+<世界名> 世界文件夹
        String worldName = server.getWorldData().getLevelName();

        // c/d. 控制服务器 + 全部消息处理器
        ControlServer control = new ControlServer(config.controlPort);
        worldMetadata = new imsng.player_to_player.metadata.MetadataService(
                server, groups, registry, players, control, recovered);
        // 权限下发（Phase 4 收口）：物理服务端 ops 名单是唯一权威，按"组 → 组成员"
        // 把真实等级推给该组主客户端，由它在自己的集成服务端精确落权。
        PermissionRelay permissions = new PermissionRelay(server, groups);
        permissions.start();
        control.on(MessageType.HELLO,
                new HelloHandler(config, computes, snapshots, worldName, players, permissions, server.usesAuthentication()));
        EnvSyncServerHandlers.register(control, snapshots, config, id -> true, publisher);
        // 使用实际磁盘存档路径；显示名可能与 level-name 完全不同。
        String worldRelativePath = serverRoot.toAbsolutePath().normalize()
                .relativize(worldRoot.toAbsolutePath().normalize()).toString().replace('\\', '/');
        EnvironmentPreflightServer.install(control, snapshots, worldName, worldRelativePath,
                EnvironmentPreflightServer.readGameSettings(serverRoot), control::boundPort, groups, config);
        environmentUpdates = EnvironmentUpdateServer.register(control, snapshots, serverRoot,
                groups, config, worldRelativePath);
        // 区块数据面（Phase 2）：CHUNK_DATA_REQUEST 下发 / CHUNK_DATA_UPLOAD 实时上行；
        // 返回的写回接口交给 RegistryHandlers 处理 CHUNK_RELEASE 携带的最终数据
        ChunkDataHandlers chunkData = ChunkDataHandlers.register(
                control, server, registry, durableJournal);
        MergeCheckpointStore checkpoints = new MergeCheckpointStore(durableJournal,
                server.getWorldPath(LevelResource.PLAYER_DATA_DIR), chunkData);
        chunkData.materializeRecovered();
        var standby = new StandbyElection(config, groups, computes);
        ComputeHandlers.register(control, computes, standby::plan);
        LogCollector.register(control, paths.logsDir());
        P2PBrokerHandlers.register(control, config);
        // 合并/分离协调器（Phase 3）：MERGE_REQUEST/PROGRESS + SPLIT_REQUEST
        MergeCoordinator merges = MergeCoordinator.register(
                control, config, registry, groups, computes, players, permissions, chunkData, checkpoints::apply);
        PrimaryExitHandoff exitHandoff = new PrimaryExitHandoff(config, groups, computes, players,
                HelloHandler::connectionOf, ignored -> permissions.pushAll(), merges::queueFollowers);
        merges.setExitHandoffGate(exitHandoff::isExiting);
        // 主客户端耐久退出：pending 元数据先落盘保护组占用，最终数据齐全并刷盘后
        // committed；客户端断线/服务端重启均可用同一 shutdownId 幂等恢复。
        ExitTransactionLedger exitLedger = new ExitTransactionLedger(
                new ExitTransactionStore(paths.exitTransactionsDir()));
        // 世界 WAL 的 committed 事实比可能仍停留在 pending 的事务元数据更新；
        // 必须在开放网络前合并，确保 ACK 后崩溃仍能继续物化与 ownership 清理。
        exitLedger.restoreDurableCommits(durableJournal.exitCommits());
        // 只有退出账本中的 cleanupComplete 已经刷盘才能丢弃冗余复合载荷。先核对 WAL
        // 与事务清单，避免在旧版迁移时跳过尚未完成的正式玩家写入或区块释放。
        for (var entry : durableJournal.exitCommits().values()) {
            var manifest = entry.payload().manifest();
            if (exitLedger.isCleanupComplete(manifest.clientId(), manifest.shutdownId()))
                durableJournal.retireExit(manifest);
        }
        ExitPayloadStore exitPayloads = new ExitPayloadStore(
                paths.exitPayloadsDir(),
                (playerId, gzipNbt) -> PlayerDataFileStore.write(
                        server.getWorldPath(LevelResource.PLAYER_DATA_DIR),
                        playerId, gzipNbt),
                new ExitPayloadStore.ChunkAccess() {
                    @Override
                    public boolean validate(UUID groupId,
                                            imsng.player_to_player.registry.ChunkKey key,
                                            byte[] gzipNbt, boolean preserveExisting) {
                        return chunkData.validateExit(
                                groupId, key, gzipNbt, preserveExisting);
                    }

                    @Override
                    public boolean write(UUID groupId,
                                         imsng.player_to_player.registry.ChunkKey key,
                                         byte[] gzipNbt, boolean preserveExisting) {
                        return chunkData.writeExit(
                                groupId, key, gzipNbt, preserveExisting);
                    }

                    @Override
                    public void materialize(UUID groupId,
                                            imsng.player_to_player.registry.ChunkKey key,
                                            byte[] gzipNbt) {
                        chunkData.materializeDurable(key, gzipNbt);
                    }

                    @Override
                    public void materializeBatch(
                            UUID groupId,
                            List<imsng.player_to_player.group.ChunkDelta> deltas) {
                        chunkData.materializeDurableBatch(deltas);
                    }

                    @Override
                    public void flush() {
                        chunkData.flushAll();
                    }
                }, durableJournal);
        DisconnectCleanupBarrier disconnectCleanups =
                new DisconnectCleanupBarrier();
        ExitTransactionHandlers exits = new ExitTransactionHandlers(
                exitLedger,
                (peerId, requested) -> {
                    if (peerId == null || !peerId.equals(requested.clientId())
                            || !peerId.equals(requested.groupId())) {
                        return null;
                    }
                    // 旧连接若已发布普通断连清理，必须等 ownership 释放与组表删除
                    // 全部完成后再判断在线组/orphan，避免旧 release 删除新 BEGIN 的保护。
                    disconnectCleanups.await(peerId);
                    UUID currentPrimary = groups.primaryOf(requested.groupId());
                    boolean recoverOrphan = currentPrimary == null
                            && !groups.exists(requested.groupId());
                    if (!recoverOrphan && !peerId.equals(currentPrimary)) {
                        return null;
                    }
                    Set<UUID> currentMembers;
                    if (recoverOrphan) {
                        // 注册表会把请求玩家清单与服务端断连时耐久记录的组成员严格比对；
                        // 未通过前这里只保留候选值，不能单凭客户端声明授权玩家文件。
                        currentMembers = requested.playerIds();
                    } else {
                        currentMembers = groups.membersOf(requested.groupId());
                        if (currentMembers.isEmpty()
                                || !currentMembers.containsAll(requested.playerIds())) {
                            return null;
                        }
                    }
                    // 先关闭新合并/分离入口，再中止已有会话，避免 abort 与 freeze 之间
                    // 插入一轮新合并。登记失败或授权失效时只撤销本事务自己的门槛。
                    exitHandoff.reserve(requested);
                    try {
                        // 正常退出接替未提交的分离等待；异常断线的 abortInvolving 会给
                        // 离组成员发送 SPLIT_FAILED，导致其先退出控制会话而漏掉接管。
                        merges.preparePrimaryExit(requested.groupId());
                        if (!recoverOrphan) {
                            // reserve与ROLE的检查/加成员共用组表写锁；在abort完成后重取
                            // 最终成员，纳入恰在reserve之前完成准入的玩家，不能沿用旧快照。
                            currentMembers = groups.withMutationLock(() -> {
                                if (!peerId.equals(groups.primaryOf(requested.groupId()))) return null;
                                Set<UUID> members = groups.membersOf(requested.groupId());
                                return members.containsAll(requested.playerIds()) ? members : null;
                            });
                            if (currentMembers == null) {
                                exitHandoff.cancelUnpersisted(requested);
                                return null;
                            }
                        }
                        Set<imsng.player_to_player.registry.ChunkKey> currentClaims =
                                new HashSet<>(registry.freezeOrRecoverForExit(
                                        requested.groupId(), requested.chunks(),
                                        requested.playerIds(), recoverOrphan));
                        return new imsng.player_to_player.group.ExitManifest(
                                requested.shutdownId(), requested.clientId(),
                                requested.groupId(), currentMembers, currentClaims);
                    } catch (RuntimeException failure) {
                        exitHandoff.cancelUnpersisted(requested);
                        throw failure;
                    }
                },
                new ExitTransactionHandlers.PendingProtection() {
                    @Override
                    public void protect(imsng.player_to_player.group.ExitManifest manifest) {
                        registry.restoreExitProtection(
                                manifest.groupId(), manifest.chunks());
                    }

                    @Override
                    public void awaitHandoff(imsng.player_to_player.group.ExitManifest manifest) {
                        // 每个仍在线成员先确认已保留控制会话并退出旧游戏连接；
                        // 该屏障完成之前不能返回 EXIT_BEGIN 许可原主停止计算进程。
                        exitHandoff.prepare(manifest);
                    }

                    @Override
                    public void cancelUnpersisted(
                            imsng.player_to_player.group.ExitManifest manifest) {
                        registry.cancelExitProtection(manifest.groupId());
                        exitHandoff.cancelUnpersisted(manifest);
                    }
                },
                exitPayloads,
                chunkData::flushAll,
                new ExitTransactionHandlers.CommitCleanup() {
                    @Override
                    public void cleanup(imsng.player_to_player.group.ExitManifest manifest) {
                        exitHandoff.complete(manifest, () -> registry.completeExitDurably(
                                manifest.groupId(), manifest.chunks()));
                    }

                    @Override
                    public void completed(imsng.player_to_player.group.ExitManifest manifest) {
                        durableJournal.retireExit(manifest);
                        exitHandoff.forget(manifest);
                    }
                },
                imsng.player_to_player.util.ThreadPools.io(),
                // BEGIN 屏障任务必须与业务帧分池：它排在 io 队列里时，池内等待该屏障的
                // 业务帧会把线程占满，形成永久死锁（见 ExitTransactionHandlers 完整构造器）。
                // 用恒定单线程执行器而不是"每帧一条专用线程"——这条帧是网络触发的。
                imsng.player_to_player.util.ThreadPools.exitBarrierExecutor(),
                HelloHandler::withCurrentSession,
                durableJournal);
        exits.register(control);
        chunkData.setExitTransactions(exits);
        var tickFrames = TickHandlers.register(control, config, registry, groups, players, durableJournal,
                checkpoints, chunkData, exits);
        RegistryHandlers.register(
                control, registry, players, chunkData.releaseWriteback(), exits, groups);
        // 玩家实时上行在 EXIT_BEGIN 后必须被拒绝，防旧 IO 任务覆盖最终玩家文件。
        PlayerDataHandlers.register(control, server, groups, exits);
        // 角色指派（Phase 2）：正常重进前先结束强杀遗留的 pending，保留实时数据。
        control.on(MessageType.ROLE_REQUEST,
                new RoleAssignHandler(server, config, registry, groups, computes,
                        clientId -> {
                            disconnectCleanups.await(clientId);
                            exits.awaitPendingBegins(clientId);
                        },
                        exits::abandonPendingForRejoinNow, players, permissions,
                        exitHandoff::isExiting));
        // 启动网络入口前恢复 pending 冻结，并补做 committed 的暂存应用/清理。
        // committed 是必须完成的耐久意图，磁盘暂时不可用时不能跳过后开放新会话。
        int recoveryAttempt = 0;
        while (true) {
            recoveryAttempt++;
            try {
                exits.recoverDurableState();
                // 重启后原主进程已失联，组表为空。先保护待退出事务，再释放其余占用，
                // 防止玩家重进时撞上永远无法建立预连接的旧组。
                int orphaned = registry.releaseOrphanedClaimsAtStartup();
                if (orphaned > 0) LOGGER.info("启动时耐久释放了 {} 个遗留区块占用", orphaned);
                break;
            } catch (Exception e) {
                LOGGER.error("恢复退出事务或清理区块占用第 {} 次失败，1 秒后继续重试",
                        recoveryAttempt, e);
                sleepUninterruptibly(1, TimeUnit.SECONDS);
            }
        }
        // 指令/聊天路由（Phase 4）：COMMAND_RELAY 由服务端唯一裁定（真实权限 + 形状规则 +
        // 区块归属预检），再分组广播执行；CHAT_RELAY 全网分发。
        CommandChatHandlers.register(control, server, groups, players, registry, permissions);
        MonitorService.register(control, server, groups, players, registry, computes, durableJournal, merges,
                id -> config.durableTickCommits ? tickFrames.progress(id, standby.progress(id)) : null);
        // 末影珍珠交接路由（Phase 4）：PEARL_HANDOFF 转发目标组 / PEARL_LANDED 回程抛出者组
        PearlHandlers pearls = PearlHandlers.register(control, groups, registry,
                paths.registryDir(), java.util.UUID.fromString(worldMarker.instanceId));

        // e. 断连等待不得占住 Netty 事件循环。完成旧 BEGIN 后才判断是否需要普通释放。
        var recovery = new PrimaryRecovery(config, groups, computes, players, registry, durableJournal,
                server.getWorldPath(LevelResource.PLAYER_DATA_DIR), permissions::pushAll, merges::queueFollowers,
                () -> running && controlServer == control);
        var cleanupQueue = new DisconnectCleanupQueue(registry, groups, disconnectCleanups, chunkData::flushAll, recovery);
        control.onDisconnect(conn -> {
            tickFrames.disconnected(conn);
            UUID peerId = conn.peerId();
            if (peerId == null) return;
            exits.afterPendingBegins(peerId, () -> {
                // 异步完成时可能已经换过服务器实例。停机由最终检查点与下次启动恢复接管。
                if (!running || controlServer != control) {
                    HelloHandler.unregister(peerId, conn);
                    return;
                }
                var cleanup = new java.util.concurrent.atomic.AtomicReference<Runnable>();
                // 会话摘除、冻结与清理屏障的发布必须在同一把锁内完成。
                if (!HelloHandler.unregisterIfCurrent(peerId, conn, () -> {
                    if (!exits.isProtectedNow(peerId)) {
                        cleanup.set(cleanupQueue.prepare(peerId));
                    }
                    players.remove(peerId);
                    computes.remove(peerId);
                    standby.forget(peerId);
                })) {
                    LOGGER.info("客户端 {} 的旧连接断开，新连接已接管，跳过全局状态清理", peerId);
                    return;
                }
                try {
                    permissions.pushAll();
                    merges.abortInvolving(peerId);
                } finally {
                    // 通知失败也不能遗留一个永远没人完成的清理屏障。
                    if (cleanup.get() != null) cleanup.get().run();
                    else LOGGER.info("主客户端 {} 处于耐久退出事务中，断线后保留组与区块占用", peerId);
                }
            });
        });
        IdleSimulation.start(server, control, registry, players, groups, durableJournal, chunkData);
        control.start();

        // f. 兼任中转：未指定外部中转地址且配置允许时，在本进程再起一个中转端口
        //   （规范：服务端可以选择自己是否作为中转服务端；复用 proxy 包的 RelayCore）
        RelayCore relay = null;
        String relayAddr = config.relayServerAddress == null ? "" : config.relayServerAddress.trim();
        if (config.serverActsAsRelay && relayAddr.isEmpty()) {
            relay = new RelayCore(config.relayPort);
            relay.start();
            LOGGER.info("服务端兼任中转 (relayPort={})", relay.boundPort());
        }

        // g. 端口同步（MC 自定义通道）：把本机实际绑定的控制/中转端口发布出去，
        //    每个客户端加入时由 PortSyncServer 下发。客户端本地 controlPort 与服务端
        //    不一致时，旧实现会完全连不上控制面（控制端口无法由控制连接自己告知）。
        //    外部中转不代表本机端口，下发 0；HELLO_ACK 仍会下发完整中转地址。
        int boundControlPort = control.boundPort();
        int boundRelayPort = relay != null ? relay.boundPort() : 0;
        if (boundControlPort > 0) {
            PortSyncServer.publish(boundControlPort, Math.max(0, boundRelayPort));
            LOGGER.info("端口同步已发布: controlPort={}, relayPort={}",
                    boundControlPort, Math.max(0, boundRelayPort));
        } else {
            LOGGER.warn("控制端口绑定异常，本次运行不发布端口同步（客户端将回退本地配置）");
        }

        // 全部组件就绪后统一发布（volatile 写），stop() 据此收尾
        chunkRegistry = registry;
        pearlHandlers = pearls;
        ownershipChanges = ownershipBroadcaster;
        durableChunkJournal = durableJournal;
        tickMaterializer = chunkData;
        durableJournal.startMaintenance(config.chunkJournalSegmentMiB * 1024L * 1024L);
        playerTable = players;
        computeTable = computes;
        groupTable = groups;
        mergeCoordinator = merges;
        permissionRelay = permissions;
        environmentSnapshots = snapshots;
        disconnectQueue = cleanupQueue;
        controlServer = control;
        relayCore = relay;
        running = true;

        LOGGER.info("P2P 服务端主服务已启动: controlPort={}, 世界={}", boundControlPort, worldName);
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 根据实际存档根目录动态生成维度数据目录的排除项（region/poi/entities/DIM-1/DIM1）。
     * <p>
     * 背景：内置排除表只硬编码了 "world/" 前缀，但 server.properties 的 level-name
     * 可以不是 "world"（如 myworld），此时数 GB 的区块数据会被算入环境清单分发给
     * 所有客户端。这里用 {@code server.getWorldPath(LevelResource.ROOT)} 拿到的
     * 真实存档目录相对服务端根拼出排除项（EnvironmentScanner 保留 "world/" 兜底）。
     * 返回的相对路径统一规范化为正斜杠（Windows 下 relativize 产生反斜杠）。
     *
     * @param serverRoot 服务端根目录（环境清单的扫描根）
     * @param worldRoot  实际存档根目录（LevelResource.ROOT，形如 <root>/<level-name>/）
     * @return 追加到扫描排除表的相对路径列表；存档不在服务端根下（异常布局）时为空
     */
    private static List<String> worldDataExclusions(Path serverRoot, Path worldRoot) {
        List<String> exclusions = new ArrayList<>();
        Path normalizedServerRoot = serverRoot.toAbsolutePath().normalize();
        Path normalizedWorldRoot = worldRoot.toAbsolutePath().normalize();
        if (!normalizedWorldRoot.startsWith(normalizedServerRoot)) {
            // 存档目录不在服务端根下（自定义 universe 等布局）：本就不会被扫进清单，无需排除
            return exclusions;
        }
        // Windows 下 relativize 产生反斜杠，统一规范化为正斜杠（排除表约定正斜杠比较）
        String worldPrefix = normalizedServerRoot.relativize(normalizedWorldRoot)
                .toString().replace('\\', '/');
        for (String dim : List.of("region", "poi", "entities", "DIM-1", "DIM1")) {
            exclusions.add(worldPrefix.isEmpty() ? dim : worldPrefix + "/" + dim);
        }
        // 玩家存档每秒耐久回传，但它属于世界数据而非模组环境；和下载端/中转端共用
        // 同一规则，避免保存位置/背包触发全环境哈希、临时复制及版本发布。
        exclusions.addAll(EnvironmentPathPolicy.worldMetadataExclusions(
                normalizedServerRoot, normalizedWorldRoot));
        return exclusions;
    }

    private static void sleepUninterruptibly(long duration, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(duration);
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(remaining);
            } catch (InterruptedException ignored) {
                // 异常断连清理只有完成耐久释放后才能结束。
            }
        }
    }

    // ------------------------------------------------------------------ 停止

    /** 停止服务端主服务（SERVER_STOPPING 事件回调；幂等，各组件亦自身幂等）。 */
    public static synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        var metadata = worldMetadata;
        worldMetadata = null;
        if (metadata != null) {
            try { metadata.close(); }
            catch (java.io.IOException error) { LOGGER.error("最终世界元数据检查点失败", error); }
        }
        EnvironmentPreflightServer.clear();
        AutoCloseable updates = environmentUpdates;
        environmentUpdates = null;
        if (updates != null) {
            try { updates.close(); }
            catch (Exception error) { LOGGER.warn("关闭环境更新服务失败", error); }
        }

        OwnershipChangeBroadcaster ownershipBroadcaster = ownershipChanges;
        ownershipChanges = null;
        if (ownershipBroadcaster != null) {
            ownershipBroadcaster.close();
        }

        // 顺序：先停网络入口（不再有新请求），再持久化注册表，最后停中转
        ControlServer control = controlServer;
        controlServer = null;
        if (control != null) {
            control.stop();
        }
        DisconnectCleanupQueue queue = disconnectQueue;
        disconnectQueue = null;
        if (queue != null) queue.close();
        IdleSimulation.stop();
        PearlHandlers pearls = pearlHandlers;
        pearlHandlers = null;
        if (pearls != null) {
            pearls.close();
        }

        EnvironmentSnapshotManager snapshots = environmentSnapshots;
        environmentSnapshots = null;
        if (snapshots != null) {
            snapshots.stop();
        }

        ChunkRegistry registry = chunkRegistry;
        chunkRegistry = null;
        if (registry != null) {
            registry.setOwnershipChangeListener(null);
            registry.shutdown(); // 停自动落盘并做最终 persist
        }
        // 网络入口和断线清理都已结束，仍处于 SERVER_STOPPING，可安全排空最后一批原版视图。
        ChunkDataHandlers materializer = tickMaterializer;
        tickMaterializer = null;
        if (materializer != null) materializer.drainTickWrites();
        DurableChunkJournal durable = durableChunkJournal;
        durableChunkJournal = null;
        if (durable != null) {
            // WAL 已在每个批次 ACK 前 force；关闭时只关闭句柄，不删除日志。日志由后台
            // 物化和下一次启动恢复共同消费，避免停服阶段再次同步遍历所有区块。
            durable.close();
        }

        RelayCore relay = relayCore;
        relayCore = null;
        if (relay != null) {
            relay.stop();
        }

        playerTable = null;
        computeTable = null;
        PermissionRelay permissions = permissionRelay;
        permissionRelay = null;
        if (permissions != null) {
            permissions.shutdown();
        }
        MergeCoordinator merges = mergeCoordinator;
        mergeCoordinator = null;
        if (merges != null) {
            merges.shutdown();
        }
        GroupTable groups = groupTable;
        groupTable = null;
        if (groups != null) {
            groups.clear();
        }
        HelloHandler.clearAll(); // 清静态在线/NAT 映射，保证下次 start 干净
        PortSyncServer.clear();  // 停止后不再向新连接下发端口（重启时重新发布）

        LOGGER.info("P2P 服务端主服务已停止");
    }
}
