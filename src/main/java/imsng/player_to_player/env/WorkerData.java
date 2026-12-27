package imsng.player_to_player.env;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * 一次升主对应一份真实安装清单。管理员允许的自建目录取自最新已发布快照，
 * 其余文件沿用与组内玩家相同的启动版本。只暂存不同的字节，不修改其他角色共享的下载源。
 * 动态数据变更时之前预热的 JVM 可能已经读取旧文件，必须重新启动。
 */
public final class WorkerData {
    private static final Set<String> STATIC_ROOTS = Set.of("mods", "libraries", "versions", "config",
            "defaultconfigs", "kubejs", "scripts", "datapacks", "resourcepacks", "resources",
            "shaderpacks", "assets", "natives", "saves", "player-to-player", "logs");

    private final EnvironmentManifest manifest;
    private final Path overlay;
    private final Set<String> replacements;
    private final boolean changed;
    private final UUID documentSession;

    private WorkerData(EnvironmentManifest manifest, Path overlay, Set<String> replacements, boolean changed) {
        this(manifest, overlay, replacements, changed, null);
    }

    private WorkerData(EnvironmentManifest manifest, Path overlay, Set<String> replacements, boolean changed,
                       UUID documentSession) {
        this.manifest = manifest;
        this.overlay = overlay;
        this.replacements = Set.copyOf(replacements);
        this.changed = changed;
        this.documentSession = documentSession;
    }

    /** 只随本次持有目录锁的晋升传递，不缓存到静态环境或下一个计算进程。 */
    WorkerData withDocumentSession(UUID session) {
        return new WorkerData(manifest, overlay, replacements, changed, session);
    }

    public UUID documentSession() { return documentSession; }

    public EnvironmentManifest manifest() { return manifest; }
    public boolean changed() { return changed; }

    /** 文件来源仅由清单差异决定。磁盘上残留同名文件不会改变选择。 */
    public Path source(Path original, String key) {
        return replacements.contains(key) ? overlay : original;
    }

    private static boolean dynamic(String path, String world, List<String> allowed) {
        int slash = path.indexOf('/');
        if (slash <= 0 || path.startsWith(".") || allowed.isEmpty()) return false;
        String root = path.substring(0, slash).toLowerCase(Locale.ROOT);
        String lower = path.toLowerCase(Locale.ROOT);
        return !STATIC_ROOTS.contains(root) && !lower.startsWith(world + "/") && !lower.equals(world)
                && EnvironmentUploadStore.allowed(path, allowed);
    }

    static WorkerData prepare(EnvironmentManifest frozen, EnvironmentManifest latest, Path target, String worldPath,
                              List<String> allowed, BooleanSupplier current, WorldSavedData.Download download)
            throws IOException {
        String world = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath).toLowerCase(Locale.ROOT);
        var installed = new TreeMap<>(frozen.files());
        var directories = new TreeSet<>(frozen.emptyDirectories());
        var replacements = new TreeMap<String, EnvironmentManifest.Entry>();
        installed.keySet().removeIf(key -> dynamic(key, world, allowed) && !latest.files().containsKey(key));
        directories.removeIf(key -> dynamic(key + "/placeholder", world, allowed));
        for (String key : latest.emptyDirectories()) {
            if (dynamic(key + "/placeholder", world, allowed)) directories.add(key);
        }
        latest.files().forEach((key, entry) -> {
            if (dynamic(key, world, allowed) && !entry.equals(installed.put(key, entry)))
                replacements.put(key, entry);
        });
        // 同一子树下可能保留冻结的脚本，同时安装新版数据。非空父目录不重复记作空目录。
        directories.removeIf(key -> installed.containsKey(key)
                || installed.ceilingKey(key + "/") != null && installed.ceilingKey(key + "/").startsWith(key + "/"));
        var effective = new EnvironmentManifest(installed, directories);
        EnvironmentDirectoryTransaction.requireCurrent(current);
        Path overlay = target.toAbsolutePath().normalize();
        EnvironmentDirectoryTransaction.validateRoot(overlay);
        EnvironmentDirectoryTransaction.recover(overlay);
        var delta = new EnvironmentManifest(replacements);
        if (!EnvironmentDirectoryTransaction.matches(Map.of(overlay, delta), current)) {
            try (var transaction = new EnvironmentDirectoryTransaction()) {
                Path stage = transaction.stage(overlay, delta);
                if (!replacements.isEmpty()) download.prepare(stage, delta);
                transaction.commit(current);
            }
        }
        return new WorkerData(effective, overlay, replacements.keySet(),
                !effective.globalHash().equals(frozen.globalHash()));
    }
}
