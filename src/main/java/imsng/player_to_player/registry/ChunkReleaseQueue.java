package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;

/**
 * 一条控制连接只排一个释放任务。首帧立即投递，不为凑批额外等一个游戏刻；
 * 在它刷盘期间积累的其他帧，下次从队首连续取出。连接按对象身份隔离，重连不继承旧队列。
 * 与普通占用请求不同，释放可能带有最后一份世界状态，重试也不能直接覆盖队里的旧帧。
 */
final class ChunkReleaseQueue {
    private static final int MAX_WAITING = 128; // 正常客户端的窗口为 64，另留一轮重试。
    private static final int MAX_WAITING_BYTES = 32 * 1024 * 1024;
    private static final int BATCH_BYTES = 4 * 1024 * 1024;

    record Item(UUID group, ControlMessage message, ChunkWriteback.Release release) { }

    private static final class Lane {
        final ArrayDeque<Item> waiting = new ArrayDeque<>();
        int bytes;

        /** 调用方持有队列锁。重复操作号或相同坐标都必须在前一批回执建立后再判断。 */
        List<Item> take() {
            List<Item> batch = new ArrayList<>();
            HashSet<UUID> ids = new HashSet<>();
            HashSet<ChunkKey> keys = new HashSet<>();
            int size = 0;
            while (!waiting.isEmpty() && batch.size() < ChunkWriteback.Batched.MAX_ITEMS) {
                Item item = waiting.getFirst();
                var release = item.release();
                int length = release.payload().length;
                // 单帧可能超过合批预算，仍单独交给协议及 NBT 上限检查，避免队首永久卡住。
                if (!batch.isEmpty() && (length + size > BATCH_BYTES || !batch.get(0).group().equals(item.group()))) break;
                if (!ids.add(release.id()) || !keys.add(release.key())) break;
                batch.add(waiting.removeFirst());
                size += length;
                bytes -= length;
            }
            return batch;
        }
    }

    private final Map<ControlConnection, Lane> lanes = new IdentityHashMap<>();
    private final Executor io;
    private final BiConsumer<ControlConnection, List<Item>> process;
    private final BiConsumer<ControlConnection, Item> rejected;

    ChunkReleaseQueue(Executor io, BiConsumer<ControlConnection, List<Item>> process,
                      BiConsumer<ControlConnection, Item> rejected) {
        this.io = io;
        this.process = process;
        this.rejected = rejected;
    }

    /** 已在入队前登记在途计数。拒绝、调度失败和正常处理三条路径各自只结算一次。 */
    void submit(ControlConnection connection, Item item) {
        Lane lane;
        boolean busy;
        synchronized (lanes) {
            lane = lanes.get(connection);
            boolean schedule = lane == null;
            int length = item.release().payload().length;
            if (schedule) lane = new Lane();
            busy = lane.waiting.size() >= MAX_WAITING || length > MAX_WAITING_BYTES - lane.bytes;
            if (!busy) {
                lane.waiting.addLast(item);
                lane.bytes += length;
                if (!schedule) return;
                lanes.put(connection, lane);
            }
        }
        if (busy) rejected.accept(connection, item);
        else schedule(connection, lane);
    }

    private void schedule(ControlConnection connection, Lane lane) {
        try {
            io.execute(() -> drain(connection, lane));
        } catch (RejectedExecutionException stopped) {
            // 投递到执行器期间其他请求仍可入队，要为本次投递负责的所有请求撤销计数。
            synchronized (lanes) {
                lanes.remove(connection);
            }
            lane.waiting.forEach(item -> rejected.accept(connection, item));
        }
    }

    private void drain(ControlConnection connection, Lane lane) {
        List<Item> items;
        synchronized (lanes) {
            items = lane.take();
        }
        try {
            process.accept(connection, items);
        } finally {
            boolean more;
            synchronized (lanes) {
                more = !lane.waiting.isEmpty();
                if (!more) lanes.remove(connection);
            }
            // 每一批都交回 IO 池，避免单个远距离移动的角色持续占据一个工作线程。
            if (more) schedule(connection, lane);
        }
    }
}
