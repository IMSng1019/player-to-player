package imsng.player_to_player.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.DiagnosticThrottle;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 主客户端耐久退出协议处理器。
 * <p>
 * Minecraft 存储操作通过小接口注入，使协议状态机可用同步假实现测试；生产环境把执行器
 * 指向 IO 池。所有成功应答都发生在对应写入完成之后，不能把“已进入线程池”误当成落盘。
 */
public final class ExitTransactionHandlers {

    private static final Logger LOGGER =
            LoggerFactory.getLogger("player_to_player/exit-handler");
    /** 退出失败后客户端会无限重试。按固定的消息类型限频，避免大批次重放淹没最初故障。 */
    private final Map<MessageType, DiagnosticThrottle> rejected = new ConcurrentHashMap<>();
    private final DiagnosticThrottle cleanupFailures = new DiagnosticThrottle(30);

    @FunctionalInterface
    public interface BeginAuthorizer {
        /** 返回服务端冻结后的权威清单；拒绝时返回 null。 */
        ExitManifest authorize(UUID peerId, ExitManifest requested);
    }

    @FunctionalInterface
    public interface PlayerSink {
        boolean write(UUID playerId, byte[] gzipNbt);
    }

    @FunctionalInterface
    public interface PendingProtection {
        void protect(ExitManifest manifest);

        default void cancelUnpersisted(ExitManifest manifest) {
        }

        /** 已持久化保护后、退出许可回复前的成员确认；调用时不持HELLO会话条带锁。 */
        default void awaitHandoff(ExitManifest manifest) { }
    }

    public interface ChunkSink {
        default boolean validate(UUID groupId, ChunkKey key, byte[] gzipNbt,
                                 boolean preserveExisting) {
            return true;
        }

        boolean write(UUID groupId, ChunkKey key, byte[] gzipNbt,
                      boolean preserveExisting);

        void flush();
    }

    public interface PayloadStore {
        boolean stagePlayer(ExitManifest manifest, UUID playerId, byte[] gzipNbt);

        boolean stageChunk(ExitManifest manifest, ChunkKey key, byte[] gzipNbt,
                           boolean preserveExisting);

        /**
         * v5 退出尾部批次的默认兼容实现。生产 {@link ExitPayloadStore} 会覆盖此方法，
         * 把整批二进制写成一个可重建文件，避免退化为逐区块临时文件写入。
         */
        default boolean stageChunkBatch(ExitManifest manifest,
                                        ChunkDeltaBatch batch) {
            for (ChunkDelta delta : batch.deltas()) {
                if (!stageChunk(manifest, delta.key(), delta.payload(), false)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * 从可重建暂存区组装最终复合 WAL 载荷。只有启用 v5 世界 WAL 的生产路径调用；
         * 旧测试/兼容实现可继续只实现 stage/apply。
         */
        default ExitCommitPayload prepareCommit(
                ExitManifest manifest,
                ExitTransactionLedger.ChunkDisposition disposition) {
            throw new UnsupportedOperationException("未配置退出复合提交组装器");
        }

        void apply(ExitManifest manifest,
                   ExitTransactionLedger.ChunkDisposition disposition);

        void discard(ExitManifest manifest);
    }

    @FunctionalInterface
    public interface SessionGuard {
        boolean run(ControlConnection connection, BooleanSupplier action);
    }

    @FunctionalInterface
    public interface CommitCleanup {
        void cleanup(ExitManifest manifest);

        /** 完成标记已耐久落盘，此后不会再执行 cleanup，可回收其幂等接管状态。 */
        default void completed(ExitManifest manifest) { }
    }

    private final ExitTransactionLedger ledger;
    private final BeginAuthorizer authorizer;
    private final PendingProtection pendingProtection;
    private final PayloadStore payloadStore;
    private final Runnable flushRealtime;
    private final SessionGuard sessionGuard;
    private final CommitCleanup cleanup;
    private final Executor executor;
    /** BEGIN 屏障任务专用执行器（生产 = 专用阻塞线程；见完整构造器注释的死锁说明）。 */
    private final Executor barrierExecutor;
    /** 非空表示启用 v5 复合世界 WAL，最终 ACK 不再等待正式物化。 */
    private final DurableChunkJournal durableJournal;
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> beginBarriers =
            new ConcurrentHashMap<>();
    /** 让"发布屏障 + 入队 BEGIN 任务"成为一个原子步（见 handleBegin 注释的死锁说明）。 */
    private final Object beginSubmitLock = new Object();
    private final ConcurrentHashMap<UUID, Boolean> cleanupTasks =
            new ConcurrentHashMap<>();
    /**
     * 同一退出事务的正式数据应用与 ownership/组表清理必须严格串行。
     *
     * <p>后台 ACK 后清理、服务端启动恢复以及 ROLE_REQUEST 重进恢复都可能同时
     * 到达这里。只依赖 ledger 的分步状态检查会形成 check-then-act 竞态，使旧退出
     * 快照重复覆盖玩家文件，并让较慢的旧清理误删已经重建的新组。</p>
     */
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> cleanupBarriers =
            new ConcurrentHashMap<>();
    private final ExitPayloadAssembler payloadAssembler = new ExitPayloadAssembler();

    public ExitTransactionHandlers(ExitTransactionLedger ledger,
                                   BeginAuthorizer authorizer,
                                   PendingProtection pendingProtection,
                                   PlayerSink playerSink,
                                   ChunkSink chunkSink,
                                   CommitCleanup cleanup,
                                   Executor executor) {
        this(ledger, authorizer, pendingProtection,
                new VolatilePayloadStore(playerSink, chunkSink),
                chunkSink::flush, cleanup, executor,
                (connection, action) -> action.getAsBoolean());
    }

    public ExitTransactionHandlers(ExitTransactionLedger ledger,
                                   BeginAuthorizer authorizer,
                                   PendingProtection pendingProtection,
                                   PayloadStore payloadStore,
                                   Runnable flushRealtime,
                                   CommitCleanup cleanup,
                                   Executor executor) {
        this(ledger, authorizer, pendingProtection, payloadStore,
                flushRealtime, cleanup, executor,
                (connection, action) -> action.getAsBoolean(), null);
    }

    public ExitTransactionHandlers(ExitTransactionLedger ledger,
                                   BeginAuthorizer authorizer,
                                   PendingProtection pendingProtection,
                                   PayloadStore payloadStore,
                                   Runnable flushRealtime,
                                   CommitCleanup cleanup,
                                   Executor executor,
                                   SessionGuard sessionGuard) {
        this(ledger, authorizer, pendingProtection, payloadStore, flushRealtime, cleanup,
                executor, executor, sessionGuard, null);
    }

    public ExitTransactionHandlers(ExitTransactionLedger ledger,
                                   BeginAuthorizer authorizer,
                                   PendingProtection pendingProtection,
                                   PayloadStore payloadStore,
                                   Runnable flushRealtime,
                                   CommitCleanup cleanup,
                                   Executor executor,
                                   SessionGuard sessionGuard,
                                   DurableChunkJournal durableJournal) {
        this(ledger, authorizer, pendingProtection, payloadStore, flushRealtime, cleanup,
                executor, executor, sessionGuard, durableJournal);
    }

    /**
     * 完整构造器：{@code barrierExecutor} 专门跑 EXIT_BEGIN 的屏障任务。
     * <p>
     * 为什么 BEGIN 任务不能与业务帧共用有界 io 池（<b>曾实测为死锁，勿合并</b>）：
     * 屏障在 BEGIN 任务<b>入队之前</b>就对 {@link #writeRealtimeIfAllowed} 可见，而任何
     * "在 EXIT_BEGIN 之前到达、却排在它之后出队"的 claim/上行/释放帧都会 join 这个屏障。
     * 于是当池内线程恰好被这些等待者占满时，排在队尾的 BEGIN 任务永远拿不到线程来
     * {@code complete} 屏障 —— 固定线程池下就是永久死锁（无界 cached pool 时代每条任务都
     * 新建线程，掩盖了这个结构问题）。生产装配传 {@code ThreadPools.exitBarrierExecutor()}
     * （恒定单线程、与 io 池隔离，且不会因网络帧而不断建线程）；
     * 测试传与业务帧相同的执行器以便按序驱动。
     */
    public ExitTransactionHandlers(ExitTransactionLedger ledger,
                                   BeginAuthorizer authorizer,
                                   PendingProtection pendingProtection,
                                   PayloadStore payloadStore,
                                   Runnable flushRealtime,
                                   CommitCleanup cleanup,
                                   Executor executor,
                                   Executor barrierExecutor,
                                   SessionGuard sessionGuard,
                                   DurableChunkJournal durableJournal) {
        this.ledger = ledger;
        this.authorizer = authorizer;
        this.pendingProtection = pendingProtection;
        this.payloadStore = payloadStore;
        this.flushRealtime = flushRealtime;
        this.cleanup = cleanup;
        this.executor = executor;
        this.barrierExecutor = barrierExecutor;
        this.sessionGuard = sessionGuard;
        this.durableJournal = durableJournal;
    }

    public void register(HandlerRegistry registry) {
        registry.on(MessageType.EXIT_BEGIN, this::handleBegin);
        registry.on(MessageType.EXIT_PLAYER_DATA, this::handlePlayer);
        registry.on(MessageType.EXIT_CHUNK_DATA, this::handleChunk);
        registry.on(MessageType.EXIT_CHUNK_BATCH, this::handleChunkBatch);
        registry.on(MessageType.EXIT_COMMIT, this::handleCommit);
        registry.on(MessageType.EXIT_STATUS, this::handleStatus);
    }

    public boolean isProtectedAfterBegins(UUID clientId) {
        awaitPendingBegins(clientId);
        return isProtectedNow(clientId);
    }

    /**
     * 已发布但尚未完成的 BEGIN 屏障数（诊断与回归测试用）。
     * <p>
     * 存在的意义：{@link #handleBegin} 的"发布屏障 + 入队任务必须原子"这条不变量无法从
     * 外部行为观测（任务体不执行就看不到效果），只能靠这个计数在并发时序下断言 —— 见
     * {@code ExitTransactionHandlersTest} 的原子性用例。
     */
    int pendingBeginBarrierCount() {
        return beginBarriers.size();
    }

    /**
     * 等待当前已经发布的 BEGIN 屏障全部结束。调用方不得在 HELLO 会话锁内等待，
     * 因为 BEGIN 任务本身需要进入同一把锁校验连接是否仍为当前会话。
     */
    public void awaitPendingBegins(UUID clientId) {
        if (clientId == null) {
            return;
        }
        while (true) {
            CompletableFuture<Void> barrier = beginBarriers.get(clientId);
            if (barrier == null) {
                return;
            }
            barrier.handle((ignored, failure) -> null).join();
            // BEGIN 任务先完成屏障再从映射摘除；等待方可协助条件删除，随后继续
            // 检查是否有更新的屏障替换进来。
            beginBarriers.remove(clientId, barrier);
        }
    }

    /**
     * 断连回调运行在网络事件循环，不能在那里 join 正等待同一循环接收其他成员应答的
     * BEGIN。已经发布的屏障串行衔接，完成时再看有无更新的屏障，失败也必须继续摘会话。
     * 最终是否仍为当前连接、是否受耐久事务保护，交给回调在 HELLO 锁内重新判断。
     */
    void afterPendingBegins(UUID clientId, Runnable action) {
        CompletableFuture<Void> barrier = beginBarriers.get(clientId);
        if (barrier == null || barrier.isDone()) {
            action.run();
            return;
        }
        barrier.whenComplete((ignored, error) -> {
            try {
                afterPendingBegins(clientId, action);
            } catch (RuntimeException failure) {
                LOGGER.error("客户端 {} 的退出屏障后断连处理失败", clientId, failure);
            }
        });
    }

    /** 只读取当前耐久事务保护状态；不会等待 BEGIN 屏障。 */
    public boolean isProtectedNow(UUID clientId) {
        return ledger.isProtected(clientId);
    }

    /** 当前连接、BEGIN 屏障和 ledger 未保护检查共同包住一次实时权威写。 */
    public boolean writeRealtimeIfAllowed(ControlConnection connection,
                                          BooleanSupplier writer) {
        UUID clientId = connection != null ? connection.peerId() : null;
        if (clientId == null || writer == null) {
            return false;
        }
        CompletableFuture<Void> barrier = beginBarriers.get(clientId);
        if (barrier != null) {
            barrier.handle((ignored, failure) -> null).join();
        }
        return sessionGuard.run(connection, () -> {
            // 生产 SessionGuard 对同一客户端串行 HELLO、BEGIN 与本动作，因此这里
            // 只需在耗时 writer 前读取保护状态，不必占用 ledger 全局锁做磁盘 IO。
            if (ledger.isProtected(clientId)) {
                return false;
            }
            return writer.getAsBoolean();
        });
    }

    /** 服务端启动时先恢复 pending 冻结，再补做 committed 但尚未完成的清理。 */
    public void recoverDurableState() {
        for (ExitManifest manifest : ledger.pendingManifests()) {
            pendingProtection.protect(manifest);
            LOGGER.info("[P2P-DIAG] event=exit_recovered tx={} group={} state=pending chunks={}",
                    manifest.shutdownId(), manifest.groupId(), manifest.chunks().size());
        }
        for (ExitManifest manifest : ledger.committedManifestsNeedingCleanup()) {
            LOGGER.info("[P2P-DIAG] event=exit_recovered tx={} group={} state=committed chunks={}",
                    manifest.shutdownId(), manifest.groupId(), manifest.chunks().size());
            ensureCleanupComplete(manifest);
        }
        for (ExitManifest manifest : ledger.cleanupCompleteManifests()) {
            discardCompletedBestEffort(manifest);
        }
    }

    /** 新进程正常申请角色代表旧退出进程已被强杀：保留最后实时数据并释放旧占用。 */
    public int abandonPendingForRejoin(UUID clientId) {
        awaitPendingBegins(clientId);
        return abandonPendingForRejoinNow(clientId);
    }

    /**
     * 不等待 BEGIN 屏障的重进恢复阶段。调用方必须先在 HELLO 会话锁外调用
     * {@link #awaitPendingBegins(UUID)}，再在当前会话锁内调用本方法。
     */
    public int abandonPendingForRejoinNow(UUID clientId) {
        int abandoned = 0;
        for (ExitManifest manifest : ledger.unfinishedManifestsForClient(clientId)) {
            if (!ledger.isCommitted(clientId, manifest.shutdownId())) {
                flushRealtime.run();
                if (!ledger.abandon(clientId, manifest.shutdownId())) {
                    throw new IllegalStateException("无法终结强杀遗留退出事务");
                }
                LOGGER.warn("[P2P-DIAG] event=exit_abandoned tx={} group={} cause=rejoin 保留最后确认数据",
                        manifest.shutdownId(), manifest.groupId());
                abandoned++;
            }
            ensureCleanupComplete(manifest);
        }
        return abandoned;
    }

    private void handleBegin(ControlConnection connection, ControlMessage message) {
        UUID peerId = connection.peerId();
        CompletableFuture<Void> barrier = new CompletableFuture<>();
        java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>> previousRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        Runnable task = () -> {
            CompletableFuture<Void> previous = previousRef.get();
            if (previous != null) {
                previous.handle((ignored, failure) -> null).join();
            }
            JsonObject out = new JsonObject();
            java.util.concurrent.atomic.AtomicReference<ExitManifest> cleanupAfterReply =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<ExitManifest> handoffBeforeReply =
                    new java.util.concurrent.atomic.AtomicReference<>();
            // 会话校验和交接等待均可能拒绝同一个 BEGIN。统一在回包前取样，只记一次异常。
            Exception[] cause = new Exception[1];
            boolean current = sessionGuard.run(connection, () -> {
                try {
                UUID currentPeer = connection.peerId();
                ExitManifest requested = ExitManifest.fromJson(message.json());
                ExitManifest effective = ledger.manifest(
                        currentPeer, requested.shutdownId());
                boolean newlyAuthorized = effective == null;
                if (effective == null) {
                    effective = authorizer.authorize(currentPeer, requested);
                }
                if (effective == null) {
                    out.addProperty("accepted", false);
                    out.addProperty("committed", false);
                } else {
                    ExitTransactionLedger.BeginResult result;
                    try {
                        result = ledger.begin(currentPeer, effective);
                    } catch (RuntimeException e) {
                        if (newlyAuthorized && !ledger.isProtected(currentPeer)) {
                            pendingProtection.cancelUnpersisted(effective);
                        }
                        throw e;
                    }
                    if (result.accepted() && result.committed()) {
                        if (durableJournal == null) {
                            ensureCleanupComplete(effective);
                        } else {
                            cleanupAfterReply.set(effective);
                        }
                    } else if (result.accepted()) {
                        // ledger pending 已耐久后再把注册表校准并持久化；失败不回 ACK，
                        // 客户端重放 BEGIN 时会重复保护，不能在半保护状态下断开。
                        pendingProtection.protect(effective);
                        handoffBeforeReply.set(effective);
                        if (newlyAuthorized) {
                            LOGGER.info("[P2P-DIAG] event=exit_protected tx={} group={} players={} chunks={}",
                                    effective.shutdownId(), effective.groupId(), effective.playerIds().size(), effective.chunks().size());
                        }
                    } else if (newlyAuthorized && !ledger.isProtected(currentPeer)) {
                        pendingProtection.cancelUnpersisted(effective);
                    }
                    out.addProperty("accepted", result.accepted());
                    out.addProperty("committed", result.committed());
                    if (result.accepted()) {
                        // 已放弃事务也属于终态。重放 BEGIN 的客户端必须能分辨它与
                        // 最终数据已持久化的正常提交，以免提前移除本地退出包。
                        out.addProperty("abandoned", ledger.isAbandoned(currentPeer, effective.shutdownId()));
                        out.add("manifest", effective.toJson());
                    }
                }
                } catch (Exception e) {
                    cause[0] = e;
                    out.addProperty("accepted", false);
                    out.addProperty("committed", false);
                }
                return true;
            });
            if (!current) {
                out.addProperty("accepted", false);
                out.addProperty("committed", false);
            }
            try {
                ExitManifest handoff = handoffBeforeReply.get();
                if (current && handoff != null) {
                    try {
                        // ACK只依赖网络收包，不能在HELLO条带锁内等：其他成员可能恰好
                        // 哈希到同一条带，断连/重连会卡住其Netty事件循环并延迟ACK。
                        pendingProtection.awaitHandoff(handoff);
                    } catch (RuntimeException failure) {
                        cause[0] = failure;
                        out.addProperty("accepted", false);
                        out.addProperty("committed", false);
                    }
                }
                // 旧版客户端仍按 accepted=false 处理；只有无可能恢复的旧清单才给出终态。
                // 暂时性的中心写盘、成员交接及预约冲突仍可使用同一事务重放。
                if (cause[0] instanceof imsng.player_to_player.registry.ChunkRegistry.ExpiredExitRecovery)
                    out.addProperty("code", "exit_recovery_expired");
                if (!JsonUtil.getBoolean(out, "accepted", false)) logRejection(connection, message, cause[0]);
                connection.send(message.reply(MessageType.EXIT_BEGIN, out, null));
                ExitManifest cleanupManifest = cleanupAfterReply.get();
                if (cleanupManifest != null) {
                    scheduleCleanup(cleanupManifest);
                }
            } finally {
                barrier.complete(null);
                if (peerId != null) {
                    beginBarriers.remove(peerId, barrier);
                }
            }
        };
        // 屏障发布（compute）与任务入队（execute）必须是**一个原子步**：
        // 两者分属不同步时，同一 clientId 的两条连接并发到达会让"发布顺序"与"入队顺序"
        // 相反（B1 先发布、T2 先入队）；任务体要 join 前序屏障，于是 T2 等待只能由排在它
        // 后面的 T1 完成的 B1 —— 屏障执行器一旦线程数不足就是永久死锁
        // （多线程池只是掩盖，单线程执行器会立刻暴露；实测复查已定为 blocker）。
        // 临界区只有一次 map 操作与一次非阻塞入队，不会阻塞调用方（Netty 线程）。
        synchronized (beginSubmitLock) {
            if (peerId != null) {
                beginBarriers.compute(peerId, (ignored, previous) -> {
                    previousRef.set(previous);
                    return barrier;
                });
            }
            try {
                barrierExecutor.execute(task);
            } catch (RuntimeException e) {
                barrier.completeExceptionally(e);
                if (peerId != null) {
                    beginBarriers.remove(peerId, barrier);
                }
                throw e;
            }
        }
    }

    private void handlePlayer(ControlConnection connection, ControlMessage message) {
        executor.execute(() -> {
            boolean[] result = new boolean[2];
            Exception[] cause = new Exception[1];
            sessionGuard.run(connection, () -> {
                try {
                UUID peerId = connection.peerId();
                UUID shutdownId = parseUuid(message.json(), "shutdownId");
                UUID playerId = parseUuid(message.json(), "playerUuid");
                ExitManifest manifest = ledger.manifest(peerId, shutdownId);
                if (manifest != null && manifest.playerIds().contains(playerId)) {
                    ExitPayloadAssembler.Result assembled = assemble(
                            new ExitPayloadAssembler.Key(
                                    shutdownId, "player", playerId.toString()),
                            message);
                    result[0] = assembled.accepted();
                    if (assembled.complete()) {
                        byte[] payload = assembled.payload();
                        result[1] = ledger.receivePlayer(
                                peerId, shutdownId, playerId,
                                () -> payloadStore.stagePlayer(
                                        manifest, playerId, payload));
                        result[0] = result[1];
                    }
                }
                } catch (Exception e) {
                    cause[0] = e;
                }
                return true;
            });
            JsonObject out = new JsonObject();
            out.addProperty("accepted", result[0]);
            out.addProperty("written", result[1]);
            if (!result[0] || cause[0] != null) logRejection(connection, message, cause[0]);
            connection.send(message.reply(MessageType.EXIT_PLAYER_DATA, out, null));
        });
    }

    private void handleChunk(ControlConnection connection, ControlMessage message) {
        executor.execute(() -> {
            boolean[] result = new boolean[2];
            Exception[] cause = new Exception[1];
            sessionGuard.run(connection, () -> {
                try {
                UUID peerId = connection.peerId();
                UUID shutdownId = parseUuid(message.json(), "shutdownId");
                ChunkKey key = parseChunk(message.json());
                boolean preserve = JsonUtil.getBoolean(
                        message.json(), "preserveExisting", false);
                ExitManifest manifest = ledger.manifest(peerId, shutdownId);
                if (manifest != null && manifest.chunks().contains(key)) {
                    if (preserve) {
                        result[1] = ledger.receiveChunk(
                                peerId, shutdownId, key,
                                () -> payloadStore.stageChunk(
                                        manifest, key, null, true));
                        result[0] = result[1];
                    } else {
                        ExitPayloadAssembler.Result assembled = assemble(
                                new ExitPayloadAssembler.Key(
                                        shutdownId, "chunk", key.asString()),
                                message);
                        result[0] = assembled.accepted();
                        if (assembled.complete()) {
                            byte[] payload = assembled.payload();
                            result[1] = ledger.receiveChunk(
                                    peerId, shutdownId, key,
                                    () -> payloadStore.stageChunk(
                                            manifest, key, payload, false));
                            result[0] = result[1];
                        }
                    }
                }
                } catch (Exception e) {
                    cause[0] = e;
                }
                return true;
            });
            JsonObject out = new JsonObject();
            out.addProperty("accepted", result[0]);
            out.addProperty("written", result[1]);
            if (!result[0] || cause[0] != null) logRejection(connection, message, cause[0]);
            connection.send(message.reply(MessageType.EXIT_CHUNK_DATA, out, null));
        });
    }

    /**
     * v5 退出尾部批次处理：先完整解码/校验批次，再由 PayloadStore 一次性暂存，
     * 最后原子登记整批区块已收到。重复 batchId 会由存储层幂等接受。
     */
    private void handleChunkBatch(ControlConnection connection, ControlMessage message) {
        executor.execute(() -> {
            boolean accepted = false;
            boolean written = false;
            Exception cause = null;
            try {
                UUID peerId = connection.peerId();
                UUID shutdownId = parseUuid(message.json(), "shutdownId");
                ChunkDeltaBatch batch = ChunkDeltaBatch.decode(message.binary());
                String declaredBatch = JsonUtil.getString(message.json(), "batchId", "");
                int declaredSequence = JsonUtil.getInt(message.json(), "sequence", -1);
                String declaredSha256 = JsonUtil.getString(
                        message.json(), "sha256", "");
                if (!batch.batchId().toString().equals(declaredBatch)
                        || batch.sequence() != declaredSequence
                        || !Sha256.hex(message.binary()).equals(declaredSha256)) {
                    throw new IllegalArgumentException("退出批次身份不一致");
                }
                ExitManifest manifest = ledger.manifest(peerId, shutdownId);
                if (manifest == null || batch.deltas().isEmpty()) {
                    throw new IllegalStateException("退出事务不存在或批次为空");
                }
                Set<ChunkKey> keys = new HashSet<>();
                for (ChunkDelta delta : batch.deltas()) {
                    if (!keys.add(delta.key()) || !manifest.chunks().contains(delta.key())) {
                        throw new IllegalArgumentException("退出批次区块不在 ownership 清单");
                    }
                }
                boolean[] stored = new boolean[1];
                boolean current = sessionGuard.run(connection, () -> {
                    stored[0] = ledger.receiveChunks(peerId, shutdownId, keys,
                            () -> payloadStore.stageChunkBatch(manifest, batch));
                    return true;
                });
                written = current && stored[0];
                accepted = written;
            } catch (Exception e) {
                cause = e;
            }
            JsonObject out = new JsonObject();
            out.addProperty("accepted", accepted);
            out.addProperty("written", written);
            if (!accepted) logRejection(connection, message, cause);
            connection.send(message.reply(MessageType.EXIT_CHUNK_BATCH, out, null));
        });
    }

    private void handleCommit(ControlConnection connection, ControlMessage message) {
        executor.execute(() -> {
            long started = System.nanoTime();
            boolean[] committed = new boolean[1];
            JsonObject out = new JsonObject();
            Exception[] cause = new Exception[1];
            java.util.concurrent.atomic.AtomicReference<ExitManifest> cleanupAfterReply =
                    new java.util.concurrent.atomic.AtomicReference<>();
            sessionGuard.run(connection, () -> {
                try {
                UUID peerId = connection.peerId();
                UUID shutdownId = parseUuid(message.json(), "shutdownId");
                Set<ChunkKey> writtenChunks = parseWrittenChunks(message.json());
                ExitManifest manifest = ledger.manifest(peerId, shutdownId);
                if (manifest != null) {
                    if (durableJournal == null) {
                        if (ledger.commit(peerId, shutdownId, writtenChunks)) {
                            ensureCleanupComplete(manifest);
                            committed[0] = true;
                        }
                    } else {
                        ExitCommitPayload prepared = null;
                        if (!ledger.isCommitted(peerId, shutdownId)) {
                            if (!ledger.isReadyToCommit(
                                    peerId, shutdownId, writtenChunks)) {
                                return true;
                            }
                            prepared = payloadStore.prepareCommit(manifest,
                                    new ExitTransactionLedger.ChunkDisposition(
                                            writtenChunks, true));
                        }
                        ExitCommitPayload finalPrepared = prepared;
                        if (ledger.commitAfterDurable(
                                peerId, shutdownId, writtenChunks, () -> {
                                    if (finalPrepared == null) {
                                        return true;
                                    }
                                    durableJournal.appendExitCommit(finalPrepared);
                                    return true;
                                })) {
                            // force 成功已经证明最终数据与退出意图可恢复；正式文件、MCA、
                            // 注册表 checkpoint 和组表清理全部移到 ACK 后重试。
                            committed[0] = true;
                            cleanupAfterReply.set(manifest);
                        }
                    }
                    if (committed[0]) {
                        out.addProperty("abandoned", ledger.isAbandoned(peerId, shutdownId));
                    }
                }
                } catch (Exception e) {
                    cause[0] = e;
                }
                return true;
            });
            out.addProperty("committed", committed[0]);
            if (committed[0]) {
                LOGGER.info("[P2P-DIAG] event=exit_committed tx={} peer={} exit.commit_ms={} 退出事务耐久提交完成",
                        diagnosticId(message), connection.peerId(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            } else {
                logRejection(connection, message, cause[0]);
            }
            connection.send(message.reply(MessageType.EXIT_COMMIT, out, null));
            ExitManifest cleanupManifest = cleanupAfterReply.get();
            if (cleanupManifest != null) {
                scheduleCleanup(cleanupManifest);
            }
        });
    }

    /** 断线重连的只读状态查询；不会改变 pending/committed 状态。 */
    private void handleStatus(ControlConnection connection, ControlMessage message) {
        executor.execute(() -> {
            JsonObject out = new JsonObject();
            ExitManifest cleanupManifest = null;
            try {
                UUID peerId = connection.peerId();
                UUID shutdownId = parseUuid(message.json(), "shutdownId");
                ExitManifest manifest = ledger.manifest(peerId, shutdownId);
                out.addProperty("accepted", manifest != null);
                out.addProperty("committed",
                        manifest != null && ledger.isCommitted(peerId, shutdownId));
                out.addProperty("cleanupComplete",
                        manifest != null && ledger.isCleanupComplete(peerId, shutdownId));
                if (manifest != null) {
                    // 仅对已由 ledger 按 peerId 核实归属的事务返回明确终态。
                    out.addProperty("abandoned", ledger.isAbandoned(peerId, shutdownId));
                    out.add("manifest", manifest.toJson());
                    if (durableJournal != null
                            && ledger.isCommitted(peerId, shutdownId)
                            && !ledger.isCleanupComplete(peerId, shutdownId)) {
                        cleanupManifest = manifest;
                    }
                }
            } catch (Exception e) {
                logRejection(connection, message, e);
                out.addProperty("accepted", false);
                out.addProperty("committed", false);
                out.addProperty("cleanupComplete", false);
            }
            connection.send(message.reply(MessageType.EXIT_STATUS, out, null));
            if (cleanupManifest != null) {
                scheduleCleanup(cleanupManifest);
            }
        });
    }

    /** 同一 shutdownId 只允许一个后台物化/清理重试链，避免重复 COMMIT 制造并发写。 */
    private void scheduleCleanup(ExitManifest manifest) {
        UUID shutdownId = manifest.shutdownId();
        if (cleanupTasks.putIfAbsent(shutdownId, Boolean.TRUE) != null) {
            return;
        }
        try {
            executor.execute(() -> runCleanupAttempt(manifest));
        } catch (RuntimeException e) {
            cleanupTasks.remove(shutdownId);
            LOGGER.warn("退出后台清理任务提交失败，将由重连/重启恢复: {}",
                    shutdownId, e);
        }
    }

    private void runCleanupAttempt(ExitManifest manifest) {
        UUID shutdownId = manifest.shutdownId();
        try {
            ensureCleanupComplete(manifest);
            cleanupTasks.remove(shutdownId);
        } catch (RuntimeException e) {
            long skipped = cleanupFailures.sample();
            if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=exit_cleanup_retry tx={} retry_s=1 suppressed={}",
                    shutdownId, skipped, e);
            try {
                ThreadPools.scheduler().schedule(() -> {
                    try {
                        executor.execute(() -> runCleanupAttempt(manifest));
                    } catch (RuntimeException submitFailure) {
                        cleanupTasks.remove(shutdownId);
                        LOGGER.warn("退出后台清理重试提交失败，将由重连/重启恢复: {}",
                                shutdownId, submitFailure);
                    }
                }, 1, TimeUnit.SECONDS);
            } catch (RuntimeException scheduleFailure) {
                cleanupTasks.remove(shutdownId);
                LOGGER.warn("退出后台清理重试调度失败，将由重连/重启恢复: {}",
                        shutdownId, scheduleFailure);
            }
        }
    }

    private void ensureCleanupComplete(ExitManifest manifest) {
        UUID shutdownId = manifest.shutdownId();
        while (true) {
            CompletableFuture<Void> existing = cleanupBarriers.get(shutdownId);
            if (existing != null) {
                existing.join();
                return;
            }
            CompletableFuture<Void> owned = new CompletableFuture<>();
            if (cleanupBarriers.putIfAbsent(shutdownId, owned) != null) {
                continue;
            }
            try {
                ensureCleanupCompleteOnce(manifest);
                owned.complete(null);
                return;
            } catch (RuntimeException | Error failure) {
                owned.completeExceptionally(failure);
                throw failure;
            } finally {
                cleanupBarriers.remove(shutdownId, owned);
            }
        }
    }

    /** 调用方已经取得 shutdownId 专属屏障。 */
    private void ensureCleanupCompleteOnce(ExitManifest manifest) {
        if (ledger.isCleanupComplete(manifest.clientId(), manifest.shutdownId())) {
            cleanup.completed(manifest);
            discardCompletedBestEffort(manifest);
            return;
        }
        long started = System.nanoTime();
        if (ledger.isAbandoned(manifest.clientId(), manifest.shutdownId())) {
            payloadStore.discard(manifest);
        } else if (!ledger.isDataApplied(
                manifest.clientId(), manifest.shutdownId())) {
            ExitTransactionLedger.ChunkDisposition disposition =
                    ledger.chunkDisposition(
                            manifest.clientId(), manifest.shutdownId());
            if (disposition == null) {
                throw new IllegalStateException("退出事务缺少 committed 区块处置计划");
            }
            payloadStore.apply(manifest, disposition);
            if (!ledger.markDataApplied(
                    manifest.clientId(), manifest.shutdownId())) {
                throw new IllegalStateException("退出正式数据应用状态落盘失败");
            }
        }
        cleanup.cleanup(manifest);
        if (!ledger.markCleanupComplete(
                manifest.clientId(), manifest.shutdownId())) {
            throw new IllegalStateException("退出事务清理状态落盘失败");
        }
        cleanup.completed(manifest);
        discardCompletedBestEffort(manifest);
        // COMMIT 可先于文件落盘、释放占用和接管指派返回；完成标记持久化后单独记录收尾。
        LOGGER.info("[P2P-DIAG] event=exit_cleaned tx={} group={} cleanup_ms={}",
                manifest.shutdownId(), manifest.groupId(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    private void discardCompletedBestEffort(ExitManifest manifest) {
        try {
            payloadStore.discard(manifest);
        } catch (RuntimeException e) {
            LOGGER.warn("退出事务已完成，但暂存目录清理失败: {}",
                    manifest.shutdownId(), e);
        }
    }

    private ExitPayloadAssembler.Result assemble(ExitPayloadAssembler.Key key,
                                                  ControlMessage message) {
        JsonObject json = message.json();
        byte[] binary = message.binary();
        int index = JsonUtil.getInt(json, "fragmentIndex", 0);
        int count = JsonUtil.getInt(json, "fragmentCount", 1);
        int total = JsonUtil.getInt(json, "totalBytes", binary.length);
        String sha256 = JsonUtil.getString(
                json, "sha256", Sha256.hex(binary));
        return payloadAssembler.offer(
                key, index, count, total, sha256, binary);
    }

    /** 这些消息用布尔 ACK 回报拒绝，不进入通用 ERROR 日志。只取解析过的 UUID，畸形输入不能打断应答。 */
    private void logRejection(ControlConnection connection, ControlMessage message, Exception cause) {
        long skipped = rejected.computeIfAbsent(message.type(), ignored -> new DiagnosticThrottle(30)).sample();
        if (skipped >= 0) {
            LOGGER.warn("[P2P-DIAG] event=exit_rejected tx={} peer={} type={} suppressed={}",
                    diagnosticId(message), connection.peerId(), message.type(), skipped, cause);
        }
    }

    private static UUID diagnosticId(ControlMessage message) {
        try {
            return parseUuid(message.json(), "shutdownId");
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static UUID parseUuid(JsonObject json, String name) {
        return UUID.fromString(JsonUtil.getString(json, name, ""));
    }

    private static ChunkKey parseChunk(JsonObject json) {
        String dimension = JsonUtil.getString(json, "dimension", "");
        if (dimension.isBlank() || !json.has("x") || !json.has("z")) {
            throw new IllegalArgumentException("退出区块坐标缺失");
        }
        return new ChunkKey(dimension, json.get("x").getAsInt(),
                json.get("z").getAsInt());
    }

    private static Set<ChunkKey> parseWrittenChunks(JsonObject json) {
        JsonElement element = json.get("writtenChunks");
        if (element == null || !element.isJsonArray()) {
            throw new IllegalArgumentException("EXIT_COMMIT 缺少 writtenChunks 数组");
        }
        Set<ChunkKey> writtenChunks = new HashSet<>();
        for (JsonElement value : element.getAsJsonArray()) {
            ChunkKey key = ChunkKey.parse(value.getAsString());
            if (!writtenChunks.add(key)) {
                throw new IllegalArgumentException(
                        "EXIT_COMMIT writtenChunks 含重复区块: " + key.asString());
            }
        }
        return Set.copyOf(writtenChunks);
    }

    /** 仅供纯状态机单测使用；生产环境必须注入 {@link ExitPayloadStore}。 */
    private static final class VolatilePayloadStore implements PayloadStore {
        private record ChunkPayload(byte[] data, boolean preserve) {
        }

        private final PlayerSink players;
        private final ChunkSink chunks;
        private final Map<UUID, Map<UUID, byte[]>> stagedPlayers = new HashMap<>();
        private final Map<UUID, Map<ChunkKey, ChunkPayload>> stagedChunks = new HashMap<>();

        private VolatilePayloadStore(PlayerSink players, ChunkSink chunks) {
            this.players = players;
            this.chunks = chunks;
        }

        @Override
        public synchronized boolean stagePlayer(ExitManifest manifest, UUID playerId,
                                                byte[] gzipNbt) {
            stagedPlayers.computeIfAbsent(manifest.shutdownId(), ignored -> new HashMap<>())
                    .put(playerId, gzipNbt.clone());
            return true;
        }

        @Override
        public synchronized boolean stageChunk(ExitManifest manifest, ChunkKey key,
                                               byte[] gzipNbt,
                                               boolean preserveExisting) {
            if (preserveExisting) {
                return false;
            }
            if (!chunks.validate(manifest.groupId(), key, gzipNbt,
                    preserveExisting)) {
                return false;
            }
            stagedChunks.computeIfAbsent(manifest.shutdownId(), ignored -> new HashMap<>())
                    .put(key, new ChunkPayload(
                            gzipNbt != null ? gzipNbt.clone() : null,
                            preserveExisting));
            return true;
        }

        @Override
        public synchronized boolean stageChunkBatch(ExitManifest manifest,
                                                     ChunkDeltaBatch batch) {
            for (ChunkDelta delta : batch.deltas()) {
                if (!stageChunk(manifest, delta.key(), delta.payload(), false)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public synchronized void apply(
                ExitManifest manifest,
                ExitTransactionLedger.ChunkDisposition disposition) {
            Map<UUID, byte[]> playerData = stagedPlayers.getOrDefault(
                    manifest.shutdownId(), Map.of());
            for (UUID playerId : manifest.playerIds()) {
                byte[] data = playerData.get(playerId);
                if (data == null || !players.write(playerId, data)) {
                    throw new IllegalStateException("测试暂存玩家数据缺失或写入失败");
                }
            }
            Map<ChunkKey, ChunkPayload> chunkData = stagedChunks.getOrDefault(
                    manifest.shutdownId(), Map.of());
            Set<ChunkKey> requiredChunks = disposition.explicit()
                    ? disposition.writtenChunks() : manifest.chunks();
            for (ChunkKey key : requiredChunks) {
                ChunkPayload payload = chunkData.get(key);
                if (payload == null || !chunks.write(
                        manifest.groupId(), key, payload.data(), payload.preserve())) {
                    throw new IllegalStateException("测试暂存区块数据缺失或写入失败");
                }
            }
            chunks.flush();
        }

        @Override
        public synchronized void discard(ExitManifest manifest) {
            stagedPlayers.remove(manifest.shutdownId());
            stagedChunks.remove(manifest.shutdownId());
        }
    }
}
