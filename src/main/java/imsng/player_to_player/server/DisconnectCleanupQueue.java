package imsng.player_to_player.server;

import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 每个中心服只有一个异常断线清理线程。刷写覆盖整个世界，同一批已冻结的组可共用一次
 * 刷写；每组仍分别写入耐久释放日志，成功后才允许重进。独立于可能等待清理的 IO 和
 * EXIT_BEGIN 线程池，避免重连洪峰时没有线程执行释放。
 */
final class DisconnectCleanupQueue implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/server");
    private static final Runnable NO_CLEANUP = () -> { };
    private static final long EXIT_RECONNECT_MILLIS = 1_200L;
    private record Job(UUID peer, Set<UUID> members, CompletableFuture<Void> done, PrimaryRecovery.Plan plan) { }

    private final ChunkRegistry registry;
    private final GroupTable groups;
    private final DisconnectCleanupBarrier barriers;
    private final Runnable flush;
    private final PrimaryRecovery recovery;
    private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(
            1, ThreadPools.namedFactory("p2p-disconnect"));
    private final List<Job> waiting = new ArrayList<>();

    DisconnectCleanupQueue(ChunkRegistry registry, GroupTable groups,
                           DisconnectCleanupBarrier barriers, Runnable flush) {
        this(registry, groups, barriers, flush, null);
    }

    DisconnectCleanupQueue(ChunkRegistry registry, GroupTable groups,
                           DisconnectCleanupBarrier barriers, Runnable flush, PrimaryRecovery recovery) {
        this.registry = registry;
        this.groups = groups;
        this.barriers = barriers;
        this.flush = flush;
        this.recovery = recovery;
    }

    /**
     * 仅在摘除旧 HELLO 的临界区内调用，返回值在锁外中止合并之后执行。
     * 重连只完成握手又掉线时，原任务仍对该 UUID 负责。副端或未分组连接没有独立的
     * 区块写权，检查与摘成员必须在同一组表事务内，避免恰好被选为主端后误删全组。
     */
    Runnable prepare(UUID peer) {
        if (barriers.hasPending(peer)) return NO_CLEANUP;
        boolean primary = groups.withMutationLock(() -> {
            if (peer.equals(groups.primaryOf(peer))) return true;
            groups.removeClient(peer);
            return false;
        });
        if (!primary) return NO_CLEANUP;

        // 注册表锁必须在组表锁之外获取，与 merge/split 提交的锁顺序一致。
        registry.freezeForDisconnect(peer);
        Set<UUID> members = groups.membersOf(peer);
        Job job = new Job(peer, members.contains(peer) ? members : Set.of(peer), new CompletableFuture<>(), null);
        barriers.publish(peer, job.done());
        if (recovery == null || job.members().size() < 2) return () -> enqueue(job);
        var decision = barriers.openExitWindow(peer, job.members());
        // 自动接替前给仍在运行的原计算进程一次交付最终包的机会。只在异常断主时启用，
        // 不阻塞主线程、Netty 或其他组清理。正常 EXIT_BEGIN 到达时立即结束等待。
        return () -> decision.completeOnTimeout(false, EXIT_RECONNECT_MILLIS, TimeUnit.MILLISECONDS).thenAccept(retained -> {
            if (retained) {
                // 仍处于 freezeForDisconnect，所有权和原组不变。BEGIN 接下来必须进入原有
                // 的持久保护、成员应答、最终提交和选主流程，不能提前向旧主发放写权限。
                job.done().complete(null);
                LOGGER.info("[P2P-DIAG] event=recovery_exit_takeover group={} members={}", peer, job.members().size());
                return;
            }
            prepareRecovery(job);
        });
    }

    private void prepareRecovery(Job job) {
        try {
            recovery.prepare(job.peer(), job.members()).whenComplete((plan, error) -> {
                if (error != null) LOGGER.warn("断主准备失败，保留正常断连恢复流程", error);
                enqueue(plan == null ? job : new Job(job.peer(), job.members(), job.done(), plan));
            });
        } catch (RuntimeException failed) {
            LOGGER.warn("无法投递断主准备，改走正常断连恢复流程", failed);
            enqueue(job);
        }
    }

    private synchronized void enqueue(Job job) {
        if (worker.isShutdown()) {
            job.done().completeExceptionally(new IllegalStateException("服务端正在停止"));
            return;
        }
        waiting.add(job);
        if (waiting.size() == 1) worker.execute(this::drain);
    }

    private void drain() {
        List<Job> batch;
        synchronized (this) {
            // 必须先截取批次再开始刷盘。后到的冻结可能还有新写入，只能放入下一批。
            batch = List.copyOf(waiting);
            waiting.clear();
        }
        try {
            flush.run();
        } catch (RuntimeException failure) {
            LOGGER.warn("断连清理刷盘失败，保留 {} 个组的冻结并重试", batch.size(), failure);
            batch.forEach(this::retry);
            return;
        }
        for (Job job : batch) {
            try {
                if (job.plan() != null && recovery.commit(job.plan())) {
                    job.done().complete(null);
                    continue;
                }
                int released = registry.releaseAllDurably(job.peer(), job.members(), groups);
                job.done().complete(null);
                LOGGER.info("客户端断开清理完成: {}，耐久释放 {} 个区块", job.peer(), released);
            } catch (RuntimeException failure) {
                LOGGER.warn("客户端 {} 断连清理失败，保持冻结并重试", job.peer(), failure);
                retry(job);
            }
        }
    }

    /** 失败组独立延时，不占用线程睡眠，也不拖住同批其余组的重进。 */
    private synchronized void retry(Job job) {
        if (worker.isShutdown()) {
            job.done().completeExceptionally(new IllegalStateException("服务端正在停止"));
        } else {
            worker.schedule(() -> enqueue(job), 1, TimeUnit.SECONDS);
        }
    }

    /** 先停止重试，再等已开始的耐久写结束，避免旧世界任务越过注册表最终检查点。 */
    @Override
    public void close() {
        synchronized (this) {
            worker.shutdown();
        }
        boolean interrupted = false;
        while (!worker.isTerminated()) {
            try {
                worker.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
