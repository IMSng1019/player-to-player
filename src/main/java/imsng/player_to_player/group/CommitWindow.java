package imsng.player_to_player.group;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * 使用原版 managedBlock 的轮询点，给刚错过 50 ms 边界的回执一次短暂宽限。
 * 轮询期间原版仍能处理控制和区块任务。不主动等待 future，不改变原版时间基准，
 * 到期后照常交给下一轮 START_SERVER_TICK 检查真实结果。未确认绝不放行演算。
 */
final class CommitWindow implements BooleanSupplier {
    private static final long LIMIT_NANOS = 25_000_000L;
    private final BooleanSupplier elapsed, stopping;
    private final CompletableFuture<Void> pending;
    private final LongSupplier clock;
    private boolean entered;
    private long start;

    CommitWindow(BooleanSupplier elapsed, CompletableFuture<Void> pending, BooleanSupplier stopping,
                 LongSupplier clock) {
        this.elapsed = elapsed;
        this.pending = pending;
        this.stopping = stopping;
        this.clock = clock;
    }

    @Override public boolean getAsBoolean() {
        if (!elapsed.getAsBoolean()) return false;
        if (pending.isDone() || stopping.getAsBoolean()) return true;
        long now = clock.getAsLong();
        if (!entered) {
            entered = true;
            start = now;
        }
        return now - start >= LIMIT_NANOS;
    }
}
