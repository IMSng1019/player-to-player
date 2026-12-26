package imsng.player_to_player.group;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * 世界线程的待发布队列。正在确认的帧与确认期间新产生的数据分开，后者只能跟随下一帧。
 * 网络线程只完成 future，不向游戏写包，不访问玩家对象。交接线程只能等待只读的尾部屏障。
 */
final class TickOutbox {
    private final int capacity;
    private final List<Runnable> next = new ArrayList<>();
    private final java.util.ArrayDeque<Runnable> inputs = new java.util.ArrayDeque<>();
    private List<Runnable> staged = List.of();
    private volatile CompletableFuture<Void> pending;
    // 只供失去父进程后的本机留档使用。这个信号既不完成 pending，也不放行任何普通上传。
    private final CompletableFuture<Void> isolated = new CompletableFuture<>();
    private boolean sending, closed;

    TickOutbox(int capacity) { this.capacity = capacity; }

    boolean enqueue(Runnable action) {
        if (sending) return false;
        if (closed) return true;
        if (staged.size() + next.size() >= capacity) throw new IllegalStateException("等待持久化的变更通知过多");
        next.add(action);
        return true;
    }

    void seal(CompletableFuture<Void> commit) {
        if (pending != null || closed) throw new IllegalStateException("上一帧未完成或实例已关闭");
        staged = List.copyOf(next);
        next.clear();
        pending = Objects.requireNonNull(commit);
    }

    /** 返回 false 表示下一次世界演算必须暂缓，不阻塞控制线程和原版区块等待队列。 */
    boolean poll() {
        if (closed || isolated.isDone()) return false;
        var future = pending;
        if (future == null) return true;
        if (!future.isDone()) return false;
        future.getNow(null);
        sending = true;
        try { staged.forEach(Runnable::run); }
        finally {
            sending = false;
            staged = List.of();
            pending = null;
        }
        return true;
    }

    CompletableFuture<Void> drained() {
        var last = pending;
        return last == null ? CompletableFuture.completedFuture(null) : last;
    }

    /**
     * 本地隔离时没有可等待的网络结果。先失败再隔离与先隔离再断联都不能中断本机备份。
     * 普通转移或预卸载必须始终使用 drained()，绝不消费该信号。
     */
    CompletableFuture<Void> exitReady() {
        if (isolated.isDone()) return CompletableFuture.completedFuture(null);
        return CompletableFuture.anyOf(isolated, drained()).thenApply(ignored -> null);
    }

    void isolate() { isolated.complete(null); }

    /** 跨服准备时恰逢成员退出，中心在写盘前拒绝整帧。保留待发布通知，重采剩余成员。 */
    void retry() {
        if (pending == null || !pending.isCompletedExceptionally() || closed)
            throw new IllegalStateException("只有明确拒绝的帧可以重新采集");
        next.addAll(0, staged);
        staged = List.of();
        pending = null;
    }

    static final class InputOverflow extends IllegalStateException {
        InputOverflow() { super("等待持久化的输入过多"); }
    }

    void input(Runnable action) { input(action, false); }

    void input(Runnable action, boolean held) {
        if (closed) return;
        if (pending == null && inputs.isEmpty() && !held) {
            action.run();
            return;
        }
        if (inputs.size() >= capacity) throw new InputOverflow();
        inputs.addLast(action);
    }

    void releaseInputs() {
        if (closed || pending != null) return;
        int count = inputs.size();
        while (count-- > 0 && !inputs.isEmpty()) inputs.removeFirst().run();
    }

    void close() {
        closed = true;
        inputs.clear();
        staged = List.of();
        next.clear();
    }
}
