package imsng.player_to_player.runtime;

import imsng.player_to_player.config.P2PPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 同一世界的独立计算进程跨 JVM 互斥。安装开始至子进程退出且旧目录回收结束一直持锁。
 * 宿主意外退出会释放系统锁，额外保留子进程 PID，避免重连时清理仍被旧子服使用的文件。
 */
final class WorkerRuntimeLease implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/worker-lease");
    private final FileChannel channel;
    private CompletableFuture<Void> cleanup;
    private final Path pid;
    private final Path installation;

    private WorkerRuntimeLease(FileChannel channel, Path pid, Path installation) {
        this.channel = channel;
        this.pid = pid;
        this.installation = installation;
    }

    static WorkerRuntimeLease acquire(Path root) throws IOException {
        root = root.toAbsolutePath().normalize();
        RuntimeInstallation.requireNoLinks(root);
        Files.createDirectories(root);
        FileChannel channel = FileChannel.open(root.resolve(".worker.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            if (channel.tryLock() == null) throw new IOException("该世界已由另一个客户端运行");
            Path pid = root.resolve(".worker.pid");
            if (Files.exists(pid, LinkOption.NOFOLLOW_LINKS)) {
                RuntimeInstallation.requireNoLinks(pid);
                long previous = Long.parseLong(Files.readString(pid).trim());
                if (ProcessHandle.of(previous).filter(ProcessHandle::isAlive).isPresent())
                    throw new IOException("旧计算进程尚未退出，禁止复用运行目录");
                Files.delete(pid);
            }
            // 锁、进程标记及会话仍在原世界下。安装路径在取得锁时固定，预热、冷启动、
            // READY 和清理只接受这一处，不能借其他世界的锁发布或回收本实例。
            Path installation = root.endsWith("runtime") && root.getParent() != null
                    ? P2PPaths.workerInstallation(root.getParent()) : root.resolve("primary");
            RuntimeInstallation.requireNoLinks(installation);
            WorkerInstallationFiles.cleanupInterrupted(root);
            Path staging = installation.getParent();
            if (!root.equals(staging) && Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS))
                WorkerInstallationFiles.cleanupInterrupted(staging);
            return new WorkerRuntimeLease(channel, pid, installation);
        } catch (IOException | RuntimeException error) {
            channel.close();
            if (error instanceof OverlappingFileLockException)
                throw new IOException("当前客户端正在使用该运行目录", error);
            if (error instanceof NumberFormatException)
                throw new IOException("计算进程标记无效，无法确认旧进程已退出", error);
            throw error;
        }
    }

    Path installation() {
        return installation;
    }

    void register(Process process) throws IOException {
        Files.writeString(pid, Long.toString(process.pid()), StandardOpenOption.CREATE_NEW);
    }

    /** 预热回退期间保留跨进程目录锁，只摘除已经退出的这一个子进程标记。 */
    void clearExited(Process process) throws IOException {
        RuntimeInstallation.requireNoLinks(pid);
        if (process.isAlive() || !Files.readString(pid).equals(Long.toString(process.pid())))
            throw new IOException("计算进程未退出或进程标记已变更");
        Files.delete(pid);
    }

    /**
     * READY、权限和元数据确认仍须在发布端口前完成。旧副本逐文件验签、去重、保留本机文件
     * 只用上一代目录和已经安装的清单，不再占住登录线程。每份目录锁最多派发一个清理任务。
     * 清理线程不访问当前实例和锁，避免 close 等待自己。调度失败则留待下次安装时重试。
     */
    synchronized void markReady(Path runtime, String runtimeHash, Executor executor) throws IOException {
        Path target = runtime.toAbsolutePath().normalize();
        if (!channel.isOpen() || cleanup != null || !target.equals(installation))
            throw new IOException("运行目录已释放、已发布或与持有的锁不一致");
        if (!RuntimeInstallation.writeReadyMarker(target, runtimeHash)) return;
        try {
            cleanup = CompletableFuture.runAsync(() -> {
                long start = System.nanoTime();
                try {
                    WorkerInstallationFiles.reclaim(target, null);
                    LOGGER.info("[P2P-DIAG] event=worker_cache_reclaimed elapsed_ms={}",
                            (System.nanoTime() - start) / 1_000_000);
                } catch (IOException | RuntimeException error) {
                    LOGGER.warn("旧计算目录尚未清理完，下次启动重试", error);
                }
            }, executor);
        } catch (RejectedExecutionException rejected) {
            cleanup = CompletableFuture.completedFuture(null);
            LOGGER.warn("计算目录清理任务未能派发，下次启动重试", rejected);
        }
    }

    @Override public synchronized void close() throws IOException {
        // 不能让迟到的第二次关闭删掉下一代 PID。旧进程和旧目录清理都结束后才能复用目录。
        if (!channel.isOpen()) return;
        try {
            if (cleanup != null) cleanup.join();
            Files.deleteIfExists(pid);
        } finally {
            channel.close();
        }
    }
}
