package imsng.player_to_player.group;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 将快照采集限制在有界主线程任务内。正常模拟每次只取一批，冻结时可让采集领先发送一批。
 * 迭代器与采集函数只在传入的主线程执行器中访问。
 * 时间预算是软上限：单条原版序列化不可中断，但下一条开始前必须重新检查预算。
 */
final class SnapshotBatchCollector<K, V> {
    private final Iterator<K> keys;
    private final Executor mainExecutor;
    private final Function<K, V> capture;
    private final int maximumItems;
    private final long budgetNanos;
    private final LongSupplier nanoClock;
    private final java.util.function.ToLongFunction<V> weight;
    private final long maximumBytes;

    SnapshotBatchCollector(Iterator<K> keys, Executor mainExecutor, Function<K, V> capture,
                           int maximumItems, long budgetNanos, LongSupplier nanoClock) {
        this(keys, mainExecutor, capture, maximumItems, budgetNanos, nanoClock, ignored -> 0L, Long.MAX_VALUE);
    }

    SnapshotBatchCollector(Iterator<K> keys, Executor mainExecutor, Function<K, V> capture,
                           int maximumItems, long budgetNanos, LongSupplier nanoClock,
                           java.util.function.ToLongFunction<V> weight, long maximumBytes) {
        this.weight = weight;
        this.maximumBytes = maximumBytes;
        if (maximumItems < 1 || budgetNanos < 1 || maximumBytes < 1) {
            throw new IllegalArgumentException("快照批量数与主线程时间预算必须为正数");
        }
        this.keys = keys;
        this.mainExecutor = mainExecutor;
        this.capture = capture;
        this.maximumItems = maximumItems;
        this.budgetNanos = budgetNanos;
        this.nanoClock = nanoClock;
    }

    CompletableFuture<Batch<K, V>> next() {
        long submitted = nanoClock.getAsLong();
        CompletableFuture<Batch<K, V>> result = new CompletableFuture<>();
        mainExecutor.execute(() -> {
            // 超时后尚在排队的旧任务不应再读取世界。
            if (result.isCancelled()) {
                return;
            }
            long started = nanoClock.getAsLong();
            List<Map.Entry<K, V>> values = new ArrayList<>();
            int visited = 0;
            long bytes = 0;
            try {
                while (keys.hasNext() && visited < maximumItems && bytes < maximumBytes && !result.isCancelled()
                        && (visited == 0 || nanoClock.getAsLong() - started < budgetNanos)) {
                    K key = keys.next();
                    V value = capture.apply(key);
                    visited++;
                    if (value != null) {
                        values.add(Map.entry(key, value));
                        bytes = Math.addExact(bytes, Math.max(0, weight.applyAsLong(value)));
                    }
                }
                result.complete(new Batch<>(List.copyOf(values), visited, !keys.hasNext(),
                        started - submitted, nanoClock.getAsLong() - started, bytes));
            } catch (Exception error) {
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    @FunctionalInterface
    interface Sender<K, V> { void send(Batch<K, V> batch) throws Exception; }

    /** 按原顺序发送，只允许一个超前任务。超大的一列独占发送窗口，取消或失败后停止访问世界。 */
    void pipeline(long timeoutMillis, Sender<K, V> sender) throws Exception {
        CompletableFuture<Batch<K, V>> pending = next();
        try {
            while (true) {
                var batch = pending.get(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
                pending = !batch.finished() && batch.bytes() < maximumBytes ? next() : null;
                sender.send(batch);
                if (batch.finished()) return;
                if (pending == null) pending = next();
            }
        } finally {
            if (pending != null) pending.cancel(false);
        }
    }

    record Batch<K, V>(List<Map.Entry<K, V>> values, int visited, boolean finished,
                       long queueNanos, long captureNanos, long bytes) {
    }
}
