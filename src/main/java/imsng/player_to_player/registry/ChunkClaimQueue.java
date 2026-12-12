package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 只跟踪已入队、尚未拿到会话写锁的区块申请。不依赖客户端报送的编号或本地时钟。
 * 同一连接同一坐标只有一次逻辑申请，重试替换旧排队项。不同连接即使组号相同也须隔离，
 * 否则断线旧连接的残余帧可挤掉新连接的申请。会话是否仍有写权另由 SessionGuard 检查。
 */
final class ChunkClaimQueue {
    private record Slot(ControlConnection connection, ChunkKey key) { }

    private final ConcurrentHashMap<Slot, Attempt> queued = new ConcurrentHashMap<>();
    private final Map<ControlConnection, Lane> moving = new IdentityHashMap<>();

    /** 前方有连续新请求时，普通请求也至少拿到每四次中的一次。各方向内部保持先到先取。 */
    private static final class Lane {
        private static final int MAX_BURST = 3;
        final ArrayDeque<Runnable> forward = new ArrayDeque<>();
        final ArrayDeque<Runnable> normal = new ArrayDeque<>();
        int burst;

        Runnable take() {
            if (!forward.isEmpty() && (normal.isEmpty() || burst < MAX_BURST)) {
                if (!normal.isEmpty()) burst++;
                return forward.removeFirst();
            }
            burst = 0;
            return normal.removeFirst();
        }

        boolean empty() {
            return forward.isEmpty() && normal.isEmpty();
        }
    }

    /**
     * 每个申请仍只向固定 IO 池投递一个任务。只在带方向提示的同连接申请之间交换执行位置，
     * 不挤占其他组、卸载、写回、登录等任务的排队位置。没有积压时不等待凑批，旧客户端、
     * 无活动预测、登录和无关区域仍直接提交。提示不能改变会话校验、去重代次或占用判断。
     */
    void execute(ControlConnection connection, Boolean forward, Executor io, Runnable task) {
        if (forward == null) {
            io.execute(task);
            return;
        }
        synchronized (moving) {
            Lane lane = moving.computeIfAbsent(connection, ignored -> new Lane());
            ArrayDeque<Runnable> tasks = forward ? lane.forward : lane.normal;
            tasks.addLast(task);
            try {
                // 生产环境 io 为异步固定线程池。先提交再放开短锁，拒绝时可安全撤回本项；
                // 实际会话锁、磁盘和应答均在 take 返回后执行，不占用队列锁。
                io.execute(() -> take(connection).run());
            } catch (RuntimeException rejected) {
                tasks.removeLast();
                if (lane.empty()) moving.remove(connection);
                throw rejected;
            }
        }
    }

    private Runnable take(ControlConnection connection) {
        synchronized (moving) {
            Lane lane = moving.get(connection);
            Runnable task = lane.take();
            if (lane.empty()) moving.remove(connection);
            return task;
        }
    }

    Attempt enqueue(ControlConnection connection, ChunkKey key) {
        Attempt attempt = new Attempt(new Slot(connection, key));
        queued.put(attempt.slot, attempt);
        return attempt;
    }

    /** 使用对象身份做条件摘除。旧请求的 finally 和线程池拒绝路径都不会删掉新请求。 */
    final class Attempt {
        private final Slot slot;

        private Attempt(Slot slot) {
            this.slot = slot;
        }

        boolean dequeue() {
            return queued.remove(slot, this);
        }
    }
}
