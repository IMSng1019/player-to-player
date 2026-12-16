package imsng.player_to_player.env;

import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 同一世界的正式下载目录与后台差量缓存共用一把进程间锁。只持有到两目录事务完成，
 * 不进入游戏 tick，也不锁住其他世界。临时目录回收必须在恢复所有相关事务之后执行。
 */
final class WorldEnvironmentCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env");
    private final Path world;
    final Path primary;
    final Path secondary;
    final Path pendingPrimary;
    final Path pendingSecondary;

    WorldEnvironmentCache(Path folder) {
        world = folder.toAbsolutePath().normalize();
        primary = world.resolve("primary/environment");
        secondary = world.resolve("secondary/environment");
        pendingPrimary = world.resolve("pending-environment/primary");
        pendingSecondary = world.resolve("pending-environment/secondary");
    }

    @FunctionalInterface
    interface Sync {
        void run() throws IOException;
    }

    void update(BooleanSupplier stillCurrent, Sync sync) throws IOException {
        EnvironmentDirectoryTransaction.validateRoot(world);
        Files.createDirectories(world);
        try (FileChannel channel = FileChannel.open(world.resolve(".p2p-sync.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock lock = acquire(channel, stillCurrent)) {
            if (lock == null) throw new IOException("另一进程正在同步该世界，请稍后重试");
            for (Path path : List.of(primary, secondary, pendingPrimary, pendingSecondary)) {
                EnvironmentDirectoryTransaction.validateRoot(path);
            }
            EnvironmentDirectoryTransaction.recover(primary, secondary);
            EnvironmentDirectoryTransaction.recover(pendingPrimary, pendingSecondary);
            // 此前在预检线程和正式登录时均会创建空环境目录，可能恰好落在另一进程的
            // 两步重命名之间。环境目录由事务负责，数据目录只在持锁并检查路径后创建。
            for (Path role : List.of(primary, secondary)) {
                Path data = role.resolveSibling("data");
                EnvironmentDirectoryTransaction.validateRoot(data);
                Files.createDirectories(data);
            }
            // 日志写入前崩溃的暂存目录没有恢复记录。仅识别自身创建的数字后缀，不按
            // 通配符清理用户目录。备份由恢复流程独占，绝不单独按时间删除。
            long cutoff = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(24);
            for (Path dir : List.of(primary.getParent(), secondary.getParent(), pendingPrimary.getParent())) {
                removeOrphans(dir, cutoff);
            }
            sync.run();
        }
    }

    /** 本进程切服时旧下载可能还在等待最后一个请求返回，允许它先释放锁。其他 JVM 正在同步则拒绝并发改写。 */
    private static FileLock acquire(FileChannel channel, BooleanSupplier stillCurrent) throws IOException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (true) {
            EnvironmentDirectoryTransaction.requireCurrent(stillCurrent);
            try { return channel.tryLock(); }
            catch (OverlappingFileLockException busy) {
                if (System.nanoTime() >= end) throw new IOException("该世界上一轮同步还未结束，请稍后重试", busy);
                try { Thread.sleep(50); }
                catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待环境同步中断", stopped);
                }
            }
        }
    }

    private static void removeOrphans(Path dir, long cutoff) {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.list(dir)) {
            for (Path file : files.toList()) {
                if (file.getFileName().toString().matches("[.]p2p-env-stage-[0-9]{1,20}")
                        && Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
                        && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoff) {
                    EnvironmentDirectoryTransaction.deleteTree(file);
                }
            }
        } catch (IOException failure) {
            LOGGER.warn("清理中断的环境下载失败，将在下次重试: {}", dir, failure);
        }
    }

    /** 运行中不得替换正式目录。仅暂存现有文件无法提供的内容，重连仍以新取的清单为准。 */
    static EnvironmentManifest changes(Path installed, EnvironmentManifest required) throws IOException {
        var missing = new TreeMap<String, EnvironmentManifest.Entry>();
        for (var entry : required.files().entrySet()) {
            Path path = EnvironmentContentReuse.resolveDestination(installed, entry.getKey());
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(path) != entry.getValue().size()
                    || !Sha256.hexOfFile(path).equals(entry.getValue().sha256())) {
                missing.put(entry.getKey(), entry.getValue());
            }
        }
        return new EnvironmentManifest(missing, required.emptyDirectories());
    }

    /** 只有成功验证/发布正式环境后才执行。清理失败不影响登录，也不删除其他同级文件。 */
    void discardPending() {
        Path parent = pendingPrimary.getParent();
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            EnvironmentDirectoryTransaction.validateRoot(parent);
            EnvironmentDirectoryTransaction.deleteTree(pendingPrimary);
            EnvironmentDirectoryTransaction.deleteTree(pendingSecondary);
            Files.deleteIfExists(parent.resolve("version.json")); // 旧版本提示文件，从不作为内容凭证
            try { Files.deleteIfExists(parent); }
            catch (java.nio.file.DirectoryNotEmptyException keep) { /* 保留未识别的文件。 */ }
        } catch (IOException failure) {
            LOGGER.warn("待安装环境暂未回收，下次登录重试", failure);
        }
    }
}
