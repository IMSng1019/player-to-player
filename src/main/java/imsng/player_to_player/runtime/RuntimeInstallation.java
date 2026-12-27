package imsng.player_to_player.runtime;

import imsng.player_to_player.env.EnvironmentManifest;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/** 已校验环境到独立计算实例的安装边界。 */
public final class RuntimeInstallation {
    /** 只保留本机 Loader 已完成的派生缓存；临时文件、启动依赖和配置不能由旧实例继承。 */
    static final Set<String> LOADER_CACHES = Set.of(".fabric/remappedJars", ".fabric/processedMods");
    static final String CACHE_IDENTITY = "player-to-player/loader-cache.identity";
    /** 这些值影响组世界演算；网络监听、认证、RCON 等必须由本机宿主控制。 */
    public static final Set<String> WORLD_SETTINGS = Set.of("difficulty", "gamemode", "hardcore",
            "pvp", "view-distance", "simulation-distance", "allow-nether", "spawn-animals",
            "spawn-monsters", "spawn-npcs", "spawn-protection", "allow-flight", "max-players",
            "max-world-size", "entity-broadcast-range-percentage", "function-permission-level",
            "op-permission-level", "max-chained-neighbor-updates", "force-gamemode",
            "enable-command-block", "generate-structures", "level-seed", "level-type", "generator-settings");

    private RuntimeInstallation() { }

    /**
     * 只在旧实例已停止后安装。先构造完整的新目录，再交换目录；旧目录保留为 previous
     * 副本，既提供失败回滚，也保留旧进程日志。可变世界始终位于独立 data 目录，绝不复制
     * 到新运行目录。任何路径链接都拒绝，防止复制或替换越过本世界的边界。
     */
    public static Path install(Path environment, Path runtime, String worldPath,
                               Map<String, String> properties) throws IOException {
        return install(environment, runtime, worldPath, properties, "");
    }

    /**
     * 同一运行版本重新进入时，保留上一次本机生成的 Fabric 派生缓存，避免每次都重映射
     * 游戏与预处理模组。逐路径校验通过才复用安装实例，完整环境指纹或 Java 运行时变化
     * 时自动冷启动；最终由调用方按冻结清单复验。
     */
    public static Path install(Path environment, Path runtime, String worldPath,
                               Map<String, String> properties, String runtimeHash) throws IOException {
        return install(environment, runtime, worldPath, properties, runtimeHash, null);
    }

    static Path install(Path environment, Path runtime, String worldPath,
                        Map<String, String> properties, String runtimeHash, EnvironmentManifest frozen) throws IOException {
        return install(environment, runtime, worldPath, properties, runtimeHash, frozen, null);
    }

    static Path install(Path environment, Path runtime, String worldPath, Map<String, String> properties,
                        String runtimeHash, EnvironmentManifest frozen,
                        imsng.player_to_player.env.WorkerData data) throws IOException {
        Path source = environment.toAbsolutePath().normalize();
        Path target = runtime.toAbsolutePath().normalize();
        requireNoLinks(source);
        requireNoLinks(target);
        if (!Files.isDirectory(source) || target.startsWith(source) || source.startsWith(target)) {
            throw new IOException("环境源与运行目录必须是两个独立目录");
        }
        String world = normalizedWorldPath(worldPath);
        Files.createDirectories(target.getParent());
        EnvironmentManifest inventory = WorkerInstallationFiles.inventory(source, world, frozen);
        if (data != null && data.changed()) {
            // 先核对原始下载源，再按动态清单选择安装集合。新增和删除同样会反映在安装记录中，
            // 后续快速重用和旧版本回收将以本次实际安装的字节为准。
            var files = new java.util.TreeMap<>(data.manifest().files());
            files.keySet().removeIf(path -> excluded(path, world));
            var directories = new java.util.TreeSet<>(data.manifest().emptyDirectories());
            directories.removeIf(path -> excluded(path, world));
            inventory = new EnvironmentManifest(files, directories);
        }
        boolean versioned = runtimeHash != null && !runtimeHash.isBlank();
        if (versioned && WorkerInstallationFiles.reuse(target, inventory, cacheIdentity(runtimeHash))) {
            writeSettings(target, properties);
            return target;
        }
        Path staging = Files.createTempDirectory(target.getParent(), ".runtime-install-");
        Path backup = target.resolveSibling(target.getFileName() + ".previous-" + UUID.randomUUID());
        boolean movedOld = false;
        try {
            WorkerInstallationFiles.record(staging, inventory);
            // 目录存在本身可能控制模组初始化，先恢复清单中的空目录，再复制普通文件。
            for (String relative : inventory.emptyDirectories()) {
                Path copy = staging.resolve(relative).normalize();
                if (copy.equals(staging) || !copy.startsWith(staging)) throw new IOException("运行环境空目录越界");
                requireNoLinks(copy);
                Files.createDirectories(copy);
            }
            // 仅安装刚确认的集合，避免第二次遍历把校验后新增的模组带入运行目录。
            for (String relative : inventory.files().keySet()) {
                Path origin = data == null ? source : data.source(source, relative);
                Path file = origin.resolve(relative).normalize();
                Path copy = staging.resolve(relative).normalize();
                if (!file.startsWith(origin) || !copy.startsWith(staging)
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("运行环境包含非常规文件: " + relative);
                }
                requireNoLinks(file);
                Files.createDirectories(copy.getParent());
                // Linux 上普通复制会重置修改时间，导致 Loader 把未变化的模组判为已更新。
                Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
            }
            reuseLoaderCaches(target, staging, runtimeHash);
            writeSettings(staging, properties);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                move(target, backup);
                movedOld = true;
            }
            try { move(staging, target); }
            catch (IOException failed) {
                if (movedOld) {
                    try { move(backup, target); }
                    catch (IOException rollback) { failed.addSuppressed(rollback); }
                }
                throw failed;
            }
            // 无版本的离线安装没有 READY 回调，保留上一版。计算进程则统一延后至 markReady。
            if (!versioned) WorkerInstallationFiles.reclaim(target, backup);
            return target;
        } finally {
            if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) removeStaging(staging);
        }
    }

    private static void reuseLoaderCaches(Path previous, Path staging, String runtimeHash) throws IOException {
        // 未给出受校验的版本时保留原有冷安装行为。标记放在不参与环境上传的管理目录。
        if (runtimeHash == null || runtimeHash.isBlank()) return;
        String identity = cacheIdentity(runtimeHash);
        Path oldIdentity = previous.resolve(CACHE_IDENTITY);
        requireNoLinks(oldIdentity);
        int[] reused = {0};
        if (Files.isRegularFile(oldIdentity, LinkOption.NOFOLLOW_LINKS)
                && identity.equals(Files.readString(oldIdentity))) {
            for (String relative : LOADER_CACHES) {
                Path source = previous.resolve(relative);
                if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) continue;
                requireNoLinks(source);
                if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("本机 Loader 缓存不是普通目录: " + relative);
                Path destination = staging.resolve(relative);
                // 冻结源环境若明确带有该路径，以源环境为准，不能用本机内容覆盖它。
                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) continue;
                Files.walkFileTree(source, new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                            throws IOException {
                        requireNoLinks(dir);
                        Files.createDirectories(destination.resolve(source.relativize(dir)));
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                            throws IOException {
                        if (!attrs.isRegularFile() || attrs.isSymbolicLink())
                            throw new IOException("本机 Loader 缓存包含非常规文件: " + source.relativize(file));
                        // 独立复制，保持 Loader 用于判定缓存新鲜度的mtime；禁止共享可写inode。
                        Files.copy(file, destination.resolve(source.relativize(file)), StandardCopyOption.COPY_ATTRIBUTES);
                        reused[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
        }
        org.slf4j.LoggerFactory.getLogger("player_to_player/runtime")
                .info("运行环境安装: 本机 Loader 缓存复用文件数={}", reused[0]);
    }

    /**
     * 只有计算进程完成真实 READY、权限重放与元数据确认后才认证本次缓存。
     * 安装目录刚写完不代表 Loader 完成，进程崩溃/取消留下的半成品下次必须冷重建。
     */
    public static void markReady(Path runtime, String runtimeHash) throws IOException {
        if (writeReadyMarker(runtime, runtimeHash))
            WorkerInstallationFiles.reclaim(runtime.toAbsolutePath().normalize(), null);
    }

    /** 先落下本代已验证的缓存标记。旧代清理可以在仍受目录锁保护时独立进行。 */
    static boolean writeReadyMarker(Path runtime, String runtimeHash) throws IOException {
        if (runtimeHash == null || runtimeHash.isBlank()) return false;
        Path marker = runtime.toAbsolutePath().normalize().resolve(CACHE_IDENTITY);
        requireNoLinks(marker);
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, cacheIdentity(runtimeHash));
        return true;
    }

    private static String cacheIdentity(String runtimeHash) {
        return runtimeHash + "\n" + System.getProperty("java.runtime.version", "")
                + "\n" + System.getProperty("java.vendor", "") + "\n" + System.getProperty("java.vm.name", "");
    }

    private static String normalizedWorldPath(String path) throws IOException {
        if (path == null || path.isBlank()) throw new IOException("缺少实际存档相对路径");
        Path relative = Path.of(path.replace('\\', '/')).normalize();
        if (relative.isAbsolute() || relative.startsWith("..") || relative.toString().isBlank()) {
            throw new IOException("非法实际存档路径");
        }
        return relative.toString().replace('\\', '/');
    }

    static boolean excluded(String relative, String world) {
        String lower = relative.toLowerCase(java.util.Locale.ROOT);
        String lowerWorld = world.toLowerCase(java.util.Locale.ROOT);
        if (lower.equals(lowerWorld) || lower.startsWith(lowerWorld + "/")) return true;
        return lower.equals("player-to-player") || lower.startsWith("player-to-player/")
                || lower.equals("logs") || lower.startsWith("logs/")
                || Set.of("server.properties", "eula.txt", "ops.json", "whitelist.json",
                "banned-players.json", "banned-ips.json", "usercache.json", "session.lock").contains(lower);
    }

    static void writeSettings(Path directory, Map<String, String> exported) throws IOException {
        requireNoLinks(directory.resolve("server.properties"));
        requireNoLinks(directory.resolve("eula.txt"));
        Properties properties = new Properties();
        exported.forEach((name, value) -> {
            if (WORLD_SETTINGS.contains(name) && value != null) properties.setProperty(name, value);
        });
        properties.setProperty("server-ip", "127.0.0.1");
        String localPort = exported.getOrDefault("p2p.local-port", "0");
        try {
            int port = Integer.parseInt(localPort);
            if (port < 0 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException invalid) {
            throw new IOException("本机计算实例端口非法");
        }
        properties.setProperty("server-port", localPort);
        // 玩家身份由已认证父子桥在登录时映射；独立服不能向公网接受未经桥接的连接。
        properties.setProperty("online-mode", "false");
        properties.setProperty("enforce-secure-profile", "false");
        properties.setProperty("enable-rcon", "false");
        properties.setProperty("enable-query", "false");
        properties.setProperty("white-list", "false");
        properties.setProperty("max-tick-time", "-1");
        try (var writer = Files.newBufferedWriter(directory.resolve("server.properties"))) {
            properties.store(writer, "P2P managed local computation server");
        }
        // 只沿用已成功启动的上游服务器所报告的同意状态；没有该事实时保持未同意。
        Files.writeString(directory.resolve("eula.txt"),
                "eula=" + Boolean.parseBoolean(exported.getOrDefault("eula", "false")) + "\n");
    }

    static void requireNoLinks(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent()) {
            imsng.player_to_player.util.ManagedPath.check(current);
        }
    }

    private static void move(Path from, Path to) throws IOException {
        RuntimeDirectoryMove.move(from, to);
    }

    /** 仅清理本次创建且已验证的暂存树，不跟随链接，不递归清理用户存档或旧运行目录。 */
    static void removeStaging(Path staging) throws IOException {
        Files.walkFileTree(staging, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                imsng.player_to_player.util.ManagedPath.check(dir, attrs);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
