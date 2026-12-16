package imsng.player_to_player.runtime;

import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.env.EnvironmentRuntimeIdentity;
import imsng.player_to_player.util.Sha256;
import java.io.IOException;
import java.nio.file.*;
import java.util.Set;

/**
 * 启动前校验实际运行副本，避免“下载目录通过校验”与“将要执行的目录”之间出现版本错位。
 * 动态世界文件由世界数据面管理；数据包/serverconfig须映射到真实存档再次验证。
 */
public final class WorkerEnvironmentProof {
    private static final Set<String> LOCAL_SETTINGS = Set.of("server.properties", "eula.txt", "ops.json",
            "whitelist.json", "banned-ips.json", "banned-players.json", "usercache.json", "session.lock");
    private WorkerEnvironmentProof() { }
    public static void verifyInstalled(Path runtimeRoot, Path saveWorld, String worldPath,
                                       EnvironmentManifest manifest) throws IOException {
        verify(runtimeRoot, java.util.Objects.requireNonNull(saveWorld), worldPath, manifest);
    }

    /** 预热阶段只验证将要执行的文件。存档在晋升后按权威代次准备，届时再校验完整副本。 */
    static void verifyRuntime(Path runtimeRoot, String worldPath, EnvironmentManifest manifest) throws IOException {
        verify(runtimeRoot, null, worldPath, manifest);
    }

    private static void verify(Path runtimeRoot, Path saveWorld, String worldPath,
                               EnvironmentManifest manifest) throws IOException {
        if (manifest == null) throw new IOException("缺少冻结环境清单，拒绝启动计算进程");
        String prefix = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath) + "/";
        Path runtime = runtimeRoot.toAbsolutePath().normalize();
        Path world = saveWorld == null ? null : saveWorld.toAbsolutePath().normalize();
        // 空目录本身可能启用某个模组功能，启动时验证存在即可，允许模组随后生成内容。
        for (String directory : manifest.emptyDirectories()) {
            if (!EnvironmentRuntimeIdentity.isRuntimePath(directory + "/", worldPath)) continue;
            boolean resource = directory.startsWith(prefix);
            if (resource && world == null) continue;
            Path root = resource ? world : runtime;
            Path path = root.resolve(resource ? directory.substring(prefix.length()) : directory).normalize();
            if (!path.startsWith(root) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("实际运行环境缺少目录: " + directory);
            RuntimeInstallation.requireNoLinks(path);
        }
        for (var entry : manifest.files().entrySet()) {
            String relative = entry.getKey();
            if (LOCAL_SETTINGS.contains(relative)) continue;
            Path root = runtime;
            if (relative.startsWith(prefix)) {
                if (world == null || !EnvironmentRuntimeIdentity.isRuntimePath(relative, worldPath)) continue;
                relative = relative.substring(prefix.length()); root = world;
            }
            Path file = root.resolve(relative).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file) != entry.getValue().size()
                    || !Sha256.hexOfFile(file).equals(entry.getValue().sha256()))
                throw new IOException("实际运行环境未匹配冻结清单: " + entry.getKey());
        }
    }
}
