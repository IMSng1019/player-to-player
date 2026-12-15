package imsng.player_to_player.runtime;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * 同一世界的独立计算进程跨 JVM 互斥。从准备安装到操作系统确认子进程退出一直持锁。
 * 宿主意外退出会释放系统锁，额外保留子进程 PID，避免重连时清理仍被旧子服使用的文件。
 */
final class WorkerRuntimeLease implements AutoCloseable {
    private final FileChannel channel;
    private final Path pid;

    private WorkerRuntimeLease(FileChannel channel, Path pid) {
        this.channel = channel;
        this.pid = pid;
    }

    static WorkerRuntimeLease acquire(Path root) throws IOException {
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
            WorkerInstallationFiles.cleanupInterrupted(root);
            return new WorkerRuntimeLease(channel, pid);
        } catch (IOException | RuntimeException error) {
            channel.close();
            if (error instanceof OverlappingFileLockException)
                throw new IOException("当前客户端正在使用该运行目录", error);
            if (error instanceof NumberFormatException)
                throw new IOException("计算进程标记无效，无法确认旧进程已退出", error);
            throw error;
        }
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

    @Override public void close() throws IOException {
        try { Files.deleteIfExists(pid); }
        finally { channel.close(); }
    }
}
