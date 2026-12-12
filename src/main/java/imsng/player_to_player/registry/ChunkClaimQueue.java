package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 只跟踪已入队、尚未拿到会话写锁的区块申请。不依赖客户端报送的编号或本地时钟。
 * 同一连接同一坐标只有一次逻辑申请，重试替换旧排队项。不同连接即使组号相同也须隔离，
 * 否则断线旧连接的残余帧可挤掉新连接的申请。会话是否仍有写权另由 SessionGuard 检查。
 */
final class ChunkClaimQueue {
    private record Slot(ControlConnection connection, ChunkKey key) { }

    private final ConcurrentHashMap<Slot, Attempt> queued = new ConcurrentHashMap<>();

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
