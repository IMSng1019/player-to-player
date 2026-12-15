package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * 按实际控制连接合并积压，绝不凭 UUID 把新旧连接放进同一批。没有积压时立即调度，
 * 每次最多处理 32 个坐标再回到 IO 队尾，让写回、登录和其他组有机会继续执行。
 * 队列锁只用于维护顺序与去重。会话、注册表、磁盘和网络均在放锁后访问。
 */
final class ChunkClaimQueue<T> {
    private static final int BATCH_SIZE = 32;
    private static final int MAX_BURST = 3;
    private final Map<ControlConnection, Lane<T>> lanes = new IdentityHashMap<>();
    private final Executor io;
    private final BiConsumer<ControlConnection, List<Attempt<T>>> process;
    private final BiConsumer<ControlConnection, T> superseded;

    ChunkClaimQueue(Executor io, BiConsumer<ControlConnection, List<Attempt<T>>> process,
                    BiConsumer<ControlConnection, T> superseded) {
        this.io = io;
        this.process = process;
        this.superseded = superseded;
    }

    /** 取批不等于获得写权。等待会话锁时到达的重试仍可以使旧代失效。 */
    static final class Attempt<T> {
        private final ChunkKey key;
        private final T value;
        private final AtomicBoolean current = new AtomicBoolean(true);
        private boolean running; // 只在 lanes 锁下读写

        Attempt(ChunkKey key, T value) {
            this.key = key;
            this.value = value;
        }

        ChunkKey key() { return key; }
        T value() { return value; }
        boolean dequeue() { return current.getAndSet(false); }
    }

    /** 只在带方向提示的排队位置之间交换顺序，无提示的登录请求保留原位置。 */
    private static final class Lane<T> {
        final Map<ChunkKey, Attempt<T>> latest = new HashMap<>();
        final ArrayDeque<Boolean> hinted = new ArrayDeque<>();
        final ArrayDeque<ChunkKey> neutral = new ArrayDeque<>();
        final ArrayDeque<ChunkKey> forward = new ArrayDeque<>();
        final ArrayDeque<ChunkKey> normal = new ArrayDeque<>();
        int burst;

        void add(ChunkKey key, Boolean direction) {
            hinted.addLast(direction != null);
            if (direction == null) neutral.addLast(key);
            else (direction ? forward : normal).addLast(key);
        }

        ChunkKey take() {
            if (!hinted.removeFirst()) return neutral.removeFirst();
            if (!forward.isEmpty() && (normal.isEmpty() || burst < MAX_BURST)) {
                if (!normal.isEmpty()) burst++;
                return forward.removeFirst();
            }
            burst = 0;
            return normal.removeFirst();
        }
    }

    void submit(ControlConnection connection, ChunkKey key, Boolean forward, T value) {
        boolean schedule;
        Lane<T> lane;
        Attempt<T> previous;
        boolean replaceWaiting;
        synchronized (lanes) {
            schedule = !lanes.containsKey(connection);
            lane = lanes.computeIfAbsent(connection, ignored -> new Lane<>());
            previous = lane.latest.put(key, new Attempt<>(key, value));
            // 尚未出队则复用原排队位置。已取入批次的旧帧由原任务应答，不能重复发送。
            if (previous != null) previous.dequeue();
            replaceWaiting = previous != null && !previous.running;
            if (!replaceWaiting) lane.add(key, forward);
        }
        if (replaceWaiting) superseded.accept(connection, previous.value);
        if (schedule) schedule(connection, lane);
    }

    private void schedule(ControlConnection connection, Lane<T> lane) {
        try {
            io.execute(() -> drain(connection, lane));
        } catch (RejectedExecutionException rejected) {
            // 线程池关闭时连同调度期间到达的请求一起摘除，后续重试可重新建立队列。
            synchronized (lanes) {
                lanes.remove(connection, lane);
            }
            for (var abandoned : lane.latest.values()) superseded.accept(connection, abandoned.value);
        }
    }

    private void drain(ControlConnection connection, Lane<T> lane) {
        List<Attempt<T>> batch = new ArrayList<>(BATCH_SIZE);
        synchronized (lanes) {
            while (!lane.hinted.isEmpty() && batch.size() < BATCH_SIZE) {
                Attempt<T> attempt = lane.latest.get(lane.take());
                attempt.running = true;
                batch.add(attempt);
            }
        }
        try {
            process.accept(connection, batch);
        } finally {
            boolean more;
            synchronized (lanes) {
                for (var attempt : batch) {
                    attempt.dequeue();
                    lane.latest.remove(attempt.key, attempt);
                }
                more = !lane.hinted.isEmpty();
                if (!more) lanes.remove(connection);
            }
            if (more) schedule(connection, lane);
        }
    }
}
