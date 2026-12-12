package imsng.player_to_player.server;

import imsng.player_to_player.group.PlayerStateNbt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** 服务端玩家 NBT 的统一校验与原子写入实现。 */
public final class PlayerDataFileStore {

    private static final Logger LOGGER =
            LoggerFactory.getLogger("player_to_player/player-data");

    /** 固定条带锁避免每玩家锁对象永久增长；同一 UUID 始终落到同一条带。 */
    private static final Object[] WRITE_LOCKS = new Object[256];

    static {
        java.util.Arrays.setAll(WRITE_LOCKS, ignored -> new Object());
    }

    // 复合检查点已提交而 .dat 尚未全部刷盘时，普通写入不能抢跑；否则重启回放会回滚新背包。
    // 这里保留短生命周期的文件路径和事务号，不在持有玩家锁时等待 WAL 或网络。
    private static final java.util.concurrent.ConcurrentMap<Path, UUID> RESERVED =
            new java.util.concurrent.ConcurrentHashMap<>();

    static boolean reserve(Path file, UUID transaction) {
        UUID holder = RESERVED.putIfAbsent(file.toAbsolutePath().normalize(), transaction);
        return holder == null || holder.equals(transaction);
    }

    static void release(Path file, UUID transaction) {
        RESERVED.remove(file.toAbsolutePath().normalize(), transaction);
    }

    static boolean pending(Path file) {
        return RESERVED.containsKey(file.toAbsolutePath().normalize());
    }

    static boolean writeCheckpoint(Path dir, UUID id, byte[] bytes, UUID transaction) {
        return withPlayerWriteLock(id, () -> transaction.equals(RESERVED.get(
                dir.resolve(id + ".dat").toAbsolutePath().normalize()))
                && writeLocked(dir, id, bytes));
    }

    private PlayerDataFileStore() {
    }

    /**
     * 验证 gzip 玩家 NBT 后写入 {@code <playerId>.dat}。任何失败都保持现有文件不变。
     */
    public static boolean write(Path dataDir, UUID playerId, byte[] gzipNbt) {
        return writeIfAllowed(dataDir, playerId, gzipNbt, () -> true);
    }

    /**
     * 上行序号判定和实际替换必须使用与退出最终写入相同的玩家锁。
     * 调用方先进入控制连接/退出屏障，再取得此锁，保持既有锁顺序，不能反向等待会话锁。
     */
    static boolean withPlayerWriteLock(UUID playerId, BooleanSupplier action) {
        if (playerId == null || action == null) return false;
        synchronized (WRITE_LOCKS[(playerId.hashCode() & Integer.MAX_VALUE) % WRITE_LOCKS.length]) {
            return action.getAsBoolean();
        }
    }

    /**
     * 按玩家串行执行“退出屏障检查 + 原子耐久替换”。检查与写入在同一锁内，
     * 保证退出最终写入之后排队的旧实时任务会重新看到屏障并被拒绝。
     */
    public static boolean writeIfAllowed(Path dataDir, UUID playerId, byte[] gzipNbt,
                                         BooleanSupplier allowed) {
        if (dataDir == null || playerId == null || gzipNbt == null || gzipNbt.length == 0) {
            return false;
        }
        Object lock = WRITE_LOCKS[(playerId.hashCode() & Integer.MAX_VALUE)
                % WRITE_LOCKS.length];
        synchronized (lock) {
            if (pending(dataDir.resolve(playerId + ".dat")) || allowed == null || !allowed.getAsBoolean()) {
                return false;
            }
            return writeLocked(dataDir, playerId, gzipNbt);
        }
    }

    private static boolean writeLocked(Path dataDir, UUID playerId, byte[] gzipNbt) {
        Path tmp = dataDir.resolve(playerId + ".dat.p2p-tmp");
        Path target = dataDir.resolve(playerId + ".dat");
        try {
            // 必须先完成解压限额及玩家字段校验；失败时不能触碰已有玩家存档。
            // 上传内容本身已是原版玩家文件使用的 gzip NBT，校验通过后直接复用原字节，
            // 避免每秒把同一份玩家状态重新压缩。以下锁、刷盘与替换顺序仍为原有耐久屏障。
            PlayerStateNbt.decodeValidated(gzipNbt);
            Files.createDirectories(dataDir);
            Files.deleteIfExists(tmp);
            Files.write(tmp, gzipNbt);
            force(tmp);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            force(target);
            return true;
        } catch (Exception e) {
            LOGGER.warn("玩家数据校验或写回失败: {}", playerId, e);
            return false;
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception e) {
                LOGGER.debug("玩家数据临时文件清理失败: {}", tmp, e);
            }
        }
    }

    private static void force(Path file) throws java.io.IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }
}
