package imsng.player_to_player.server;

import java.util.UUID;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;

/**
 * 每次成员归属各有一份玩家上行顺序表，交接时与原成员记录一起撤销。
 * <p>客户端超时不代表服务端IO任务被取消。只有记录已经耐久写入的最高序号，
 * 才能阻止较早排队的上传在最终快照ACK后覆盖新状态。连接采用弱引用键：旧连接
 * 的所有排队任务释放引用后，这份去重状态可回收；新控制连接拥有独立序号空间。</p>
 */
final class PlayerUploadOrder {
    // 中心分配给本次成员归属的日志起点。相同 UUID 的旧主留下的历史地形不能充当新落点。
    final long joinedEpoch;

    PlayerUploadOrder() { this(0); }
    PlayerUploadOrder(long joinedEpoch) { this.joinedEpoch = joinedEpoch; }

    private static final class Confirmed {
        long sequence;
        String digest;
    }

    private final Map<Object, Map<UUID, Confirmed>> connections = new WeakHashMap<>();
    // 每份顺序表只随一个玩家的本次组归属存活。异常接管须确认磁盘上的玩家文件
    // 确实来自本次任期；老存档文件存在或 PLAYER_POS_UPDATE 到达均不足以证明这一点。
    private volatile String lastDurableDigest;

    /** 只在组锁内、复合 WAL 和所有关联玩家文件均已提交后发布给失联接管检查。 */
    void confirmFrame(String digest) {
        lastDurableDigest = java.util.Objects.requireNonNull(digest);
    }

    boolean confirmed(String digest) {
        return digest != null && digest.equals(lastDurableDigest);
    }

    /** 生产调用必须已经持有PlayerDataFileStore的玩家写锁，避免不同主客户端并发替换文件。 */
    boolean write(Object connection, UUID playerId, long sequence, String digest,
                  BooleanSupplier authorized, BooleanSupplier writer) {
        if (connection == null || playerId == null || sequence <= 0 || digest == null
                || authorized == null || writer == null) return false;
        Confirmed latest;
        synchronized (connections) {
            latest = connections.computeIfAbsent(connection, ignored -> new HashMap<>())
                    .computeIfAbsent(playerId, ignored -> new Confirmed());
        }
        synchronized (latest) {
            // 连幂等重试也必须重新核验：旧主降为副客户端后不得继续上传“自己”的旧NBT。
            if (!authorized.getAsBoolean()) return false;
            if (sequence < latest.sequence) return true; // 已被更新且耐久的同连接快照覆盖，无需再写。
            if (sequence == latest.sequence) return digest.equals(latest.digest);
            if (!writer.getAsBoolean()) return false; // 写盘失败不消耗序号，允许同帧可靠重试。
            latest.sequence = sequence;
            latest.digest = digest;
            lastDurableDigest = digest;
            return true;
        }
    }

    static boolean isAuthorized(GroupTable groups, UUID peer, UUID playerId) {
        if (groups == null || peer == null || playerId == null) return false;
        // 上行只由正在运行权威集成服的主客户端产生；本人身份不等于当前世界写权限。
        return groups.playerUploads(peer, playerId) != null;
    }
}
