package imsng.player_to_player.runtime;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 一次性退休屏障。中心提交、计算端确认撤销写权、其他组员排空以后，渲染端清理和原版停服
 * 可以同时进行。两者都完成以前不能释放会话、目录锁或开始下一次接管。
 */
final class RetirementFence {
    private UUID confirmed;
    private CompletableFuture<Void> completion;
    private final long timeoutMillis;

    RetirementFence() {
        // 与中心在发出排空许可后等待全员落地的时间一致。只约束已交权旧服的界面等待，
        // 不能把等待超时当作原版已保存，也不能让尚未收到提交决定的旧主解冻。
        this(TimeUnit.SECONDS.toMillis(60));
    }

    RetirementFence(long timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
    }

    synchronized boolean failed(UUID transaction) {
        return confirmed != null && confirmed.equals(transaction)
                && completion != null && completion.isCompletedExceptionally();
    }

    synchronized void confirm(UUID transaction) {
        if (confirmed != null && !confirmed.equals(transaction))
            throw new IllegalStateException("同一计算进程不能接受另一笔退休事务");
        confirmed = Objects.requireNonNull(transaction);
    }

    CompletableFuture<Void> stop(UUID transaction, Supplier<CompletableFuture<Void>> disconnect,
                                 Supplier<CompletableFuture<Void>> stopWorker) {
        CompletableFuture<Void> result;
        synchronized (this) {
            if (confirmed == null || !confirmed.equals(transaction))
                throw new IllegalStateException("本次合并尚未撤销原写权");
            if (completion != null) return completion;
            result = completion = new CompletableFuture<>();
        }
        // 不持锁投递渲染任务。即使渲染器已被用户关闭，已经退休的计算端也必须停服。
        CompletableFuture.allOf(start(disconnect), start(stopWorker)).whenComplete((nothing, error) -> {
            if (error != null) result.completeExceptionally(error);
            else result.complete(null);
        });
        return result.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * 正式停服和旧渲染器清场以后，用户接入另一台主机无需等待本机 JVM 销毁。
     * 本地目录仍受两项资源屏障保护，任一清理失败都不能被后续预热覆盖。
     */
    synchronized CompletableFuture<Void> directoryFence(UUID transaction, CompletableFuture<Void> previous,
                                                        CompletableFuture<Void> processClosed) {
        if (!Objects.equals(confirmed, transaction) || completion == null || !completion.isDone()
                || completion.isCompletedExceptionally())
            throw new IllegalStateException("本次交接尚未完成渲染清理与原版停服");
        return CompletableFuture.allOf(previous, processClosed);
    }

    private static CompletableFuture<Void> start(Supplier<CompletableFuture<Void>> operation) {
        try { return Objects.requireNonNull(operation.get()); }
        catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }
}
