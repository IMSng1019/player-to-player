package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.CompoundTag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 主客户端区块预卸载状态机。
 * <p>
 * 原版决定卸载区块时，本服务先建立一个按 {@link ChunkKey} 去重的异步屏障：服务端完成
 * 最终数据写回并确认释放所有权前，屏障绝不成功完成。新一代同坐标的加载等待这个屏障，
 * 以免原版取消待卸载时复用已交出所有权的 holder。
 * <p>
 * 是否携带最终 NBT 由三个条件共同决定：区块仍带原版 unsaved 标记、存在实时未确认版本，
 * 或本次 claim 时物理服没有数据基线。三者都为 false 时只发送无数据释放，避免重复传输。
 */
public final class ChunkPreUnloadService {

    private static final Logger LOGGER =
            LoggerFactory.getLogger("player_to_player/chunk-pre-unload");

    private final Predicate<ChunkKey> claimedPredicate;
    private final Predicate<ChunkKey> unacknowledgedPredicate;
    private final Predicate<ChunkKey> initialWritePredicate;
    private final Function<ChunkKey, CompletableFuture<Void>> drainUploads;
    private final BiFunction<ChunkKey, byte[], CompletableFuture<Void>> releaser;
    private final Consumer<ChunkKey> uploadForgetter;
    private final Function<CompoundTag, byte[]> compressor;
    private final Executor compressionExecutor;
    private final Consumer<Runnable> retryScheduler;

    private final Object lock = new Object();
    private final Map<ChunkKey, CompletableFuture<Void>> barriers = new HashMap<>();
    // 原版已移走的 holder 不能再作为合并快照来源。仅在需要写回时保留最后一次成功
    // 序列化的 NBT，直到释放确认。快照一旦捕获，压缩失败也不能再读已经卸载的实体。
    private final Map<ChunkKey, CompoundTag> finalSnapshots = new HashMap<>();
    /** 仅统计本地快照/压缩阶段失败；网络重试由 ChunkClaimClient 单独采样记录。 */
    private final Map<ChunkKey, Integer> localRetryCounts = new HashMap<>();

    /** 已开始退出准备；仍允许正在形成的原版卸载加入屏障集合。 */
    private boolean exitPreparing;

    /** awaitQuiescent 已请求在屏障清空的同一临界区内完成冻结。 */
    private boolean freezeRequested;

    /** 冻结后不再创建普通释放屏障，剩余区块由退出事务统一处理。 */
    private boolean exitFrozen;
    /** 合并已交权的旧实例同样停止释放，但不得为新主保留或发布退出快照。 */
    private boolean retired;

    private boolean shutdown;
    private CompletableFuture<Void> quiescentFuture;

    /** 生产构造器：直接连接可靠 claim/release 状态与实时上行状态。 */
    public ChunkPreUnloadService(ChunkClaimClient claims, ChunkUploadService uploads) {
        this(claims::isClaimed,
                uploads::hasUnacknowledged,
                claims::requiresInitialWrite,
                uploads::prepareRelease,
                (key, bytes) -> DurableTicks.drained().thenCompose(ignored -> claims.releaseWhenConfirmed(key, bytes)),
                uploads::forget,
                ChunkUploadService::compress,
                ThreadPools.io(),
                task -> ThreadPools.scheduler().schedule(task, 1, TimeUnit.SECONDS));
    }

    /**
     * 包可见测试构造器。依赖均以行为接口注入，使并发状态机无需启动 Minecraft 或 Netty。
     */
    ChunkPreUnloadService(
            Predicate<ChunkKey> claimedPredicate,
            Predicate<ChunkKey> unacknowledgedPredicate,
            Predicate<ChunkKey> initialWritePredicate,
            BiFunction<ChunkKey, byte[], CompletableFuture<Void>> releaser,
            Consumer<ChunkKey> uploadForgetter,
            Function<CompoundTag, byte[]> compressor,
            Executor compressionExecutor) {
        this(claimedPredicate, unacknowledgedPredicate, initialWritePredicate,
                ignored -> CompletableFuture.completedFuture(null),
                releaser, uploadForgetter, compressor, compressionExecutor,
                task -> ThreadPools.scheduler().schedule(task, 1, TimeUnit.SECONDS));
    }

    ChunkPreUnloadService(
            Predicate<ChunkKey> claimedPredicate,
            Predicate<ChunkKey> unacknowledgedPredicate,
            Predicate<ChunkKey> initialWritePredicate,
            Function<ChunkKey, CompletableFuture<Void>> drainUploads,
            BiFunction<ChunkKey, byte[], CompletableFuture<Void>> releaser,
            Consumer<ChunkKey> uploadForgetter,
            Function<CompoundTag, byte[]> compressor,
            Executor compressionExecutor,
            Consumer<Runnable> retryScheduler) {
        this.claimedPredicate = Objects.requireNonNull(claimedPredicate, "claimedPredicate");
        this.unacknowledgedPredicate = Objects.requireNonNull(
                unacknowledgedPredicate, "unacknowledgedPredicate");
        this.initialWritePredicate = Objects.requireNonNull(
                initialWritePredicate, "initialWritePredicate");
        this.drainUploads = Objects.requireNonNull(drainUploads, "drainUploads");
        this.releaser = Objects.requireNonNull(releaser, "releaser");
        this.uploadForgetter = Objects.requireNonNull(uploadForgetter, "uploadForgetter");
        this.compressor = Objects.requireNonNull(compressor, "compressor");
        this.compressionExecutor = Objects.requireNonNull(
                compressionExecutor, "compressionExecutor");
        this.retryScheduler = Objects.requireNonNull(retryScheduler, "retryScheduler");
    }

    /**
     * 建立或复用一个区块的预卸载屏障。
     *
     * @param key              维度与区块坐标
     * @param unsaved          原版最终 ChunkAccess 的 unsaved 状态
     * @param snapshotSupplier 异步取得最终不可变 NBT；生产路径每次都调度到服务器主线程
     * @return 正 ACK 后完成的共享 future；退出已冻结或本地已无 claim 时立即成功
     */
    public CompletableFuture<Void> begin(
            ChunkKey key, boolean unsaved,
            Supplier<CompletableFuture<CompoundTag>> snapshotSupplier) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(snapshotSupplier, "snapshotSupplier");

        CompletableFuture<Void> barrier;
        CompletableFuture<Void> uploadsDone;
        synchronized (lock) {
            if (shutdown) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("预卸载服务已关停"));
            }
            if (exitFrozen || !claimedPredicate.test(key)) {
                // 退出事务已经固定剩余所有权，或该区块早已释放/迁移；两种情况都不应
                // 再发送普通 CHUNK_RELEASE，也不能给原版卸载挂一个永远无意义的依赖。
                return CompletableFuture.completedFuture(null);
            }
            barrier = barriers.get(key);
            if (barrier != null) {
                return barrier;
            }
            barrier = new CompletableFuture<>();
            barriers.put(key, barrier);
            // 只在建立新屏障时封住普通发包。最终快照与压缩可以同时进行，本地失败
            // 后重试也共用这次等待，不能重开实时上行或提前遗忘最后一个未确认版本。
            uploadsDone = drainUploads.apply(key);
        }

        attempt(key, unsaved, snapshotSupplier, barrier, uploadsDone);
        return barrier;
    }

    /** 执行一次本地快照/压缩，再交给 ChunkClaimClient 的可靠释放循环。 */
    private void attempt(ChunkKey key, boolean unsaved,
                         Supplier<CompletableFuture<CompoundTag>> snapshotSupplier,
                         CompletableFuture<Void> barrier, CompletableFuture<Void> uploadsDone) {
        synchronized (lock) {
            if (barriers.get(key) != barrier || shutdown) {
                return;
            }
        }

        try {
            boolean needsFinalData = unsaved
                    || unacknowledgedPredicate.test(key)
                    || initialWritePredicate.test(key);
            CompletableFuture<byte[]> payloadFuture;
            if (needsFinalData) {
                // ChunkSerializer.write 必须在集成服务端主线程执行。supplier 每次尝试都返回
                // 一个由 GroupRuntime 调度到服务器线程的 future；gzip 随后转后台线程。
                CompoundTag previous;
                synchronized (lock) {
                    previous = finalSnapshots.get(key);
                }
                CompletableFuture<CompoundTag> snapshotFuture = previous != null
                        ? CompletableFuture.completedFuture(previous)
                        : Objects.requireNonNull(snapshotSupplier.get(), "最终区块快照 future 为空")
                        .thenApply(snapshot -> {
                            synchronized (lock) {
                                if (barriers.get(key) == barrier) {
                                    finalSnapshots.put(key, Objects.requireNonNull(snapshot));
                                }
                            }
                            return snapshot;
                        });
                payloadFuture = snapshotFuture.thenApplyAsync(snapshot -> {
                    Objects.requireNonNull(snapshot, "最终区块快照为空");
                    byte[] compressed = compressor.apply(snapshot);
                    if (compressed == null || compressed.length == 0) {
                        throw new IllegalStateException("最终区块 NBT 压缩失败");
                    }
                    return compressed;
                }, compressionExecutor);
            } else {
                payloadFuture = CompletableFuture.completedFuture(null);
            }

            payloadFuture.thenCombine(uploadsDone, (payload, ignored) -> payload).thenCompose(payload -> {
                synchronized (lock) {
                    // 已提交的迁移会主动结束旧屏障；迟到的快照/压缩结果只能被丢弃，
                    // 不能再对新主拥有的区块发送旧 release。
                    if (barriers.get(key) != barrier || shutdown || exitFrozen) {
                        return CompletableFuture.completedFuture(null);
                    }
                    CompletableFuture<Void> release = releaser.apply(key, payload);
                    return Objects.requireNonNull(release, "区块释放 future 为空");
                }
            }).whenComplete((ignored, error) -> {
                if (error == null) {
                    completeSuccessfully(key, barrier);
                    return;
                }
                retryAfterLocalFailure(key, unsaved, snapshotSupplier, barrier, uploadsDone, error);
            });
        } catch (Throwable error) {
            retryAfterLocalFailure(key, unsaved, snapshotSupplier, barrier, uploadsDone, error);
        }
    }

    /**
     * 正常网络失败由 ChunkClaimClient 内部无限重试；这里兜底处理快照、压缩或生命周期竞态，
     * 同样不把屏障降级为成功。只要仍持有 claim，就重新取得最新快照再尝试。
     */
    private void retryAfterLocalFailure(
            ChunkKey key, boolean unsaved,
            Supplier<CompletableFuture<CompoundTag>> snapshotSupplier,
            CompletableFuture<Void> barrier, CompletableFuture<Void> uploadsDone, Throwable error) {
        int retryCount;
        synchronized (lock) {
            if (barriers.get(key) != barrier || shutdown) {
                return;
            }
            retryCount = localRetryCounts.merge(key, 1, Integer::sum);
        }
        if (!claimedPredicate.test(key)) {
            // 释放 future 可能因外部合并迁移而异常结束；服务端所有权已经不属于本组时，
            // 本地无需再次释放，按成功清理实时状态即可。
            completeSuccessfully(key, barrier);
            return;
        }
        if (retryCount == 1 || retryCount % 30 == 0) {
            LOGGER.warn("区块预卸载本地阶段第 {} 次失败，1 秒后重试: {}",
                    retryCount, key.asString(), error);
        }
        try {
            retryScheduler.accept(() -> attempt(key, unsaved, snapshotSupplier, barrier, uploadsDone));
        } catch (RuntimeException schedulingError) {
            // scheduler 短暂拒绝时保持屏障未完成；使用公共 scheduler 再做一次兜底，避免
            // 因单次 RejectedExecutionException 永久失去重试任务。
            ThreadPools.scheduler().schedule(
                    () -> attempt(key, unsaved, snapshotSupplier, barrier, uploadsDone),
                    1, TimeUnit.SECONDS);
        }
    }

    /**
     * 原版已移除旧 holder 后，同一坐标可能在网络 ACK 前创建新 holder。新加载必须
     * 等待旧一代的 release 和上传队列清理完成。返回副本，防止加载方取消共享屏障。
     */
    public CompletableFuture<Void> awaitRelease(ChunkKey key) {
        synchronized (lock) {
            CompletableFuture<Void> barrier = barriers.get(key);
            return barrier == null ? CompletableFuture.completedFuture(null) : barrier.copy();
        }
    }

    /** 预同步合并不能漏掉在途写回。返回副本以隔离发送线程对标签的处理。 */
    CompoundTag snapshotForTransfer(ChunkKey key) {
        CompoundTag snapshot;
        synchronized (lock) {
            snapshot = finalSnapshots.get(key);
        }
        return snapshot == null ? null : snapshot.copy();
    }

    public boolean isReleasing(ChunkKey key) {
        synchronized (lock) {
            return barriers.containsKey(key);
        }
    }

    /** 普通卸载和分离优先。闲置回收每轮最多新增八个屏障，积压达到 32 时停止追加。 */
    boolean hasIdleCapacity() {
        synchronized (lock) {
            return !exitPreparing && !exitFrozen && !shutdown && barriers.size() <= 24;
        }
    }

    private void completeSuccessfully(ChunkKey key, CompletableFuture<Void> barrier) {
        CompletableFuture<Void> quiescent = null;
        int localRetries;
        synchronized (lock) {
            if (!barriers.remove(key, barrier)) {
                return;
            }
            finalSnapshots.remove(key);
            try {
                uploadForgetter.accept(key);
            } catch (RuntimeException error) {
                // 所有权已经由服务端确认释放，不能重新发送 release。遗忘操作只是本地内存清理，
                // 记录异常后仍完成屏障；后续上行还有 claimedPredicate 作为第二道过滤。
                LOGGER.warn("区块释放已确认，但清理实时上传状态失败: {}", key.asString(), error);
            }
            localRetries = localRetryCounts.getOrDefault(key, 0);
            localRetryCounts.remove(key);
            if (freezeRequested && barriers.isEmpty()) {
                // 与 begin 使用同一把锁：从“最后一个屏障移除”到“禁止新屏障”之间没有窗口。
                exitFrozen = true;
                quiescent = quiescentFuture;
                quiescentFuture = null;
            }
        }

        barrier.complete(null);
        if (quiescent != null) {
            quiescent.complete(null);
        }
        if (localRetries > 0) {
            LOGGER.info("区块预卸载在 {} 次本地重试后确认: {}",
                    localRetries, key.asString());
        } else {
            LOGGER.debug("区块预卸载已确认: {}", key.asString());
        }
    }

    /** 进入退出准备；停止新 claim 由 ChunkClaimClient 负责，本服务仍接纳并追踪卸载竞态。 */
    public void beginExitPreparation() {
        synchronized (lock) {
            exitPreparing = true;
        }
    }

    /**
     * 等待全部普通预卸载完成，并在最后一个屏障移除的同一临界区内冻结新屏障。
     * 返回 future 完成后，调用方可以安全固定 ChunkClaimClient 的剩余 ownership manifest。
     */
    public CompletableFuture<Void> awaitQuiescent() {
        synchronized (lock) {
            exitPreparing = true;
            freezeRequested = true;
            if (exitFrozen) {
                return CompletableFuture.completedFuture(null);
            }
            if (barriers.isEmpty()) {
                exitFrozen = true;
                return CompletableFuture.completedFuture(null);
            }
            if (quiescentFuture == null) {
                quiescentFuture = new CompletableFuture<>();
            }
            return quiescentFuture;
        }
    }

    /**
     * 最后一笔普通释放结束后，时间帧可能仍在等回执，甚至已因掉线失败。此时既不能再发
     * 普通释放，也没有可供 recordExitChunk 核对的退出清单。先在卸载现场留住完整快照，
     * 等正常退出或本地隔离接手。原版世界只在服务端线程读取，不在状态锁内序列化。
     */
    boolean retainFrozenUnload(ChunkKey key, Supplier<CompoundTag> capture) {
        synchronized (lock) {
            if (!exitFrozen || shutdown || retired || !claimedPredicate.test(key)) return false;
        }
        CompoundTag snapshot = Objects.requireNonNull(capture.get());
        synchronized (lock) {
            // 隔离线程可能刚接走第一批快照。发布清单前的第二次收集与卸载都在服务端线程，
            // 所以这里即使晚于 sealForLocalExit，也不会遗漏本次卸载。
            if (!shutdown && !retired && claimedPredicate.test(key)) finalSnapshots.put(key, snapshot);
        }
        return true;
    }

    /** 上传队列已冻结后再移交，避免把退出快照作为旧主任期的普通实时修改发给中心。 */
    void drainFrozenSnapshots(BiConsumer<ChunkKey, CompoundTag> retain) {
        synchronized (lock) {
            if (!exitFrozen || !barriers.isEmpty() || shutdown || retired) {
                throw new IllegalStateException("退出清单尚未独占剩余区块");
            }
            finalSnapshots.forEach(retain);
            finalSnapshots.clear();
        }
    }

    /** 显式冻结入口；只有没有在途屏障时才允许，主要供生命周期防御性调用。 */
    public void freezeForExit() {
        CompletableFuture<Void> quiescent;
        synchronized (lock) {
            if (!barriers.isEmpty()) {
                throw new IllegalStateException("仍有区块预卸载未确认，不能冻结退出清单");
            }
            exitPreparing = true;
            freezeRequested = true;
            exitFrozen = true;
            quiescent = quiescentFuture;
            quiescentFuture = null;
        }
        if (quiescent != null) {
            quiescent.complete(null);
        }
    }

    /**
     * 仅由已永久停止网络写入的本地隔离停服路径调用。中心无法再确认 release，
     * 但原版停服仍需解除 holder 的卸载依赖。先把预卸载最后一帧交给本地退出包，
     * 再摘除屏障；不调用 uploadForgetter，迟到的旧 ACK 也不能清掉本地副本。
     */
    void sealForLocalExit(BiConsumer<ChunkKey, CompoundTag> retain) {
        Map<ChunkKey, CompletableFuture<Void>> active;
        CompletableFuture<Void> quiescent;
        synchronized (lock) {
            exitPreparing = freezeRequested = exitFrozen = true;
            finalSnapshots.forEach(retain);
            finalSnapshots.clear();
            localRetryCounts.clear();
            active = new HashMap<>(barriers);
            barriers.clear();
            quiescent = quiescentFuture;
            quiescentFuture = null;
        }
        if (quiescent != null) quiescent.complete(null);
        active.values().forEach(barrier -> barrier.complete(null));
    }

    /** 仅在权威迁移 COMMIT 之后放行旧实例的保存依赖，不发送普通 release。 */
    public void retireAfterTransfer() {
        Map<ChunkKey, CompletableFuture<Void>> active;
        synchronized (lock) {
            // 全部区块已经交给新主，无需也无权再走普通 release；原版本地保存/移除
            // 仍需继续，故成功结束依赖。普通关服绝不能调用这个接口跳过耐久写回。
            retired = true;
            exitPreparing = true;
            freezeRequested = true;
            exitFrozen = true;
            active = new HashMap<>(barriers);
        }
        active.forEach(this::completeSuccessfully);
    }

    /** 解除运行时接管时终止本地状态；正常路径应先由退出事务完成全部屏障。 */
    public void shutdown() {
        Map<ChunkKey, CompletableFuture<Void>> active;
        CompletableFuture<Void> quiescent;
        synchronized (lock) {
            shutdown = true;
            exitFrozen = true;
            active = new HashMap<>(barriers);
            barriers.clear();
            finalSnapshots.clear();
            localRetryCounts.clear();
            quiescent = quiescentFuture;
            quiescentFuture = null;
        }
        IllegalStateException error = new IllegalStateException("预卸载服务已关停");
        active.values().forEach(future -> future.completeExceptionally(error));
        if (quiescent != null) {
            quiescent.completeExceptionally(error);
        }
    }
}
