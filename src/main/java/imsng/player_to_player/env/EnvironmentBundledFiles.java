package imsng.player_to_player.env;

import imsng.player_to_player.util.Sha256;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipFile;

/**
 * 从本次同步已经校验的原版服务端包中读取标准依赖。仅把清单路径作为查询键，绝不使用
 * ZIP 自带的文件名创建本地文件；自定义服务端、缺失条目、压缩损坏都走普通下载。
 */
final class EnvironmentBundledFiles implements AutoCloseable {
    private static final int MAX_BUNDLES = 4;
    private static final long MAX_ENTRY_BYTES = 128L * 1024 * 1024;
    private final List<ZipFile> bundles = new ArrayList<>();

    static boolean candidate(String path) {
        return path.startsWith(".fabric/server/") && path.endsWith("-server.jar");
    }

    void register(Path root, String path) throws IOException {
        if (bundles.size() >= MAX_BUNDLES) return;
        Path file = EnvironmentContentReuse.resolveDestination(root, path);
        try {
            bundles.add(new ZipFile(file.toFile()));
        } catch (IOException | IllegalArgumentException ignored) {
            // 同名自定义启动文件没有标准 ZIP 目录时仅失去复用机会。
        }
    }

    boolean copyTo(Path root, String path, EnvironmentManifest.Entry expected, BooleanSupplier current)
            throws IOException {
        if (bundles.isEmpty() || expected.size() > MAX_ENTRY_BYTES || !path.endsWith(".jar")
                || !(path.startsWith("libraries/") || path.startsWith("versions/"))) return false;
        Path dest = EnvironmentContentReuse.resolveDestination(root, path);
        for (var bundle : bundles) {
            var entry = bundle.getEntry("META-INF/" + path);
            if (entry == null || entry.isDirectory() || entry.getSize() != expected.size()) continue;
            Files.createDirectories(dest.getParent());
            Path tmp = Files.createTempFile(dest.getParent(), ".p2p-bundle-", ".tmp");
            try {
                // 目录中声明的长度同样不可信。对实际解压长度施加独立上限，逐块检查取消。
                try (var in = bundle.getInputStream(entry); var out = Files.newOutputStream(tmp)) {
                    byte[] buffer = new byte[64 * 1024];
                    long remaining = expected.size();
                    while (remaining > 0) {
                        EnvironmentDirectoryTransaction.requireCurrent(current);
                        int n = in.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                        if (n <= 0) break;
                        out.write(buffer, 0, n);
                        remaining -= n;
                    }
                    if (remaining != 0 || in.read() != -1) continue;
                }
                if (!expected.sha256().equals(Sha256.hexOfFile(tmp))) continue;
                // 文件尚在隔离暂存目录，整个目录复验通过后才由外层事务原子发布。
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (IOException ignored) {
                // 当前 ZIP 条目不可用时，尝试其他已校验的服务端包，最终回退网络。
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        return false;
    }

    @Override public void close() {
        for (ZipFile bundle : bundles) {
            try { bundle.close(); } catch (IOException ignored) { }
        }
    }
}
