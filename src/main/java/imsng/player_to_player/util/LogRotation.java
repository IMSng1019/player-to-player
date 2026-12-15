package imsng.player_to_player.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.GZIPOutputStream;

/** 本机日志和服务端收集日志共用的按大小轮转策略。调用方负责串行化同一路径的写入。 */
public final class LogRotation {
    private static final long LIMIT = 16L * 1024 * 1024;
    private static final int ARCHIVES = 3;

    private LogRotation() { }

    /**
     * 上传按整块追加，临界点不拆块。子进程重启时传 0，在打开输出重定向前轮转满额文件。
     * 只在没有其他写者时执行。压缩和历史文件改名均成功后才移除原日志。
     */
    public static void rotateIfNeeded(Path log, long incomingBytes) throws IOException {
        if (Files.notExists(log, LinkOption.NOFOLLOW_LINKS)) return;
        requireRegularFile(log);
        long size = Files.size(log);
        if (size == 0 || (size < LIMIT && incomingBytes <= LIMIT - size)) return;

        Path temporary = Files.createTempFile(log.toAbsolutePath().getParent(), ".p2p-log-", ".gz.tmp");
        try {
            try (var input = Files.newInputStream(log, LinkOption.NOFOLLOW_LINKS);
                 var output = new GZIPOutputStream(Files.newOutputStream(temporary), 64 * 1024)) {
                input.transferTo(output);
            }
            // 只移动固定的三个归档名，不按通配符删目录。已有目标若是目录或链接则放弃轮转。
            for (int index = ARCHIVES; index >= 2; index--) {
                Path destination = archive(log, index);
                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) requireRegularFile(destination);
                Path source = archive(log, index - 1);
                if (Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                    requireRegularFile(source);
                    Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            // 新归档必须实际发布成功；诸如不可读、文件消失的异常不能等同于“没有旧档”。
            Files.move(temporary, archive(log, 1), StandardCopyOption.REPLACE_EXISTING);
            Files.delete(log);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path archive(Path log, int index) {
        return log.resolveSibling(log.getFileName() + "." + index + ".gz");
    }

    private static void requireRegularFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("日志文件非常规文件，拒绝轮转 " + file);
        }
    }
}
