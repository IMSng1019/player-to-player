package imsng.player_to_player.env;

import imsng.player_to_player.util.Sha256;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 环境修改的逐文件乐观并发提交。基础 SHA-256 是文件版本，空串表示原先不存在；
 * 多组修改同一文件时只有第一个匹配版本的写者成功。绝不对任意配置做猜测式合并。
 * 同内容重试视为成功，覆盖提交 ACK 丢失；写入先强制临时文件落盘，再替换目标。
 */
public final class EnvironmentUploadStore {
    private static final EnvironmentPathPolicy BUILTIN = EnvironmentPathPolicy.create(List.of());
    /** 服务端可以安装脚本，主客户端无权把代码和可执行数据包反向写进服务端。 */
    private static final Set<String> CODE_EXTENSIONS = Set.of(
            "jar", "class", "exe", "dll", "com", "so", "dylib", "bat", "cmd", "sh", "bash", "ps1", "psm1",
            "js", "mjs", "cjs", "ts", "lua", "py", "pyc", "rb", "pl", "groovy", "kts", "zs",
            "mcfunction", "zip", "vbs", "wsf", "lnk");
    private EnvironmentUploadStore() { }

    /**
     * 原版保存是直接写 gzip 到目标。即使两次扫描都读到相同的断尾内容，也不能把它当成稳定版本。
     * 对自定义非 gzip 文件保留原有处理；完整性验证流式读到 CRC，解压上限独立于协议帧大小。
     */
    public static boolean completeCompressed(String path, byte[] data) {
        if (data == null || !path.toLowerCase(Locale.ROOT).endsWith(".dat")
                || data.length < 2 || data[0] != 0x1f || data[1] != (byte) 0x8b) return true;
        try (var gzip = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(data))) {
            byte[] buffer = new byte[16384];
            long total = 0;
            int read;
            while ((read = gzip.read(buffer)) != -1) {
                total += read;
                if (total > 128L << 20) return false;
            }
            return true;
        } catch (IOException incomplete) {
            return false;
        }
    }

    /** 已经应用的权威副本可能由非写入组再次保存。只检查现有字节，不调用任何写入操作。 */
    public static boolean sameContent(Path root, String path, byte[] bytes) {
        try {
            Path target = EnvironmentContentReuse.resolveDestination(root, path);
            if (bytes == null) return Files.notExists(target, LinkOption.NOFOLLOW_LINKS);
            return Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.size(target) == bytes.length
                    && Sha256.hexOfFile(target).equals(Sha256.hex(bytes));
        } catch (IOException | RuntimeException invalid) {
            return false;
        }
    }

    public static synchronized String apply(Path root, List<String> allowedPaths, String path,
                                             String baseSha256, byte[] replacement) throws IOException {
        if (!allowed(path, allowedPaths) || EnvironmentSecrets.rejected(path, replacement) || baseSha256 == null
                || (!baseSha256.isEmpty() && !baseSha256.matches("[0-9a-f]{64}"))) return "forbidden";
        Path destination;
        try { destination = EnvironmentContentReuse.resolveDestination(root, path); }
        catch (IOException | RuntimeException invalid) { return "forbidden"; }
        // 权限不足、占用和 I/O 失败不能当成目标不存在，否则可能把未知状态当成允许新建。
        boolean exists = !Files.notExists(destination, LinkOption.NOFOLLOW_LINKS);
        if (exists && !Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) return "forbidden";
        String actual = exists ? Sha256.hexOfFile(destination) : "";
        String desired = replacement == null ? "" : Sha256.hex(replacement);
        if (actual.equals(desired)) return "unchanged";
        if (!actual.equals(baseSha256)) return "conflict";
        if (replacement == null) {
            Files.delete(destination);
            return "applied";
        }
        Files.createDirectories(destination.getParent());
        // 创建父目录后重新验证，保证普通路径不会无意间跟随预先存在的目录链接。
        EnvironmentContentReuse.resolveDestination(root, path);
        Path temporary = Files.createTempFile(destination.getParent(), ".p2p-upload-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(replacement);
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            // 管理员可能在临时文件写入期间编辑配置；发布前再次检查基础字节版本。
            EnvironmentContentReuse.resolveDestination(root, path);
            String beforeReplace = Files.notExists(destination, LinkOption.NOFOLLOW_LINKS)
                    ? "" : Sha256.hexOfFile(destination);
            if (!actual.equals(beforeReplace)) return "conflict";
            try { Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            return "applied";
        } finally { Files.deleteIfExists(temporary); }
    }

    /** 允许表限制的是路径树，不是字符串前缀；无论配置如何，都不允许传输可执行程序。 */
    public static boolean allowed(String path, List<String> allowedPaths) {
        if (path == null || path.isBlank() || path.contains("\\") || path.contains(":")
                || path.startsWith("/") || path.endsWith("/")) return false;
        for (String segment : path.split("/", -1))
            if (segment.isBlank() || segment.endsWith(".") || segment.endsWith(" ")
                    || segment.chars().anyMatch(Character::isISOControl)) return false;
        if (EnvironmentRouting.reserved(path) || !BUILTIN.includes(path)) return false;
        if (isCode(path)) return false;
        if (allowedPaths == null) return false;
        for (String allowed : allowedPaths) {
            if (allowed == null || allowed.isBlank()) continue;
            String prefix = allowed.replace('\\', '/');
            while (prefix.endsWith("/")) prefix = prefix.substring(0, prefix.length() - 1);
            if (path.equals(prefix) || path.startsWith(prefix + "/")) return true;
        }
        return false;
    }

    static boolean isCode(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot > lower.lastIndexOf('/') && CODE_EXTENSIONS.contains(lower.substring(dot + 1));
    }
}
