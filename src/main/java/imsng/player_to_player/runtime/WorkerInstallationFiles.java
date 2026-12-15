package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 只管理本机安装器的文件。运行中产生的其他内容（尤其是未上传的配置）没有自动删除权限。 */
final class WorkerInstallationFiles {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/runtime");
    private static final String RECORD = "player-to-player/installed-files.json";
    private static final String UUID_PATTERN = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final Set<String> GENERATED = Set.of("server.properties", "eula.txt", "ops.json",
            "whitelist.json", "banned-ips.json", "banned-players.json", "usercache.json");
    private WorkerInstallationFiles() { }

    /** 复用已有冻结清单的摘要，安装后依然由 WorkerEnvironmentProof 对实际启动文件进行独立校验。 */
    static EnvironmentManifest inventory(Path source, String world, EnvironmentManifest frozen) throws IOException {
        Map<String, EnvironmentManifest.Entry> files = new HashMap<>();
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                String name = relative(source, dir);
                if (!name.isEmpty() && RuntimeInstallation.excluded(name, world)) return FileVisitResult.SKIP_SUBTREE;
                RuntimeInstallation.requireNoLinks(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String name = relative(source, file);
                if (RuntimeInstallation.excluded(name, world)) return FileVisitResult.CONTINUE;
                if (!attrs.isRegularFile() || attrs.isSymbolicLink()) throw new IOException("环境文件非法: " + name);
                EnvironmentManifest.Entry entry = frozen == null
                        ? new EnvironmentManifest.Entry(Sha256.hexOfFile(file), attrs.size()) : frozen.files().get(name);
                if (entry == null || attrs.size() != entry.size()) throw new IOException("环境文件不在冻结清单中或大小变化: " + name);
                files.put(name, entry);
                return FileVisitResult.CONTINUE;
            }
        });
        return new EnvironmentManifest(files);
    }

    /** 只有已完整启动过且文件集合和摘要均匹配才能原地使用。陌生文件必须退出快速路径。 */
    static boolean reuse(Path runtime, EnvironmentManifest expected, String identity) throws IOException {
        Path marker = runtime.resolve(RuntimeInstallation.CACHE_IDENTITY);
        RuntimeInstallation.requireNoLinks(marker);
        if (identity == null || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                || !identity.equals(Files.readString(marker))) return false;
        Map<String, EnvironmentManifest.Entry> remaining = new HashMap<>(expected.files());
        try (var tree = Files.walk(runtime)) {
            var it = tree.iterator();
            while (it.hasNext()) {
                Path path = it.next();
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false;
                String key = relative(runtime, path);
                if (GENERATED.contains(key) || key.equals(RECORD) || key.equals(RuntimeInstallation.CACHE_IDENTITY)
                        || key.startsWith("logs/") || loaderCache(key)) continue;
                if (!matches(path, remaining.remove(key))) return false;
            }
        }
        if (!remaining.isEmpty()) return false;
        // 先撤销 READY 认证，启动失败或宿主异常退出只能走冷安装。原版管理文件必须每次重建，
        // 防止上次的管理员、白名单和网络设置混入新会话。删除后重写也避免原地修改硬链接。
        Files.delete(marker);
        for (String generated : GENERATED) Files.deleteIfExists(runtime.resolve(generated));
        if (!Files.isRegularFile(runtime.resolve(RECORD), LinkOption.NOFOLLOW_LINKS)) record(runtime, expected);
        return true;
    }

    static void record(Path runtime, EnvironmentManifest inventory) throws IOException {
        Path file = runtime.resolve(RECORD);
        RuntimeInstallation.requireNoLinks(file);
        Files.createDirectories(file.getParent());
        JsonObject json = inventory.toJson();
        json.addProperty("installedHash", inventory.globalHash());
        Files.writeString(file, json.toString(), StandardOpenOption.CREATE_NEW);
    }

    private static EnvironmentManifest read(Path runtime) throws IOException {
        Path file = runtime.resolve(RECORD);
        RuntimeInstallation.requireNoLinks(file);
        JsonObject json = JsonUtil.readFile(file, JsonObject.class);
        if (json == null) return null;
        EnvironmentManifest manifest = EnvironmentManifest.fromJson(json);
        if (!json.has("files") || json.getAsJsonObject("files").size() != manifest.files().size()
                || !manifest.globalHash().equals(JsonUtil.getString(json, "installedHash", ""))) {
            throw new IOException("本机安装记录不完整，不允许自动清理");
        }
        return manifest;
    }

    /**
     * 仅在获得跨进程锁并确认没有存活的旧子服后执行。暂存树必须含本机安装记录，
     * 会话文件同时核对内部 runtimeId 和文件名。绝不把退出包或备份树当作临时文件。
     */
    static void cleanupInterrupted(Path root) {
        try (var entries = Files.newDirectoryStream(root)) {
            for (Path item : entries) {
                String name = item.getFileName().toString();
                try {
                    if (name.matches("\\.runtime-install-[0-9]+")
                            && Files.isDirectory(item, LinkOption.NOFOLLOW_LINKS) && read(item) != null) {
                        RuntimeInstallation.removeStaging(item);
                    } else if (name.matches("session-" + UUID_PATTERN + "\\.json(\\.tmp)?")
                            && Files.isRegularFile(item, LinkOption.NOFOLLOW_LINKS)) {
                        JsonObject spec = JsonUtil.readFile(item, JsonObject.class);
                        if (spec != null && spec.has("token") && spec.has("ipcPort")
                                && name.substring(8, 44).equals(JsonUtil.getString(spec, "runtimeId", ""))) Files.delete(item);
                    }
                } catch (IOException | RuntimeException failure) {
                    LOGGER.warn("暂未清理上次中断的安装或会话: {}", item.getFileName());
                }
            }
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("计算实例启动前残留扫描失败，下次启动重试", failure);
        }
    }

    /**
     * 旧安装目录仅在新实例完成 READY 和同步后清理。旧版无安装清单时保守地只回收
     * 与新清单逐字节相同的依赖及本机 Loader 派生缓存。冲突文件单独保留，不参与后续轮转。
     */
    static void reclaim(Path target, Path keep) throws IOException {
        String prefix = target.getFileName() + ".previous-";
        try (var children = Files.list(target.getParent())) {
            for (Path old : children.toList()) {
                String name = old.getFileName().toString();
                if (old.equals(keep) || !name.startsWith(prefix) || !name.substring(prefix.length()).matches(UUID_PATTERN)
                        || !Files.isDirectory(old, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    EnvironmentManifest known = read(old);
                    if (known == null) {
                        Path identity = old.resolve(RuntimeInstallation.CACHE_IDENTITY);
                        RuntimeInstallation.requireNoLinks(identity);
                        if (!Files.isRegularFile(identity, LinkOption.NOFOLLOW_LINKS)) continue;
                        known = read(target);
                    }
                    if (known != null) prune(old, known, target.getFileName() + ".preserved-" + name.substring(prefix.length()));
                } catch (IOException | RuntimeException failure) {
                    LOGGER.warn("旧计算实例暂未回收，下次启动重试: {}", old, failure);
                }
            }
        }
    }

    private static void prune(Path old, EnvironmentManifest known, String retainedName) throws IOException {
        Files.walkFileTree(old, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                imsng.player_to_player.util.ManagedPath.check(dir, attrs);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || attrs.isSymbolicLink()) return FileVisitResult.CONTINUE;
                String key = relative(old, path);
                if (key.equals(RECORD)) return FileVisitResult.CONTINUE;
                if (key.equals(RuntimeInstallation.CACHE_IDENTITY) || GENERATED.contains(key)
                        || loaderCache(key) || matches(path, known.files().get(key))) Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                if (!dir.equals(old)) deleteEmpty(dir);
                return FileVisitResult.CONTINUE;
            }
        });
        Path record = old.resolve(RECORD);
        Files.deleteIfExists(record);
        deleteEmpty(record.getParent());
        if (!deleteEmpty(old)) {
            Path retained = old.resolveSibling(retainedName);
            Files.move(old, retained);
            LOGGER.info("本机独有或已改动的文件已保留: {}", retained);
        }
    }

    private static boolean deleteEmpty(Path dir) throws IOException {
        try { return Files.deleteIfExists(dir); }
        catch (DirectoryNotEmptyException ignored) { return false; }
    }

    private static boolean matches(Path file, EnvironmentManifest.Entry entry) throws IOException {
        return entry != null && entry.size() == Files.size(file) && entry.sha256().equals(Sha256.hexOfFile(file));
    }

    private static boolean loaderCache(String key) {
        for (String root : RuntimeInstallation.LOADER_CACHES) if (key.startsWith(root + "/")) return true;
        return false;
    }

    private static String relative(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }
}
