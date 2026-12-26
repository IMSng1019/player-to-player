package imsng.player_to_player.server;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * 同一主端只有一条实时区块上行流，单块和批次共用。前一次请求在中心排队超时后，
 * 新版可能已经抵达；仅用 WAL 写锁无法保证 IO 池按接收顺序执行。每条连接只向池中
 * 提交队首，不占线程等待前一任务。不同主端之间仍然可以并行解码。
 */
final class ChunkUploadQueue {
    // 正常一次只发一帧。只为少数超时重试留余量，避免慢盘时把大量二进制帧留在内存。
    private static final int LIMIT = 4;
    private final Map<Object, ArrayDeque<Runnable>> queues = new HashMap<>();
    private final Executor executor;

    ChunkUploadQueue(Executor executor) {
        this.executor = executor;
    }

    boolean submit(Object connection, Runnable task) {
        synchronized (queues) {
            var queue = queues.computeIfAbsent(connection, unused -> new ArrayDeque<>());
            if (queue.size() >= LIMIT) return false;
            queue.addLast(task);
            if (queue.size() > 1) return true;
        }
        schedule(connection, task);
        return true;
    }

    private void schedule(Object connection, Runnable task) {
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } finally {
                    Runnable next;
                    synchronized (queues) {
                        var queue = queues.get(connection);
                        queue.removeFirst();
                        next = queue.peekFirst();
                        if (next == null) queues.remove(connection);
                    }
                    if (next != null) schedule(connection, next);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            // 统一 IO 池只在进程关闭时拒绝投递，不能保留已关闭会话的引用。
            synchronized (queues) { queues.remove(connection); }
            throw stopped;
        }
    }
}
