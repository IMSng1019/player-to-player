package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.util.DiagnosticThrottle;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 区块申请客户端（主客户端侧，Phase 2；规范"特殊的区块加载"）。
 * <p>
 * 集成服务端每次要加载/生成一个区块，必须先向物理服务端申请占用
 * （CHUNK_CLAIM_REQUEST，服务端原子校验目标 + 四邻缓冲层）：
 * <ul>
 *   <li><b>授予 + 有服务端数据</b> → {@link #fetchChunkData} 拉取区块 NBT
 *       （规范"若该区块在服务端有数据……则由服务端发送给主客户端加载"）；</li>
 *   <li><b>授予 + 无数据</b> → 本地按种子生成（规范"若无数据，则由主客户端
 *       根据地图种子进行计算"）；</li>
 *   <li><b>被拒</b>（被其他组占用）→ 该区块保持未加载，按配置间隔自动重试
 *       （Phase 3 在此拒绝信号上接预连接/合并流程）。</li>
 * </ul>
 * 去重：同一区块的并发申请共享一个 future（ChunkMap 对每个区块只会发起一次
 * 加载，但防御重复无害）。重试由 {@link ThreadPools#scheduler()} 驱动，
 * 绝不阻塞集成服务端主线程。
 * <p>
 * {@link #shutdown} 时所有未决 future 以异常完成 —— 挂在上面的区块加载链
 * 随集成服务端一起停摆，不会泄漏。
 */
public final class ChunkClaimClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/chunk-claim");

    /** 区块数据拉取失败的重试上限（超过后继续按申请重试间隔慢速重试）。 */
    private static final int FETCH_FAST_RETRIES = 3;

    /** 区块 NBT 解压上限（与服务端侧一致；防解压炸弹）。 */
    private static final long MAX_CHUNK_NBT_BYTES = 64L * 1024 * 1024;

    /** 申请结果：hasServerData 决定"拉取数据"还是"种子生成"。 */
    public record ClaimOutcome(boolean hasServerData) {
    }

    /**
     * 最近一次被拒的只读诊断（登录看门狗/回归验收用；不参与 claim 状态机）。
     *
     * @param blockingGroup      拒绝方组 ID（服务端下发；空串表示字段缺失/非法）
     * @param blockingChunk      拒绝方占用的区块（服务端下发）
     * @param attempts           该 key 连续被拒次数（授予后清零）
     * @param firstDeniedAtMillis 本轮首次被拒的墙钟时间
     * @param lastDeniedAtMillis  最近一次被拒的墙钟时间
     */
    public record ClaimDiagnostics(String blockingGroup, String blockingChunk,
                                   int attempts, long firstDeniedAtMillis,
                                   long lastDeniedAtMillis) {
    }

    private final ControlConnection conn;
    private final UUID groupId;
    private final int retrySeconds;
    /** 申请/释放失败后的异步重试入口；测试通过包可见构造器注入手动调度器。 */
    private final Consumer<Runnable> retryScheduler;

    /** 仅服务器线程采样。本组实例被替换时，下一组从空轨迹开始。 */
    final MovementForecast movement = new MovementForecast();
    /** 与本次认领会话同寿命，按坐标卸载和整组退休时一起撤销。 */
    final MachineLinks machines;

    /** 只读诊断，并用于批量唤醒时挑出首个可优先发送的真实请求。 */
    public boolean isApproaching(ChunkKey key) {
        return Boolean.TRUE.equals(movement.priority(key));
    }

    /** 线性化退出阶段与 release 注册，避免 freeze 和新释放请求之间出现竞态。 */
    private final Object lifecycleLock = new Object();

    /** 未决申请：每个 key 只有一个操作对象；它同时约束共享 future、在途请求和重试代次。 */
    private final Map<ChunkKey, ClaimOperation> pending = new ConcurrentHashMap<>();

    /** 已授权但仍在拉取 NBT 的加载也属于本代运行时，迁移时必须一起终结。 */
    private final Map<CompletableFuture<Optional<CompoundTag>>, ChunkKey> pendingFetches =
            new ConcurrentHashMap<>();

    /** 分离准备的旧玩家区域：仅阻止新增加载，已有区块仍保有写权直到正常卸载 ACK。 */
    private Predicate<ChunkKey> splitDrainRegion;

    /** 撤销后仍在确认未知授权/释放的 key，ACK 前不能让新 holder 复用同一份占用。 */
    private final Set<ChunkKey> retiringLoads = new java.util.HashSet<>();

    /**
     * 一个坐标最多有一个尚未交付原版的加载。以 result 对象作代次，不用区块坐标或时间戳
     * 推断“这次超时针对哪一代”。读盘完成后仍保留记录，直到数据升级和主线程安装前的交接点。
     * 以下字段都由 lifecycleLock 保护。
     */
    private static final class HolderLoad {
        private final CompletableFuture<Optional<CompoundTag>> result = new CompletableFuture<>();
        private CompletableFuture<Optional<CompoundTag>> fetch;
        private boolean ready;
        private boolean started;
    }

    private final Map<ChunkKey, HolderLoad> holderLoads = new HashMap<>();

    /** 统计值按当前组运行实例累计。已撤销、晚到授权和网络尝试是不同事件，不可相加估算区块数。 */
    public record LoadStatistics(long requests, long conflicts, long retryOnly, long cancelled,
                                 long lateGrants, long delivered) { }

    private long requests, conflicts, retryOnly, cancelledLoads, lateGrants, delivered;
    // 正常边界接触不能盖住通信异常；各类问题按组取样，不为每个区块创建限频器。
    private final DiagnosticThrottle conflictLog = new DiagnosticThrottle(30);
    private final DiagnosticThrottle retryLog = new DiagnosticThrottle(30);
    private final DiagnosticThrottle claimFailureLog = new DiagnosticThrottle(15);
    private final DiagnosticThrottle fetchFailureLog = new DiagnosticThrottle(15);

    /** 从原有计数器读取累计值和当前积压，不遍历占用表、复制 NBT 或为统计另起线程。 */
    void logSummary(String phase, int unacknowledged) {
        LoadStatistics stats = loadStatistics();
        LOGGER.info("[P2P-DIAG] event=chunk_summary group={} phase={} claimed={} pending={} fetching={} releasing={} unacked={} "
                        + "requests={} delivered={} conflicts={} retry_only={} cancelled={} late_grants={}",
                groupId, phase, claimed.size(), pending.size(), pendingFetches.size(), releases.size(), unacknowledged,
                stats.requests(), stats.delivered(), stats.conflicts(), stats.retryOnly(), stats.cancelled(), stats.lateGrants());
    }

    public LoadStatistics loadStatistics() {
        synchronized (lifecycleLock) {
            return new LoadStatistics(requests, conflicts, retryOnly, cancelledLoads, lateGrants, delivered);
        }
    }

    /** 比一轮计算服迁移安全报告稍长。仅真实续期中的登录和传送落点使用。 */
    private static final long LANDING_CONTACT_INTERVAL = TimeUnit.MILLISECONDS.toNanos(1250);

    /** 字段全部由 lifecycleLock 保护，不能用 future 是否完成代替网络在途状态。 */
    private static final class ClaimOperation {
        private final CompletableFuture<ClaimOutcome> future = new CompletableFuture<>();
        private long generation;
        private boolean inFlight;
        private boolean retryWaiting;
        private boolean wakeRequested;
        private UUID blockingGroup;
        /** 只有服务端确认可合并且坐标合法的拒绝才有此字段，定向唤醒不依赖它。 */
        private ChunkKey mergeBlocker;
        private long nextLandingContact;
        /** future 已对 ChunkMap 取消，但网络结果未明；必须追到明确拒绝或授予后可靠释放。 */
        private boolean draining;
        /** 请求发出但尚未得到明确拒绝；包括网络超时后的重试等待，不能遗忘服务端可能的授予。 */
        private boolean allocationUncertain;
    }

    /** 已在锁内保留的一次唤醒；锁外发请求，generation 使重复事件与旧定时器无效。 */
    private record ClaimAttempt(ChunkKey key, ClaimOperation operation, long generation) {
    }

    /** 已授予且尚未释放的区块（上行服务据此过滤"释放后仍触发的存盘上行"）。 */
    private final Set<ChunkKey> claimed = ConcurrentHashMap.newKeySet();
    /** 中心已移交、当前进程尚未申请读取的占用。只参与释放与退出清单，不授予本地写权限。 */
    private final Set<ChunkKey> inherited = new LinkedHashSet<>();
    /** 成员重连和票据恢复留出 200 个正常运行的 tick，再低速扫描未读检查点。 */
    private static final int INHERITED_GRACE_TICKS = 200;
    private static final int INHERITED_SCAN_LIMIT = 32;
    private static final int INHERITED_RELEASE_LIMIT = 4;
    private static final int RELEASE_BACKLOG_LIMIT = 16;
    private int inheritedGrace;
    /** 无本轮快照的继承占用只检查一次。回复限本批与本代生效，持有期内一经读取即清除。 */
    private final Set<ChunkKey> uncheckedInherited = new LinkedHashSet<>();
    private final Set<ChunkKey> idleInherited = new java.util.HashSet<>();
    private long inheritedGeneration;
    record InheritedReview(long generation, Set<ChunkKey> keys) { }

    /**
     * 最近一次被拒的诊断（只读，不改变状态机）。授予/摘除/关停时清除，
     * 防止过期阻塞组被登录看门狗误报。
     */
    private final ConcurrentHashMap<ChunkKey, ClaimDiagnostics> denials =
            new ConcurrentHashMap<>();

    /**
     * 当前 claim 对应的服务端数据基线：true 表示物理服已经有可保留的权威区块数据，
     * false 表示本次从种子生成且尚未得到任何一次耐久写入确认。记录只与仍在本地持有的
     * claim 同寿命；释放或迁移后立即删除，迟到的实时上传 ACK 只能 replace，不能复活状态。
     */
    private final ConcurrentHashMap<ChunkKey, Boolean> serverDataKnown = new ConcurrentHashMap<>();

    /** 已登记但尚未得到正 CHUNK_RELEASE_ACK 的释放操作。 */
    private final Map<ChunkKey, ReleaseOperation> releases = new ConcurrentHashMap<>();

    // 整岛分离可能同时释放上千个区块。先登记全部释放屏障，只在控制通道上保留有限在途请求。
    // 回执回收另用小窗口，防止慢确认占满释放窗口，拖住旧 holder 卸载及退出。
    private final ReleaseWindow releaseWindow = new ReleaseWindow(64);
    private final ReleaseWindow receiptWindow = new ReleaseWindow(16);

    private final class ReleaseWindow {
        private final int limit;
        private final java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>();
        private int active;
        private boolean draining;

        ReleaseWindow(int limit) {
            this.limit = limit;
        }

        /** 排队阶段不启动 RPC 超时。完成、拒绝、同步抛错均归还同一个名额。 */
        CompletableFuture<ControlMessage> submit(java.util.function.Supplier<CompletableFuture<ControlMessage>> send) {
            var reply = new CompletableFuture<ControlMessage>();
            synchronized (lifecycleLock) {
                if (shutdown) return CompletableFuture.failedFuture(new IllegalStateException("组运行时已关停"));
                queue.addLast(() -> {
                    try {
                        send.get().whenComplete((message, error) -> {
                            if (error == null) reply.complete(message);
                            else reply.completeExceptionally(error);
                        });
                    } catch (Throwable failure) {
                        reply.completeExceptionally(failure);
                    }
                });
            }
            reply.whenComplete((message, error) -> {
                synchronized (lifecycleLock) {
                    active--;
                }
                drain();
            });
            drain();
            return reply;
        }

        /** 同步完成的 future 会重入此方法。单个发送者迭代取队首，避免逐层递归消耗线程栈。 */
        private void drain() {
            synchronized (lifecycleLock) {
                if (draining || shutdown) return;
                draining = true;
            }
            while (true) {
                Runnable next;
                synchronized (lifecycleLock) {
                    if (shutdown || active >= limit || (next = queue.pollFirst()) == null) {
                        draining = false;
                        return;
                    }
                    active++;
                }
                next.run();
            }
        }
    }

    /** 尚未发出的内部请求无须重放。调用者持有的释放屏障由 releases 快照统一异常结束。 */
    private void clearReleaseQueues() {
        releaseWindow.queue.clear();
        receiptWindow.queue.clear();
    }

    private static final class ReleaseOperation {
        /**
         * 一次逻辑释放的稳定身份。网络超时只会重放该身份，服务端据此返回第一次
         * 已耐久完成的结果，不能把一次重试误判成“owner 已不存在”的新释放。
         */
        private final UUID releaseId;
        private final byte[] gzipNbt;
        private final CompletableFuture<Void> future;
        private final java.util.concurrent.atomic.AtomicInteger attempts =
                new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger confirmationAttempts =
                new java.util.concurrent.atomic.AtomicInteger();

        private ReleaseOperation(UUID releaseId, byte[] gzipNbt,
                                 CompletableFuture<Void> future) {
            this.releaseId = releaseId;
            this.gzipNbt = gzipNbt;
            this.future = future;
        }

        private UUID releaseId() {
            return releaseId;
        }

        private byte[] gzipNbt() {
            return gzipNbt;
        }

        private CompletableFuture<Void> future() {
            return future;
        }

        private int beginAttempt() {
            return attempts.incrementAndGet();
        }

        private int attemptCount() {
            return attempts.get();
        }

        private int beginConfirmationAttempt() {
            return confirmationAttempts.incrementAndGet();
        }
    }

    private volatile boolean shutdown;

    /** 整组所有权已经由物理服提交转交；本实例永久失去写权限，不能再次启用。 */
    private volatile boolean transferred;

    /**
     * 表示旧加载因票据失效、已提交合并或分离准备而取消，不能使用 IOException 或空 NBT
     * 表示：原版会把它们解释为可生成区块。ChunkMapMixin 将此信号转为 UNLOADED_CHUNK。
     */
    public static final class ChunkLoadRetiredException extends IllegalStateException {
        private ChunkLoadRetiredException() {
            super("组区块所有权已提交转交，旧运行时停止加载");
        }

        public ChunkLoadRetiredException(String reason) {
            super(reason);
        }
    }

    /** 仅展开 future 的包装异常，真实磁盘错误仍保留原版处理。 */
    public static boolean isTransferredFailure(Throwable error) {
        while ((error instanceof java.util.concurrent.CompletionException
                || error instanceof java.util.concurrent.ExecutionException)
                && error.getCause() != null && error.getCause() != error) {
            error = error.getCause();
        }
        return error instanceof ChunkLoadRetiredException;
    }

    /** EXIT_BEGIN 前准备：拒绝新 claim，但允许已经登记的普通 release 继续完成。 */
    private volatile boolean exitPreparing;
    private boolean stoppingLoads;

    /** EXIT_BEGIN 后最终冻结：不再新增 claim 或启动普通 release。 */
    private volatile boolean exitFrozen;

    public ChunkClaimClient(ControlConnection conn, UUID groupId, int retrySeconds) {
        this(conn, groupId, retrySeconds,
                task -> ThreadPools.scheduler().schedule(
                        task, Math.max(1, retrySeconds), TimeUnit.SECONDS));
    }

    /**
     * 包可见测试构造器。生产路径仍统一使用 {@link ThreadPools#scheduler()}；注入点只替换
     * “何时再次尝试”这一层，不改变请求线程和状态机语义。
     */
    ChunkClaimClient(ControlConnection conn, UUID groupId, int retrySeconds,
                     Consumer<Runnable> retryScheduler) {
        this.conn = conn;
        this.groupId = groupId;
        this.machines = new MachineLinks(groupId, this::isClaimed, conn::request, MergeTriggers::trigger);
        this.retrySeconds = Math.max(1, retrySeconds);
        this.retryScheduler = Objects.requireNonNull(retryScheduler, "retryScheduler");
    }

    // ------------------------------------------------------------ 区块申请

    /**
     * 从原版真正调度 EMPTY 读取时登记，早于等待同坐标上一代的预卸载。玩家可能先远离再折返，
     * 新一代不能借用仍在等待 ACK 的旧占用，也不能因为等待 ACK 就直接交付 UNLOADED。
     */
    public CompletableFuture<Optional<CompoundTag>> loadForHolder(
            ChunkKey key, CompletableFuture<Void> ready) {
        HolderLoad load = new HolderLoad();
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing || exitFrozen || inSplitDrain(key)) {
                return CompletableFuture.failedFuture(new ChunkLoadRetiredException("当前区域已停止接收加载"));
            }
            HolderLoad existing = holderLoads.putIfAbsent(key, load);
            if (existing != null) return existing.result;
        }
        ready.whenComplete((ignored, error) -> {
            synchronized (lifecycleLock) {
                if (holderLoads.get(key) != load) return;
                if (error != null) {
                    holderLoads.remove(key);
                    load.result.completeExceptionally(error);
                    return;
                }
                load.ready = true;
                startReadyLoad(key);
            }
        });
        return load.result;
    }

    /** 调用方持有 lifecycleLock。旧释放完成和预卸载完成无先后要求，两个条件都满足才发出一次申请。 */
    private void startReadyLoad(ChunkKey key) {
        HolderLoad load = holderLoads.get(key);
        if (load == null || !load.ready || load.started || retiringLoads.contains(key)) return;
        if (shutdown || exitPreparing || exitFrozen || inSplitDrain(key)
                || claimed.contains(key) || pending.containsKey(key)) {
            // 不接管其他调用方的申请或已交付的写权。正常卸载路径已等到上一代释放 ACK。
            holderLoads.remove(key);
            load.result.completeExceptionally(new ChunkLoadRetiredException("区块申请代次不再有效"));
            return;
        }
        load.started = true;
        claimWithRetry(key).thenCompose(outcome -> PresyncStore.awaitPublication(key)
                .thenCompose(ignored -> readForHolder(key, load, outcome)))
                .whenComplete((result, error) -> {
                    if (error == null) load.result.complete(result);
                    else load.result.completeExceptionally(error);
                });
    }

    /** 预同步发布可能晚于玩家折返。必须在消费暂存库或发出读取前重新核对加载身份。 */
    private CompletableFuture<Optional<CompoundTag>> readForHolder(
            ChunkKey key, HolderLoad load, ClaimOutcome outcome) {
        synchronized (lifecycleLock) {
            if (holderLoads.get(key) != load || !claimed.contains(key)) {
                return CompletableFuture.failedFuture(new ChunkLoadRetiredException("该次读取已失效"));
            }
            load.fetch = outcome.hasServerData() ? fetchChunkData(key)
                    : CompletableFuture.completedFuture(Optional.ofNullable(PresyncStore.take(key)));
            return load.fetch;
        }
    }

    /** 主线程安装附属状态前验证令牌，仍保留反序列化失败时撤销这次读取的能力。 */
    public boolean isCurrentHolderLoad(ChunkKey key, CompletableFuture<Optional<CompoundTag>> expected) {
        synchronized (lifecycleLock) {
            HolderLoad load = holderLoads.get(key);
            return load != null && load.result == expected && expected.isDone()
                    && !expected.isCompletedExceptionally() && claimed.contains(key)
                    && !retiringLoads.contains(key) && !transferred && !shutdown && !stoppingLoads;
        }
    }

    /**
     * MC 主线程反序列化成功后交接。只有这里消费了同一代令牌后，区块才可能被修改。
     * 此后卸载只能走正常最终写回，晚到的超时和旧卸载回调都无权发空数据释放。
     */
    public boolean deliverToHolder(ChunkKey key, CompletableFuture<Optional<CompoundTag>> expected) {
        synchronized (lifecycleLock) {
            if (!isCurrentHolderLoad(key, expected)) return false;
            holderLoads.remove(key);
            delivered++;
            return true;
        }
    }

    /** 仅供主线程对已转入 pendingUnloads 且不再有加载票据的当前 holder 调用。 */
    public void retirePendingLoad(ChunkKey key) {
        retirePendingLoad(key, null);
    }

    /**
     * 在授予、拉取和交接之间撤销某一代尚未交给 MC 的需求。
     * 未发出请求时只取消等待。拒绝明确时摘掉定时器，授权不明时保留原申请追到明确结果。
     * 已拿到授权则先关掉读取，再等待可能在途的 COMMIT 发布，最后沿用有回执的释放链。
     */
    public void retirePendingLoad(ChunkKey key, CompletableFuture<Optional<CompoundTag>> expected) {
        ClaimOperation cancelled = null;
        HolderLoad load;
        boolean release = false;
        synchronized (lifecycleLock) {
            load = holderLoads.get(key);
            if (load == null || (expected != null && load.result != expected)) return;
            holderLoads.remove(key);
            cancelledLoads++;
            if (load.started && !shutdown && !exitPreparing && !retiringLoads.contains(key)) {
                cancelled = pending.get(key);
                if (cancelled != null) {
                    drainClaim(key, cancelled);
                } else if (claimed.contains(key)) {
                    if (load.fetch != null) pendingFetches.remove(load.fetch);
                    retiringLoads.add(key);
                    release = true;
                }
            }
        }
        ChunkLoadRetiredException error = new ChunkLoadRetiredException("本次区块需求已撤销");
        load.result.completeExceptionally(error);
        if (cancelled != null) cancelled.future.completeExceptionally(error);
        if (load.fetch != null) load.fetch.completeExceptionally(error);
        if (release) releaseUnread(key);
    }

    /** 与分离排空公用，调用方持有 lifecycleLock。超时只表示未收到答复，不能证明中心没有登记。 */
    private void drainClaim(ChunkKey key, ClaimOperation operation) {
        operation.draining = true;
        denials.remove(key);
        if (!operation.inFlight && !operation.allocationUncertain) {
            pending.remove(key, operation);
        } else {
            retiringLoads.add(key);
        }
    }

    /** 未交给原版时只释放占用，屏障和回执与正常卸载共用。 */
    private void releaseUnread(ChunkKey key) {
        synchronized (lifecycleLock) {
            if (retiringLoads.contains(key) && !shutdown && !exitFrozen) {
                releaseWhenConfirmed(key, null);
            }
        }
    }

    /**
     * 调用方持有 lifecycleLock，组退出或迁移时不再允许折返重试。先清索引再通知，
     * 避免异常传播到读盘链的 whenComplete 时误发释放。所有权由退出或接管事务处理。
     */
    private void closeHolderLoads() {
        var closing = List.copyOf(holderLoads.values());
        holderLoads.clear();
        for (HolderLoad load : closing) {
            load.result.completeExceptionally(new ChunkLoadRetiredException("组已停止接收区块加载"));
        }
    }

    /**
     * 申请区块占用；被拒时自动按间隔重试，future 直到授予（或 shutdown）才完成。
     * 任意线程可调（非阻塞）；future 的完成线程是 Netty 事件循环或 scheduler，
     * 消费方不得在回调里做重活/阻塞。
     */
    public CompletableFuture<ClaimOutcome> claimWithRetry(ChunkKey key) {
        ClaimOperation operation;
        boolean start = false;
        synchronized (lifecycleLock) {
            if (transferred) {
                return CompletableFuture.failedFuture(new ChunkLoadRetiredException());
            }
            if (shutdown || exitPreparing || exitFrozen) {
                return CompletableFuture.failedFuture(
                        new ChunkLoadRetiredException("主客户端正在准备或提交退出事务"));
            }
            if (inSplitDrain(key) || retiringLoads.contains(key)) {
                return CompletableFuture.failedFuture(splitLoadCancelled());
            }
            operation = pending.get(key);
            if (operation == null) {
                operation = new ClaimOperation();
                pending.put(key, operation);
                start = true;
            }
        }
        if (start) {
            attemptClaim(key, operation, 0);
        }
        return operation.future;
    }

    /**
     * 权威服务端通知归属变化后提前重试被指定组阻塞的申请；null 用于合并提交等已确认的
     * 全局变化，唤醒本客户端全部未决申请。通知绝不授予占用，仍须重新经过服务端 claim。
     * <p>
     * 等待中的旧 timer 用代次失效；同 key 已在途时只记一个后续唤醒位，不能并发发出
     * 第二次 claim。若在途应答已授予，后续唤醒自动丢弃，避免已完成的申请被旧事件复活。
     */
    public void wakeBlockedClaims(UUID blockingGroup) {
        List<ClaimAttempt> ready = new ArrayList<>();
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing || exitFrozen) {
                return;
            }
            pending.forEach((key, operation) -> {
                if (operation.future.isDone() || (blockingGroup != null
                        && !blockingGroup.equals(operation.blockingGroup))) {
                    return;
                }
                if (operation.inFlight) {
                    operation.wakeRequested = true;
                } else if (operation.retryWaiting) {
                    operation.retryWaiting = false;
                    ready.add(new ClaimAttempt(key, operation, ++operation.generation));
                }
            });
        }
        // 无须等待凑批。只在确有一批已唤醒的申请时把第一项前向需求提前，避免整批排序
        // 挡住普通申请。实际发送仍会核对代次，且按发送时的方向重新判断。
        if (ready.size() > 1 && movement.active() && !LoginLoadGuard.isLoginPhase()) {
            for (int i = 0; i < ready.size(); i++) {
                if (isApproaching(ready.get(i).key())) {
                    if (i > 0) ready.add(0, ready.remove(i));
                    break;
                }
            }
        }
        for (ClaimAttempt attempt : ready) {
            attemptClaim(attempt.key(), attempt.operation(), attempt.generation());
        }
    }

    /** 是否持有该区块的占用。 */
    public boolean isClaimed(ChunkKey key) {
        return claimed.contains(key);
    }

    /**
     * 最近一次被拒的只读诊断；null = 该 key 尚未被拒（或已授予/已摘除）。
     * 任意线程可调，返回不可变快照。
     */
    public ClaimDiagnostics diagnostics(ChunkKey key) {
        return denials.get(key);
    }

    /**
     * 合并预同步前按当前需求复核。只返回最近一个明确拒绝且仍在等重试的操作。
     * 已在途的重试可能已被授予，不能根据上一代的诊断信息继续合并。
     */
    public Map<ChunkKey, ChunkKey> blockedBy(UUID blockingGroup, int limit) {
        if (blockingGroup == null || limit <= 0) return Map.of();
        Map<ChunkKey, ChunkKey> active = new HashMap<>();
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing || exitFrozen) return Map.of();
            for (var entry : pending.entrySet()) {
                ClaimOperation op = entry.getValue();
                if (blockingGroup.equals(op.blockingGroup) && waitingForMerge(entry.getKey(), op)) {
                    active.put(entry.getKey(), op.mergeBlocker);
                    if (active.size() == limit) break;
                }
            }
        }
        return Map.copyOf(active);
    }

    /** 优先复核原版真实等待的加载；剩余名额才用于和该组之间仍有活动的计算依赖。 */
    public JsonArray mergeContacts(UUID target) {
        return mergeContacts(target, null);
    }

    public JsonArray mergeContacts(UUID target, MergeContact check) {
        var result = MergeContact.encode(blockedBy(target, MergeContact.MAX_CONTACTS));
        if (shutdown || exitPreparing || exitFrozen) return new JsonArray();
        if (result.size() < MergeContact.MAX_CONTACTS && machines.confirm(check)) result.add(check.toJson());
        for (var contact : machines.contacts(target)) {
            if (result.size() == MergeContact.MAX_CONTACTS) break;
            result.add(contact.toJson());
        }
        return result;
    }

    /** 只在 lifecycleLock 内调用，不能让落点重试与合并前复核采用不同的准入条件。 */
    private boolean waitingForMerge(ChunkKey key, ClaimOperation op) {
        return op != null && op.blockingGroup != null && op.mergeBlocker != null
                && op.retryWaiting && !op.inFlight && !op.draining && !op.future.isDone() && !inSplitDrain(key);
    }

    /**
     * 传送和首次登录会在玩家仍等待时续短期票。遇到新组首轮安全报告尚未抵达，下一次
     * 普通区块重试可能晚于命令期限。只对这一格仍有效的冲突限频提示，中心照常复查。
     * 不重发指令、不新增票据、不修改认领重试周期。玩家取消后没有独立任务继续续期。
     */
    void renewLandingContact(ChunkKey key, long now) {
        UUID group;
        ChunkKey blocker;
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing || exitFrozen) return;
            ClaimOperation op = pending.get(key);
            if (!waitingForMerge(key, op) || now - op.nextLandingContact < 0) return;
            op.nextLandingContact = now + LANDING_CONTACT_INTERVAL;
            group = op.blockingGroup;
            blocker = op.mergeBlocker;
        }
        MergeTriggers.onClaimBlocked(group, key, blocker);
    }

    /** 已授予区块的快照（预同步发送端遍历用；防御性拷贝）。 */
    public Set<ChunkKey> claimedSnapshot() {
        return Set.copyOf(claimed);
    }

    /** 在开放接管缓存之前登记完整归属，包含前一任从未读取、因而没有新快照的区块。 */
    public void adoptInherited(Set<ChunkKey> ownership) {
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing || exitFrozen || splitDrainRegion != null)
                throw new IllegalStateException("当前实例已无法接管区块占用");
            inheritedGrace = INHERITED_GRACE_TICKS;
            inheritedGeneration++;
            for (ChunkKey key : ownership) {
                // 授予响应可能先于 COMMIT 到达；已经正常登记的区块不能再记一次。
                if (!claimed.contains(key)) {
                    inherited.add(key);
                    idleInherited.remove(key);
                    uncheckedInherited.add(key);
                }
            }
        }
    }

    /** 沿用票据清单轮询，按固定预算检查未带 P2P 快照的旧归属。等待发布时不发询问。 */
    InheritedReview reviewInherited() {
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing || splitDrainRegion != null || uncheckedInherited.isEmpty()
                    || PresyncStore.ownershipPublication() != null) return null;
            var keys = new LinkedHashSet<ChunkKey>();
            var it = uncheckedInherited.iterator();
            for (int i = 0; i < IdleTicketClient.REVIEW_LIMIT && it.hasNext(); i++) {
                ChunkKey key = it.next();
                if (PresyncStore.hasPublished(key)) it.remove();
                else keys.add(key);
            }
            return keys.isEmpty() ? null : new InheritedReview(inheritedGeneration, Set.copyOf(keys));
        }
    }

    /** 中心证明的有效期只到第一次真正读入，不能在再次移交或离开该区域后沿用。 */
    void acceptInheritedReview(InheritedReview review, Set<ChunkKey> confirmed) {
        synchronized (lifecycleLock) {
            if (review == null || shutdown || exitPreparing || inheritedGeneration != review.generation()
                    || !review.keys().containsAll(confirmed)) return;
            for (ChunkKey key : review.keys()) {
                if (uncheckedInherited.remove(key) && confirmed.contains(key)
                        && inherited.contains(key) && !claimed.contains(key)) idleInherited.add(key);
            }
        }
    }

    private void forgetInherited(ChunkKey key) {
        inherited.remove(key);
        uncheckedInherited.remove(key);
        idleInherited.remove(key);
    }

    /**
     * 上一任留下的占用若从未被本机读取，原版不会为它发起卸载。仅在主线程确认没有 holder、
     * 没有票据且有耐久地形快照时，才可按“未读”处理。坐标选取与关门同锁，避免刚好开始
     * 读取后被清理。轮转固定数量，不能让大世界的遗留区块每个 tick 都全表扫描。
     */
    void reclaimUnusedInherited(Predicate<ChunkKey> unused) {
        List<ChunkKey> slice;
        synchronized (lifecycleLock) {
            if (inherited.isEmpty() || shutdown || exitPreparing || splitDrainRegion != null) return;
            if (inheritedGrace > 0) {
                inheritedGrace--;
                return;
            }
            if (releases.size() >= RELEASE_BACKLOG_LIMIT) return;
            slice = new ArrayList<>(Math.min(inherited.size(), INHERITED_SCAN_LIMIT));
            for (ChunkKey key : inherited) {
                slice.add(key);
                if (slice.size() == INHERITED_SCAN_LIMIT) break;
            }
            if (inherited.size() > INHERITED_SCAN_LIMIT) {
                for (ChunkKey key : slice) {
                    inherited.remove(key);
                    inherited.add(key);
                }
            }
        }
        // 检查上行与预卸载时不持有申请锁。主线程上的原版 holder/票据不会在方法内自行变化，
        // 网络线程可能改变的归属、申请和交接状态则须在发起释放前再次验证。
        int sent = 0;
        for (ChunkKey key : slice) {
            if (!unused.test(key)) continue;
            synchronized (lifecycleLock) {
                if (shutdown || exitPreparing || splitDrainRegion != null || inheritedGrace > 0
                        || releases.size() >= RELEASE_BACKLOG_LIMIT) break;
                if (!inherited.contains(key) || claimed.contains(key) || pending.containsKey(key)
                        || holderLoads.containsKey(key) || retiringLoads.contains(key) || releases.containsKey(key)
                        || !PresyncStore.canReleaseTerrain(key, idleInherited.contains(key))) continue;
                retiringLoads.add(key);
            }
            releaseUnread(key);
            if (++sent == INHERITED_RELEASE_LIMIT) break;
        }
    }

    /** 分离事务规划需要覆盖正在生成的外圈，不能只枚举已经授予的区块。 */
    public Set<ChunkKey> trackedKeysSnapshot() {
        synchronized (lifecycleLock) {
            Set<ChunkKey> keys = new java.util.HashSet<>(claimed);
            keys.addAll(inherited);
            keys.addAll(holderLoads.keySet());
            keys.addAll(pending.keySet());
            keys.addAll(pendingFetches.values());
            keys.addAll(releases.keySet());
            keys.addAll(retiringLoads);
            return Set.copyOf(keys);
        }
    }

    /**
     * 两阶段分离准备：关闭离组玩家区域的新加载，保留已加载区块的合法写权与正常卸载链。
     * 在途申请不能直接丢弃：服务端可能已授予但 ACK 仍在路上，需保留 draining 操作并在
     * 获得明确结果后释放，避免服务端留下没有本地 holder 的孤儿占用。
     */
    public void beginSplitDrain(Predicate<ChunkKey> region) {
        Objects.requireNonNull(region, "region");
        List<ClaimOperation> cancelled = new ArrayList<>();
        List<ChunkKey> unread = new ArrayList<>();
        Map<CompletableFuture<Optional<CompoundTag>>, ChunkKey> fetches = new java.util.HashMap<>();
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing || exitFrozen) {
                throw new IllegalStateException("组运行时正在退出，不能准备分离");
            }
            if (splitDrainRegion != null) {
                throw new IllegalStateException("已有分离区域正在排空");
            }
            splitDrainRegion = region;
            // 还没申请的预卸载等待、已授予但仍在升级的数据，也必须在本代围栏内结束。
            for (ChunkKey key : List.copyOf(holderLoads.keySet())) {
                if (region.test(key)) retirePendingLoad(key);
            }
            pending.forEach((key, operation) -> {
                if (!region.test(key)) return;
                drainClaim(key, operation);
                cancelled.add(operation);
            });
            pendingFetches.forEach((future, key) -> {
                if (region.test(key) && !future.isDone()) {
                    fetches.put(future, key);
                    pendingFetches.remove(future);
                    retiringLoads.add(key);
                }
            });
            // 未读占用没有原版 holder，不会触发预卸载回调。单独发无数据释放，等正 ACK。
            // 已有在途申请的键由 finishClaim 收束，避免先释放再被迟到的申请重新授予。
            for (ChunkKey key : inherited) {
                if (region.test(key) && !pending.containsKey(key)) {
                    retiringLoads.add(key);
                    unread.add(key);
                }
            }
        }
        unread.forEach(this::releaseUnread);
        cancelled.forEach(operation -> operation.future.completeExceptionally(splitLoadCancelled()));
        fetches.forEach((future, key) -> {
            future.completeExceptionally(splitLoadCancelled());
            // 拉取尚未完成，原版还未读入/修改区块，权威数据仍在物理服，可以无数据释放。
            // 已生成/已加载的区块不在这份集合内，仍由正常预卸载上传最终状态。
            releaseWhenConfirmed(key, null);
        });
    }

    /** 只有该区域的已授予占用、未知结果申请和数据拉取全部结束才允许提交分离。 */
    public boolean isSplitDrained() {
        synchronized (lifecycleLock) {
            if (splitDrainRegion == null) return true;
            return claimed.stream().noneMatch(splitDrainRegion)
                    && holderLoads.keySet().stream().noneMatch(splitDrainRegion)
                    && inherited.stream().noneMatch(splitDrainRegion)
                    && pending.keySet().stream().noneMatch(splitDrainRegion)
                    && pendingFetches.values().stream().noneMatch(splitDrainRegion)
                    && releases.keySet().stream().noneMatch(splitDrainRegion)
                    && retiringLoads.stream().noneMatch(splitDrainRegion);
        }
    }

    /**
     * 取消/结束分离围栏；已取消的 holder 不会复活，调用方必须先等它们卸载再允许玩家恢复。
     * 尚不确定网络结果的 draining 申请继续追踪并释放，不能因取消事务而丢失所有权账目。
     */
    public void cancelSplitDrain() {
        synchronized (lifecycleLock) {
            splitDrainRegion = null;
        }
    }

    /** 调用方持有 lifecycleLock。 */
    private boolean inSplitDrain(ChunkKey key) {
        return splitDrainRegion != null && splitDrainRegion.test(key);
    }

    private static ChunkLoadRetiredException splitLoadCancelled() {
        return new ChunkLoadRetiredException("分离准备已撤销旧玩家区域加载，等待原版卸载");
    }

    /**
     * 本地摘除占用记录（Phase 3 分离/合并：区块占用已在<b>服务端侧</b>迁移给
     * 其他组，本组不再拥有 —— 只清本地集合，不发 CHUNK_RELEASE：发了也会因
     * 占用者不符被拒）。摘除后该区块的迟到存盘上行被 {@link ChunkUploadService}
     * 过滤，不产生"上行被拒"日志噪音。
     */
    public void forgetLocal(ChunkKey key) {
        ReleaseOperation release;
        synchronized (lifecycleLock) {
            claimed.remove(key);
            machines.forget(key);
            forgetInherited(key);
            PresyncStore.take(key);
            retiringLoads.remove(key);
            serverDataKnown.remove(key);
            denials.remove(key);
            release = releases.remove(key);
        }
        if (release != null) {
            release.future().completeExceptionally(
                    new IllegalStateException("区块占用已由其他组接管"));
        }
    }

    /**
     * 权威合并已提交后的整组退休（调用前必须已经确认所有权转交）。与 forgetLocal 不同，
     * 这是不可恢复的代次终点：禁止新申请、终结未决加载/拉取/释放，并使所有旧重试失效。
     * 不能等 SERVER_STOPPED 再关停，因为原版 Saving worlds 本身正在等待这些加载结束。
     * 本方法不发 CHUNK_RELEASE；所有权已经属于新主，旧主无权释放或重新上传。
     */
    public void forgetAllLocal() {
        List<ClaimOperation> pendingClaims;
        List<CompletableFuture<Optional<CompoundTag>>> fetches;
        Map<ChunkKey, ReleaseOperation> activeReleases;
        synchronized (lifecycleLock) {
            transferred = true;
            shutdown = true;
            exitPreparing = true;
            exitFrozen = true;
            closeHolderLoads();
            pendingClaims = new ArrayList<>(pending.values());
            pending.clear();
            fetches = new ArrayList<>(pendingFetches.keySet());
            pendingFetches.clear();
            claimed.clear();
            machines.close();
            inherited.clear();
            uncheckedInherited.clear();
            idleInherited.clear();
            retiringLoads.clear();
            serverDataKnown.clear();
            denials.clear();
            activeReleases = new java.util.HashMap<>(releases);
            releases.clear();
            clearReleaseQueues();
        }
        pendingClaims.forEach(operation ->
                operation.future.completeExceptionally(new ChunkLoadRetiredException()));
        fetches.forEach(future -> future.completeExceptionally(new ChunkLoadRetiredException()));
        activeReleases.values().forEach(operation -> operation.future().completeExceptionally(
                new IllegalStateException("区块占用已由其他组接管")));
    }

    /** 已占用区块数（诊断用）。 */
    public int claimedCount() {
        return claimed.size();
    }

    /**
     * 首次从种子生成的区块在卸载前必须至少写回一次；否则物理服没有任何可供下一组加载的
     * 数据。已经释放或迁移的 key 没有本地基线，因而返回 false。
     */
    public boolean requiresInitialWrite(ChunkKey key) {
        return Boolean.FALSE.equals(serverDataKnown.get(key));
    }

    /**
     * 标记物理服已经耐久保存该区块。使用 replace 而不是 put，确保释放后的迟到 ACK 不会
     * 重新创建基线，也不会让一个已经不归本组所有的区块重新进入本地状态机。
     */
    public void markServerDataKnown(ChunkKey key) {
        serverDataKnown.replace(key, true);
    }

    /** 发起一次申请；操作身份、代次与在途位必须同时匹配才能发送。 */
    private void attemptClaim(ChunkKey key, ClaimOperation operation, long expectedGeneration) {
        JsonObject req = new JsonObject();
        req.addProperty("dimension", key.dimension());
        req.addProperty("x", key.x());
        req.addProperty("z", key.z());
        req.addProperty("groupId", groupId.toString());
        CompletableFuture<ControlMessage> response;
        long generation;
        synchronized (lifecycleLock) {
            if (!activeClaim(key, operation) || operation.inFlight
                    || operation.generation != expectedGeneration) {
                return;
            }
            operation.inFlight = true;
            operation.mergeBlocker = null;
            requests++;
            operation.allocationUncertain = true;
            operation.retryWaiting = false;
            operation.wakeRequested = false;
            generation = ++operation.generation;
            try {
                // 只附着在已经通过代次校验的真实申请上。登录期与撤销中的授权确认保持原路径，
                // 防止前方视野排队拖慢脚下区块的同步等待或延误释放。
                if (!operation.draining && movement.active() && !LoginLoadGuard.isLoginPhase()) {
                    Boolean forward = movement.priority(key);
                    if (forward != null) req.addProperty("forward", forward);
                }
                // request 只登记非阻塞网络写；与退出冻结在同一临界区线性化发送起点。
                response = Objects.requireNonNull(conn.request(
                        ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, req)), "请求 future");
            } catch (RuntimeException failure) {
                response = CompletableFuture.failedFuture(failure);
            }
        }
        response.whenComplete((reply, failure) -> finishClaim(
                key, operation, generation, reply, failure));
    }

    /** 调用方持有 lifecycleLock；身份判断使退出/替换后的迟到回调彻底失效。 */
    private boolean activeClaim(ChunkKey key, ClaimOperation operation) {
        return !shutdown && !exitPreparing && !exitFrozen
                && (!operation.future.isDone() || operation.draining)
                && pending.get(key) == operation;
    }

    private void finishClaim(ChunkKey key, ClaimOperation operation, long generation,
                             ControlMessage reply, Throwable failure) {
        ClaimOutcome outcome = null;
        UUID blocked = null;
        ChunkKey blocker = null;
        boolean wakeImmediately = false;
        boolean drainGranted = false;
        boolean drainDenied = false;
        boolean refused = false;
        long retryGeneration = generation;
        synchronized (lifecycleLock) {
            if (!activeClaim(key, operation) || !operation.inFlight
                    || operation.generation != generation) {
                return;
            }
            operation.inFlight = false;
            boolean validReply = failure == null && reply != null
                    && reply.type() == MessageType.CHUNK_CLAIM_RESPONSE
                    && reply.json().has("granted") && reply.json().get("granted").isJsonPrimitive()
                    && reply.json().getAsJsonPrimitive("granted").isBoolean();
            if (validReply && JsonUtil.getBoolean(reply.json(), "granted", false)) {
                // 缺少探测结果时走实际读取，绝不默认为可重新生成。
                boolean hasServerData = !reply.json().has("hasServerData")
                        || !reply.json().get("hasServerData").isJsonPrimitive()
                        || !reply.json().getAsJsonPrimitive("hasServerData").isBoolean()
                        || reply.json().get("hasServerData").getAsBoolean();
                serverDataKnown.put(key, hasServerData);
                claimed.add(key);
                forgetInherited(key);
                denials.remove(key);
                pending.remove(key, operation);
                if (operation.draining || inSplitDrain(key)) {
                    lateGrants++;
                    drainGranted = true;
                    retiringLoads.add(key);
                }
                else outcome = new ClaimOutcome(hasServerData);
            } else {
                if (validReply) operation.allocationUncertain = false;
                if (validReply && operation.draining) {
                    // 服务端明确拒绝，证明本次未知授权已经收束；分离区域不再触发合并。
                    pending.remove(key, operation);
                    denials.remove(key);
                    if (inherited.contains(key)) {
                        // 该拒绝可能来自 COMMIT 前的一次申请。中心已移交的占用仍需显式释放。
                        drainGranted = true;
                    } else {
                        retiringLoads.remove(key);
                        startReadyLoad(key);
                        drainDenied = true;
                    }
                } else if (validReply) {
                    refused = true;
                    String blockingGroupRaw = JsonUtil.getString(reply.json(), "blockingGroup", "");
                    String blockingChunkRaw = JsonUtil.getString(reply.json(), "blockingChunk", "?");
                    recordDenial(key, blockingGroupRaw, blockingChunkRaw);
                    try {
                        blocked = UUID.fromString(blockingGroupRaw);
                    } catch (IllegalArgumentException ignored) {
                        // 不可信的阻塞组字段不进入定向唤醒或合并触发链。
                    }
                    operation.blockingGroup = blocked;
                    // v11 早期中心没有 mergeable。新中心会明确标记预约、恢复和交还阶段仅重试。
                    // 保留 blockingGroup 以便提前唤醒，但不把本组、跨维度或非四邻的拒绝送去合并。
                    if (blocked != null && !blocked.equals(groupId)
                            && (!reply.json().has("mergeable")
                                || JsonUtil.getBoolean(reply.json(), "mergeable", false))) {
                        try {
                            ChunkKey candidate = ChunkKey.parse(blockingChunkRaw);
                            if (candidate.equals(key) || key.neighbors4().contains(candidate)) blocker = candidate;
                        } catch (IllegalArgumentException ignored) {
                            // 非法坐标只能等待下一次明确应答。
                        }
                    }
                    operation.mergeBlocker = blocker;
                    if (blocker != null) operation.nextLandingContact = System.nanoTime() + LANDING_CONTACT_INTERVAL;
                    if (blocker != null) conflicts++;
                    else retryOnly++;
                    LOGGER.debug("区块申请被拒（{} 秒后重试）: {} 阻塞组={} 阻塞区块={}",
                            retrySeconds, key.asString(), blockingGroupRaw, blockingChunkRaw);
                } else {
                    LOGGER.debug("区块申请通信失败，{} 秒后重试: {} ({})", retrySeconds,
                            key.asString(), failure != null ? failure.toString() : "非预期应答");
                }
                wakeImmediately = operation.wakeRequested;
                operation.wakeRequested = false;
                operation.retryWaiting = !wakeImmediately;
                if (wakeImmediately) {
                    retryGeneration = ++operation.generation;
                }
            }
        }
        if (drainGranted) {
            operation.future.completeExceptionally(splitLoadCancelled());
            releaseUnread(key);
            return;
        }
        if (drainDenied) return;
        if (outcome != null) {
            synchronized (lifecycleLock) {
                // grant 的本地登记与 future 完成之间可能恰好收到 COMMIT；此时不得把
                // “允许开始生成”的旧结果交给 ChunkMap，即使该 operation 已从 pending 摘除。
                if (transferred || retiringLoads.contains(key)) {
                    operation.future.completeExceptionally(new ChunkLoadRetiredException("该次授权已被撤销"));
                } else if (inSplitDrain(key)) {
                    retiringLoads.add(key);
                    operation.future.completeExceptionally(splitLoadCancelled());
                    // grant 已登记但还未交付原版，尚无任何生成/修改，可以安全撤销该占用。
                    releaseWhenConfirmed(key, null);
                }
                else operation.future.complete(outcome);
            }
            return;
        }
        // 只有明确拒绝才记录阻塞组；跨维度、预约和恢复保护等都可能只允许重试。
        // 日志在生命周期锁外写，避免一轮大量冲突延长交接临界区。
        if (refused) {
            long skipped = (blocker != null ? conflictLog : retryLog).sample();
            if (skipped >= 0) LOGGER.info("[P2P-DIAG] event=chunk_blocked group={} chunk={} blocking_group={} mergeable={} pending={} suppressed={}",
                    groupId, key.asString(), blocked, blocker != null, pending.size(), skipped);
        } else {
            long skipped = claimFailureLog.sample();
            if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=chunk_claim_failed group={} chunk={} cause={} response={} pending={} suppressed={}",
                    groupId, key.asString(), failure != null ? failure.getClass().getSimpleName() : "invalid_reply",
                    reply == null ? null : reply.type(), pending.size(), skipped);
        }
        if (blocker != null && !wakeImmediately) {
            boolean notifyMerge;
            synchronized (lifecycleLock) {
                notifyMerge = activeClaim(key, operation) && operation.generation == generation
                        && operation.retryWaiting && !operation.draining && !inSplitDrain(key);
            }
            if (notifyMerge) MergeTriggers.onClaimBlocked(blocked, key, blocker);
        }
        if (wakeImmediately) {
            attemptClaim(key, operation, retryGeneration);
        } else {
            scheduleRetry(key, operation, retryGeneration);
        }
    }

    /** 定时兜底保留原配置间隔；事件唤醒后该闭包持有的旧代次只会空操作。 */
    private void scheduleRetry(ChunkKey key, ClaimOperation operation, long generation) {
        try {
            retryScheduler.accept(() -> attemptClaim(key, operation, generation));
        } catch (RuntimeException schedulingFailure) {
            boolean failedCurrent = false;
            synchronized (lifecycleLock) {
                // 提交旧 timer 的同时可能已经被事件唤醒；只有仍等待这一代 timer 的
                // 操作可以失败，绝不能让旧调度异常删除新的在途请求或覆盖它的成功结果。
                if (operation.generation == generation && operation.retryWaiting
                        && !operation.inFlight && pending.remove(key, operation)) {
                    denials.remove(key);
                    failedCurrent = true;
                }
            }
            if (failedCurrent) {
                operation.future.completeExceptionally(schedulingFailure);
            }
        }
    }

    /** 记录一次拒绝；同一 key 连续被拒累加次数并保留首次拒绝时间。 */
    private void recordDenial(ChunkKey key, String blockingGroup, String blockingChunk) {
        long now = System.currentTimeMillis();
        denials.compute(key, (ignored, previous) -> previous == null
                ? new ClaimDiagnostics(blockingGroup, blockingChunk, 1, now, now)
                : new ClaimDiagnostics(blockingGroup, blockingChunk,
                        previous.attempts() + 1, previous.firstDeniedAtMillis(), now));
    }

    // ------------------------------------------------------------ 数据拉取

    /**
     * 拉取区块的服务端数据（CHUNK_DATA_REQUEST → CHUNK_DATA）。
     * <p>
     * <b>预同步优先（Phase 3）</b>：合并接管方 B 的暂存库（{@link PresyncStore}）
     * 里若有该区块（A 经 P2P 直发的镜像，与服务端存档同源），直接消费返回，
     * 省一次服务端往返与下行带宽（规范"继承"）。
     * <p>
     * 返回 {@code Optional.empty()} 表示服务端确认"无此区块数据"（探测误报），
     * 调用方应回退种子生成。通信失败先快速重试 {@value #FETCH_FAST_RETRIES} 次，
     * 之后转慢速（申请重试间隔）——<b>绝不</b>降级为本地生成：服务端明确说有数据，
     * 擅自重新生成会在下次上行时覆盖服务端存档，属于数据丢失事故。
     */
    public CompletableFuture<Optional<CompoundTag>> fetchChunkData(ChunkKey key) {
        CompletableFuture<Optional<CompoundTag>> future = new CompletableFuture<>();
        synchronized (lifecycleLock) {
            if (transferred || stoppingLoads) {
                return CompletableFuture.failedFuture(new ChunkLoadRetiredException());
            }
            if (shutdown) {
                return CompletableFuture.failedFuture(new IllegalStateException("组运行时已关停"));
            }
            if (inSplitDrain(key) || retiringLoads.contains(key)) {
                // 可能在 claim 完成和 thenCompose 发起拉取之间进入分离准备。
                if (claimed.contains(key)) {
                    retiringLoads.add(key);
                    releaseWhenConfirmed(key, null);
                }
                return CompletableFuture.failedFuture(splitLoadCancelled());
            }
            CompoundTag staged = PresyncStore.take(key);
            if (staged != null) {
                // 只有通过中心检查点提交的键才能命中缓存，不得把旧接管快照当成首次生成重写。
                serverDataKnown.replace(key, true);
                return CompletableFuture.completedFuture(Optional.of(staged));
            }
            pendingFetches.put(future, key);
        }
        future.whenComplete((result, error) -> pendingFetches.remove(future));
        attemptFetch(key, future, 0);
        return future;
    }

    /** 发起一次数据拉取；失败按次数决定快/慢重试。 */
    private void attemptFetch(ChunkKey key, CompletableFuture<Optional<CompoundTag>> future,
                              int attempt) {
        JsonObject req = new JsonObject();
        req.addProperty("dimension", key.dimension());
        req.addProperty("x", key.x());
        req.addProperty("z", key.z());
        CompletableFuture<ControlMessage> response;
        synchronized (lifecycleLock) {
            if (future.isDone()) return;
            if (!pendingFetches.containsKey(future)) {
                future.completeExceptionally(splitLoadCancelled());
                return;
            }
            if (shutdown) {
                future.completeExceptionally(transferred ? new ChunkLoadRetiredException()
                        : new IllegalStateException("组运行时已关停"));
                return;
            }
            try {
                // 与退休共享临界区，保证退休返回后不会再开始新的 NBT 请求。
                response = Objects.requireNonNull(conn.request(
                        ControlMessage.of(MessageType.CHUNK_DATA_REQUEST, req)), "请求 future");
            } catch (RuntimeException failure) {
                response = CompletableFuture.failedFuture(failure);
            }
        }
        response.whenCompleteAsync((resp, err) -> {
                    if (future.isDone()) return;
                    if (shutdown) {
                        future.completeExceptionally(transferred ? new ChunkLoadRetiredException()
                                : new IllegalStateException("组运行时已关停"));
                        return;
                    }
                    if (resp != null && resp.type() == MessageType.CHUNK_DATA) {
                        try {
                            if (!resp.json().has("exists") || !resp.json().get("exists").isJsonPrimitive()
                                    || !resp.json().getAsJsonPrimitive("exists").isBoolean()) {
                                throw new IllegalStateException("中心未明确返回区块存在性");
                            }
                            if (!resp.json().get("exists").getAsBoolean()) {
                                completeFetch(future, Optional.empty()); // 服务端确认无数据 → 种子生成
                                return;
                            }
                            CompoundTag tag = NbtIo.readCompressed(
                                    new ByteArrayInputStream(resp.binary()),
                                    NbtAccounter.create(MAX_CHUNK_NBT_BYTES));
                            completeFetch(future, Optional.of(tag));
                            return;
                        } catch (Exception e) {
                            long skipped = fetchFailureLog.sample();
                            if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=chunk_decode_failed group={} chunk={} attempt={} bytes={} suppressed={}",
                                    groupId, key.asString(), attempt, resp.binary().length, skipped, e);
                        }
                    } else {
                        long skipped = fetchFailureLog.sample();
                        if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=chunk_fetch_failed group={} chunk={} attempt={} cause={} response={} suppressed={}",
                                groupId, key.asString(), attempt, err != null ? err.getClass().getSimpleName() : "invalid_reply",
                                resp == null ? null : resp.type(), skipped);
                    }
                    long delay = attempt < FETCH_FAST_RETRIES ? 2 : retrySeconds;
                    ThreadPools.scheduler().schedule(
                            () -> attemptFetch(key, future, attempt + 1), delay, TimeUnit.SECONDS);
                }, ThreadPools.io()); // NBT 解压是重活，别占 Netty 事件循环
    }

    /** 解压可与 COMMIT 并行；交付结果时再验证代次，不能以迟到 NBT 恢复旧加载。 */
    private void completeFetch(CompletableFuture<Optional<CompoundTag>> future,
                               Optional<CompoundTag> result) {
        synchronized (lifecycleLock) {
            if (transferred) future.completeExceptionally(new ChunkLoadRetiredException());
            else if (shutdown) future.completeExceptionally(new IllegalStateException("组运行时已关停"));
            else {
                ChunkKey key = pendingFetches.get(future);
                if (key == null) {
                    future.completeExceptionally(splitLoadCancelled());
                    return;
                }
                // 实际读取可能纠正 region 提示。先撤销乐观基线，再开放生成和卸载。
                if (result.isEmpty()) serverDataKnown.replace(key, false);
                future.complete(result);
            }
        }
    }

    // ------------------------------------------------------------ 释放

    /**
     * 可靠释放区块占用。请求失败、应答类型错误、{@code released=false}，以及携带最终
     * 数据时 {@code finalDataWritten=false}，都保留本地 claim 并通过异步 scheduler 无限重试。
     * 只有物理服务端给出完整正 ACK 后，才原子清理 claim 与数据基线并完成返回 future。
     */
    public CompletableFuture<Void> releaseWhenConfirmed(ChunkKey key, byte[] gzipNbt) {
        ReleaseOperation operation;
        synchronized (lifecycleLock) {
            if (shutdown) {
                return CompletableFuture.failedFuture(new IllegalStateException("组运行时已关停"));
            }
            if (exitFrozen) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("退出清单已冻结，禁止启动新的区块释放"));
            }
            if (!claimed.contains(key) && !(inherited.contains(key) && gzipNbt == null)) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("区块不属于当前组，不能释放: " + key.asString()));
            }
            operation = releases.get(key);
            if (operation == null) {
                byte[] payload = gzipNbt == null ? null : gzipNbt.clone();
                operation = new ReleaseOperation(
                        UUID.randomUUID(), payload, new CompletableFuture<>());
                releases.put(key, operation);
            } else {
                // 同一 key 的预卸载请求只允许一个在途事务；后续调用共享同一 future，
                // 防止重复 CHUNK_RELEASE 造成服务端竞争和本地卸载顺序失真。
                return operation.future();
            }
        }
        // 整笔归属只有在 COMMIT 到达后才已知，尤其是未附带快照的 inheritedClaims。
        // 先登记同一 releaseId，再异步等发布。正常读取、退出屏障和其他坐标不会在这里阻塞。
        ReleaseOperation registered = operation;
        CompletableFuture<Void> publication = PresyncStore.ownershipPublication();
        if (publication == null) attemptRelease(key, operation);
        else publication.whenComplete((ignored, failure) -> {
            if (failure == null) attemptRelease(key, registered);
            else failRelease(key, registered, failure);
        });
        return operation.future();
    }

    /** 旧调用点兼容层：保留返回 future，调用方可等待；实现本身不再 fire-and-forget。 */
    public CompletableFuture<Void> releaseWithData(ChunkKey key, byte[] gzipNbt) {
        return releaseWhenConfirmed(key, gzipNbt);
    }

    /** 发起或继续一次释放尝试；已开始的操作在 exitFrozen 后仍可继续重试。 */
    private void attemptRelease(ChunkKey key, ReleaseOperation operation) {
        synchronized (lifecycleLock) {
            if (releases.get(key) != operation) {
                return;
            }
            if (shutdown) {
                failRelease(key, operation, new IllegalStateException("组运行时已关停"));
                return;
            }
        }
        operation.beginAttempt();
        JsonObject req = new JsonObject();
        req.addProperty("dimension", key.dimension());
        req.addProperty("x", key.x());
        req.addProperty("z", key.z());
        req.addProperty("groupId", groupId.toString());
        req.addProperty("releaseId", operation.releaseId().toString());
        var responseFuture = releaseWindow.submit(() -> {
            synchronized (lifecycleLock) {
                // 压缩/构造请求期间可能已提交迁移；在真实发送点再次线性化检查，
                // 避免退休后继续向物理服释放已经属于新主的 key。
                if (shutdown || releases.get(key) != operation) throw new ChunkLoadRetiredException();
                return conn.request(ControlMessage.of(
                        MessageType.CHUNK_RELEASE, req, operation.gzipNbt()));
            }
        });
        responseFuture.whenComplete((resp, err) -> {
            if (err == null && isPositiveReleaseAck(resp, operation.gzipNbt())) {
                completeRelease(key, operation);
            } else {
                Throwable cause = err != null ? err
                        : new IllegalStateException("区块释放未获完整正 ACK");
                scheduleReleaseRetry(key, operation, cause);
            }
        });
    }

    private boolean isPositiveReleaseAck(ControlMessage response, byte[] gzipNbt) {
        if (response == null || response.type() != MessageType.CHUNK_RELEASE_ACK
                || !JsonUtil.getBoolean(response.json(), "released", false)) {
            return false;
        }
        return gzipNbt == null || gzipNbt.length == 0
                || JsonUtil.getBoolean(response.json(), "finalDataWritten", false);
    }

    private void scheduleReleaseRetry(ChunkKey key, ReleaseOperation operation, Throwable cause) {
        synchronized (lifecycleLock) {
            if (releases.get(key) != operation || shutdown) {
                return;
            }
        }
        int attempt = operation.attemptCount();
        // 断网时每个区块都会无限轮询。只记录首次和每 30 次里程碑，既能确认重试
        // 仍在推进，又不会让 latest.log 被每秒重复消息淹没。
        if (attempt == 1 || attempt % 30 == 0) {
            LOGGER.warn("区块释放第 {} 次未确认，将继续重试: {} ({})",
                    attempt, key.asString(), cause.toString());
        }
        try {
            retryScheduler.accept(() -> attemptRelease(key, operation));
        } catch (RuntimeException schedulingFailure) {
            // 调度器已关闭时让等待者收到明确失败，仍保留本地占用和数据基线。
            failRelease(key, operation, schedulingFailure);
        }
    }

    private void completeRelease(ChunkKey key, ReleaseOperation operation) {
        boolean completed;
        synchronized (lifecycleLock) {
            completed = releases.remove(key, operation);
            if (completed) {
                // 先在同一临界区摘除 claim 与基线，再完成 future；任何后续上传都会看到
                // “已释放”并被过滤，迟到的 markServerDataKnown 也只能 replace 现有项。
                claimed.remove(key);
                machines.forget(key);
                forgetInherited(key);
                PresyncStore.take(key);
                retiringLoads.remove(key);
                serverDataKnown.remove(key);
                startReadyLoad(key);
            }
        }
        if (completed) {
            int attempts = operation.attemptCount();
            if (attempts > 1) {
                LOGGER.info("区块释放在第 {} 次尝试获得确认: {}",
                        attempts, key.asString());
            } else {
                LOGGER.debug("区块释放已确认: {}", key.asString());
            }
            // 正释放 ACK 已足以开放原版卸载；必须先完成屏障，再启动纯垃圾回收。
            // 即使连接/调度器正好关闭，回执确认异常也绝不能把已成功的卸载重新卡住。
            operation.future().complete(null);
            attemptReceiptConfirmation(key, operation);
        }
    }

    /**
     * 后台确认服务端成功回执已送达。确认 ACK 丢失时可安全无限重放：服务端即使已经
     * 删除回执也会返回 accepted=true；本流程不重新加入 releases，因而不阻塞卸载。
     */
    private void attemptReceiptConfirmation(
            ChunkKey key, ReleaseOperation operation) {
        if (shutdown) {
            return;
        }
        int attempt = operation.beginConfirmationAttempt();
        JsonObject req = new JsonObject();
        req.addProperty("releaseId", operation.releaseId().toString());
        req.addProperty("groupId", groupId.toString());
        var responseFuture = receiptWindow.submit(() -> {
            synchronized (lifecycleLock) {
                if (shutdown) throw new ChunkLoadRetiredException();
                return conn.request(ControlMessage.of(
                        MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM, req));
            }
        });
        responseFuture.whenComplete((response, failure) -> {
            boolean accepted = failure == null
                    && response != null
                    && response.type()
                    == MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM
                    && JsonUtil.getBoolean(
                    response.json(), "accepted", false);
            if (accepted) {
                if (attempt > 1) {
                    LOGGER.debug("区块释放回执在第 {} 次确认后已回收: {}",
                            attempt, key.asString());
                }
                return;
            }
            scheduleReceiptConfirmationRetry(
                    key, operation, attempt,
                    failure != null ? failure
                            : new IllegalStateException("释放回执确认未获正 ACK"));
        });
    }

    private void scheduleReceiptConfirmationRetry(
            ChunkKey key, ReleaseOperation operation,
            int attempt, Throwable cause) {
        if (shutdown) {
            return;
        }
        if (attempt == 1 || attempt % 30 == 0) {
            LOGGER.debug("区块释放回执第 {} 次确认失败，后台继续重试: {} ({})",
                    attempt, key.asString(), cause.toString());
        }
        try {
            retryScheduler.accept(() ->
                    attemptReceiptConfirmation(key, operation));
        } catch (RuntimeException schedulingFailure) {
            // 回执最多暂时留到周期快照/整组清理；绝不能影响已经开放的本地卸载。
            LOGGER.debug("区块释放回执确认调度器已停止: {} ({})",
                    key.asString(), schedulingFailure.toString());
        }
    }

    private void failRelease(ChunkKey key, ReleaseOperation operation, Throwable cause) {
        if (releases.remove(key, operation)) {
            operation.future().completeExceptionally(cause);
        }
    }

    /**
     * 退出准备阶段：停止新的 claim 并终止未决申请。已经登记的普通 release 不受影响，
     * 这样预卸载屏障可以在网络恢复后继续完成；调用方应等待它们清空后再 freeze。
     */
    public void beginExitPreparation() {
        Map<ChunkKey, ClaimOperation> pendingClaims;
        synchronized (lifecycleLock) {
            if (shutdown || exitPreparing) {
                return;
            }
            exitPreparing = true;
            pendingClaims = new java.util.HashMap<>(pending);
            pending.clear();
            denials.clear();
        }
        pendingClaims.values().forEach(operation -> operation.future.completeExceptionally(
                new ChunkLoadRetiredException("主客户端正在准备退出事务")));
    }

    /**
     * 进程正常关闭、异常断联都可能跳过 EXIT_BEGIN。停止之后重试一个还在他组的边界申请，
     * 会让 saveAllChunks 永远等待这个 holder。仅终止还没有交给原版的加载，已经取得的
     * 归属、最终上行与释放回执仍交给既有停服流程，避免为了退出丢弃已发生的写入。
     */
    public void stopPendingLoads() {
        beginExitPreparation();
        List<CompletableFuture<Optional<CompoundTag>>> unfinished;
        synchronized (lifecycleLock) {
            stoppingLoads = true;
            closeHolderLoads();
            unfinished = new ArrayList<>(pendingFetches.keySet());
            pendingFetches.clear();
        }
        unfinished.forEach(future -> future.completeExceptionally(
                new ChunkLoadRetiredException("服务端停止，取消尚未交付的区块读取")));
    }

    /**
     * 冻结当前占用并返回快照。所有未决申请异常结束；此后普通释放同样被抑制，
     * 最终由 EXIT_COMMIT 在物理服整组释放。
     */
    public Set<ChunkKey> freezeForExit() {
        Map<ChunkKey, ClaimOperation> pendingClaims;
        Set<ChunkKey> snapshot;
        synchronized (lifecycleLock) {
            exitPreparing = true;
            exitFrozen = true;
            closeHolderLoads();
            pendingClaims = new java.util.HashMap<>(pending);
            pending.clear();
            denials.clear();
            var owned = new java.util.HashSet<>(claimed);
            owned.addAll(inherited);
            snapshot = Set.copyOf(owned);
        }
        pendingClaims.values().forEach(operation -> operation.future.completeExceptionally(
                new IllegalStateException("主客户端正在提交退出事务")));
        return snapshot;
    }

    /** 关停：未决申请全部异常完成（区块加载链随集成服务端停摆，不泄漏）。 */
    public void shutdown() {
        Map<ChunkKey, ClaimOperation> pendingClaims;
        Map<ChunkKey, ReleaseOperation> activeReleases;
        List<CompletableFuture<Optional<CompoundTag>>> fetches;
        synchronized (lifecycleLock) {
            shutdown = true;
            exitPreparing = true;
            exitFrozen = true;
            closeHolderLoads();
            pendingClaims = new java.util.HashMap<>(pending);
            pending.clear();
            fetches = new ArrayList<>(pendingFetches.keySet());
            pendingFetches.clear();
            activeReleases = new java.util.HashMap<>(releases);
            releases.clear();
            clearReleaseQueues();
            claimed.clear();
            machines.close();
            inherited.clear();
            uncheckedInherited.clear();
            idleInherited.clear();
            retiringLoads.clear();
            serverDataKnown.clear();
            denials.clear();
        }
        pendingClaims.values().forEach(operation -> operation.future.completeExceptionally(
                new IllegalStateException("组运行时已关停")));
        activeReleases.values().forEach(operation -> operation.future().completeExceptionally(
                new IllegalStateException("组运行时已关停")));
        fetches.forEach(future -> future.completeExceptionally(
                new IllegalStateException("组运行时已关停")));
    }
}
