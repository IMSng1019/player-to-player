package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.env.restart.RestartTask.ProcessIdentity;
import imsng.player_to_player.env.restart.RestartTaskStore;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * 隔离渲染实例的安装、复用与回收。世界锁串行化不同游戏进程的安装和回收；
 * 安装进程身份保护从选择目录到发布重启任务的空窗，任务接力覆盖助手和子 JVM。
 * 旧版本没有归属证据的实例、手动启动过的目录和未完成的重启任务全部保留。
 */
public final class ClientRuntimeCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/client-runtime");
    private static final String MANUAL = ".p2p-manual";
    private static final String INSTALLING = ".p2p-installing.json";
    private static final String GUIDE = "P2P-启动说明.txt";
    private static final String NAME = "[0-9a-f]{16}-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private ClientRuntimeCache() { }

    /**
     * 普通启动器提供的纯客户端模组视为玩家选择。托管目录只能继承上一轮安装记录中
     * 由本机明确加入、且当前路径和字节仍吻合的条目。旧版无来源记录时宁可不继承，
     * 不能让上一个服的渲染模组跟进新服。文件名本身不能证明来源。
     */
    public static Map<String, Path> portableJars(Path game, Map<String, Path> loaded) throws IOException {
        Path root = game.toAbsolutePath().normalize();
        if (!ClientLocalSettings.isRuntimeLayout(root)) return Map.copyOf(loaded);
        EnvironmentDirectoryTransaction.validateRoot(root);
        Path record = root.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE);
        if (!Files.isRegularFile(record, NOFOLLOW_LINKS) || Files.size(record) > 32L * 1024 * 1024) return Map.of();
        try {
            var json = JsonUtil.parseObject(Files.readString(record));
            if (!json.has("localClientMods") || !root.getParent().getFileName().toString()
                    .equals(json.get("instance").getAsString()))
                return Map.of();
            EnvironmentManifest manifest = EnvironmentManifest.fromJson(json.getAsJsonObject("manifest"));
            if (!manifest.globalHash().equals(json.get("manifestHash").getAsString())) return Map.of();
            var local = new java.util.HashMap<String, Path>();
            for (var value : json.getAsJsonArray("localClientMods")) {
                String id = value.getAsString();
                Path source = loaded.get(id);
                String name = "mods/client-local-" + id + ".jar";
                var entry = manifest.files().get(name);
                if (source == null || entry == null || !id.matches("[a-z][a-z0-9_-]{1,63}")
                        || !root.resolve(name).equals(source.toAbsolutePath().normalize())) continue;
                EnvironmentDirectoryTransaction.validateManifestPath(root, name);
                if (matches(source, entry)) local.put(id, source);
            }
            return Map.copyOf(local);
        } catch (RuntimeException invalid) {
            LOGGER.warn("启动记录损坏，本次不继承该实例的客户端模组");
            return Map.of();
        }
    }

    public static synchronized Path install(Path worldFolder, Path currentGame, String hash, boolean automatic,
                                           EnvironmentManifest manifest, Map<String, Path> sources,
                                           Function<Path, String> guide) throws IOException {
        return install(worldFolder, currentGame, hash, automatic, manifest, sources, Set.of(), guide);
    }

    public static synchronized Path install(Path worldFolder, Path currentGame, String hash, boolean automatic,
                                           EnvironmentManifest manifest, Map<String, Path> sources,
                                           Set<String> localMods, Function<Path, String> guide) throws IOException {
        Path world = worldFolder.toAbsolutePath().normalize();
        Path root = P2PPaths.clientRuntimes(world);
        if (!hash.matches("[0-9a-f]{64}")) throw new IOException("渲染环境版本无效");
        EnvironmentDirectoryTransaction.validateRoot(root);
        Files.createDirectories(root);
        try (var channel = openLock(root); var held = channel.lock()) {
            if (automatic) {
                try {
                    Path reused = reuse(world, currentGame.toAbsolutePath().normalize(), hash, manifest, localMods);
                    if (reused != null) return reused;
                } catch (IOException | RuntimeException failure) {
                    LOGGER.warn("客户端实例无法安全复用，将独立安装", failure);
                }
            }
            Path instance = root.resolve(hash.substring(0, 16) + "-" + UUID.randomUUID());
            Path game = instance.resolve("game");
            Files.createDirectory(instance);
            try {
                Files.createDirectory(game);
                // 先落盘清单，再写大文件。意外退出留下的半套目录可依据清单回收，
                // 只有最后原子改名才对启动校验和复用逻辑可见。
                Path pending = instance.resolve(INSTALLING);
                reserve(pending, hash, manifest, localMods);
                for (String name : manifest.emptyDirectories()) {
                    EnvironmentDirectoryTransaction.validateManifestPath(game, name);
                    Files.createDirectories(game.resolve(name));
                }
                for (var item : manifest.files().entrySet()) {
                    String name = item.getKey();
                    EnvironmentDirectoryTransaction.validateManifestPath(game, name);
                    Path target = game.resolve(name);
                    Path source = sources.get(name);
                    if (source == null || !Files.isRegularFile(source, NOFOLLOW_LINKS))
                        throw new IOException("无效的客户端安装源: " + name);
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                    if (!matches(target, item.getValue())) throw new IOException("安装后环境校验失败: " + name);
                }
                ClientLocalSettings.prepare(world, currentGame, game);
                Files.writeString(game.resolve(GUIDE), guide.apply(game), StandardOpenOption.CREATE_NEW);
                if (!automatic) Files.createFile(instance.resolve(MANUAL));
                Files.move(pending, instance.resolve(ClientRuntimeStartup.MANIFEST_FILE),
                        StandardCopyOption.ATOMIC_MOVE);
                return game;
            } catch (IOException | RuntimeException failure) {
                // 仅限本次独占创建、尚未返回给游戏或重启器的目录，禁止据名称递归清理历史实例。
                try { EnvironmentDirectoryTransaction.deleteTree(instance); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }
    }

    private static FileChannel openLock(Path root) throws IOException {
        return FileChannel.open(root.resolve(".install.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, NOFOLLOW_LINKS);
    }

    /** 原子发布启动清单，并将当前进程登记为本次启动的安装方。 */
    private static void reserve(Path file, String hash, EnvironmentManifest manifest, Set<String> localMods) throws IOException {
        Path instance = file.getParent();
        JsonObject record = new JsonObject();
        record.addProperty("runtimeHash", hash);
        record.addProperty("instance", instance.getFileName().toString());
        record.addProperty("manifestHash", manifest.globalHash());
        record.add("manifest", manifest.toJson());
        record.add("localClientMods", JsonUtil.PRETTY.toJsonTree(new java.util.TreeSet<>(localMods)));
        ProcessIdentity self = ProcessIdentity.of(ProcessHandle.current());
        record.addProperty("installerPid", self.pid());
        record.addProperty("installerStartedAt", self.startedAt());
        Path temp = Files.createTempFile(instance, ".reserve-", ".tmp");
        try {
            Files.writeString(temp, JsonUtil.PRETTY.toJson(record));
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temp, file,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temp); }
    }

    private static Path reuse(Path world, Path current, String hash, EnvironmentManifest wanted,
                              Set<String> localMods) throws IOException {
        Set<Path> reserved = new RestartTaskStore(world.getParent()).protectedDirectories();
        try (var paths = Files.newDirectoryStream(P2PPaths.clientRuntimes(world), hash.substring(0, 16) + "-*")) {
            for (Path instance : paths) {
                Path game = instance.resolve("game");
                Path record = instance.resolve(ClientRuntimeStartup.MANIFEST_FILE);
                EnvironmentManifest installed = available(record, current, reserved, hash);
                if (installed == null || !installed.globalHash().equals(wanted.globalHash())) continue;
                if (!reusable(game, wanted, world)) continue;
                reserve(record, hash, wanted, localMods);
                ClientLocalSettings.prepare(world, current, game);
                LOGGER.info("复用已校验的独立客户端实例");
                return game;
            }
        }
        return null;
    }

    private static boolean reusable(Path game, EnvironmentManifest wanted, Path world) throws IOException {
        for (String name : wanted.emptyDirectories()) {
            EnvironmentDirectoryTransaction.validateManifestPath(game, name);
            if (!Files.isDirectory(game.resolve(name), NOFOLLOW_LINKS)) return false;
        }
        for (var item : wanted.files().entrySet()) {
            EnvironmentDirectoryTransaction.validateManifestPath(game, item.getKey());
            if (!matches(game.resolve(item.getKey()), item.getValue())) return false;
        }
        // 清单外的模组、配置和未归档的个人选项均不能被复用覆盖。
        for (String directory : Set.of("mods", "config")) {
            Path start = game.resolve(directory);
            if (Files.notExists(start, NOFOLLOW_LINKS)) continue;
            try (var paths = Files.walk(start)) {
                for (var iterator = paths.iterator(); iterator.hasNext();) {
                    Path path = iterator.next();
                    if (Files.isSymbolicLink(path)) return false;
                    if (Files.isDirectory(path, NOFOLLOW_LINKS)) continue;
                    if (!wanted.files().containsKey(game.relativize(path).toString().replace('\\', '/'))) return false;
                }
            }
        }
        Path settings = world.resolve("client-settings");
        EnvironmentDirectoryTransaction.validateRoot(settings);
        try (var paths = Files.newDirectoryStream(game)) {
            for (Path path : paths) {
                if (Files.isSymbolicLink(path)) return false;
                String name = path.getFileName().toString();
                if (!ClientLocalSettings.isLocalPath(name)) continue;
                Path saved = settings.resolve(name);
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || !Files.isRegularFile(saved, NOFOLLOW_LINKS)
                        || Files.mismatch(saved, path) != -1) return false;
            }
        }
        return true;
    }

    private static boolean matches(Path file, EnvironmentManifest.Entry wanted) throws IOException {
        return Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == wanted.size()
                && Sha256.hexOfFile(file).equals(wanted.sha256());
    }

    /** 只能在本世界内的受托管实例成功登录后触发，不能以 CLIENT_STARTED 代替。 */
    public static synchronized void afterLogin(Path worldFolder, Path currentGame) throws IOException {
        Path world = worldFolder.toAbsolutePath().normalize();
        Path current = currentGame.toAbsolutePath().normalize();
        if (!ClientLocalSettings.belongsToWorld(world, current)) return;
        Path root = P2PPaths.clientRuntimes(world);
        EnvironmentDirectoryTransaction.validateRoot(root);
        try (var channel = openLock(root); var held = channel.lock();
             var paths = Files.newDirectoryStream(root)) {
            Set<Path> reserved = new RestartTaskStore(world.getParent()).protectedDirectories();
            for (Path instance : paths) {
                Path record = instance.resolve(ClientRuntimeStartup.MANIFEST_FILE);
                if (Files.notExists(record, NOFOLLOW_LINKS)) record = instance.resolve(INSTALLING);
                EnvironmentManifest installed = available(record, current, reserved, null);
                if (installed == null) continue;
                Path game = instance.resolve("game");
                try {
                    // 只删仍与安装清单逐字节一致的依赖，保留手改文件、配置、截图、存档等。
                    for (var item : installed.files().entrySet()) {
                        String name = item.getKey();
                        if (!name.endsWith(".jar") || !(name.startsWith("mods/") || name.startsWith("libraries/")
                                || name.startsWith("versions/") || name.startsWith(".fabric/server/")
                                || !name.contains("/"))) continue;
                        EnvironmentDirectoryTransaction.validateManifestPath(game, name);
                        Path file = game.resolve(name);
                        if (matches(file, item.getValue())) Files.delete(file);
                    }
                    // Loader 的重映射及预处理目录仅包含可再生派生缓存，保留其他 .fabric 内容。
                    for (String name : Set.of(".fabric/remappedJars", ".fabric/processedMods")) {
                        EnvironmentDirectoryTransaction.validateManifestPath(game, name);
                        Path cache = game.resolve(name);
                        if (!Files.isDirectory(cache, NOFOLLOW_LINKS)) continue;
                        try (var tree = Files.walk(cache)) {
                            for (Path path : tree.toList()) {
                                if (Files.isRegularFile(path, NOFOLLOW_LINKS)
                                        && path.getFileName().toString().endsWith(".jar")) {
                                    EnvironmentDirectoryTransaction.validateRoot(path.getParent());
                                    Files.delete(path);
                                }
                            }
                        }
                    }
                    Files.delete(record);
                } catch (IOException failed) { LOGGER.warn("旧客户端实例暂未回收", failed); }
            }
        }
    }

    /** 清单文件不是删除授权。实例布局、进程身份及重启记录必须全部独立通过验证。 */
    private static EnvironmentManifest available(Path record, Path current, Set<Path> reserved, String hash) {
        Path instance = record.getParent();
        Path game = instance.resolve("game");
        String name = instance.getFileName().toString();
        try {
            if (!name.matches(NAME) || game.equals(current) || reserved.contains(game)
                    || !Files.isDirectory(instance, NOFOLLOW_LINKS) || !Files.isDirectory(game, NOFOLLOW_LINKS)
                    || !Files.notExists(instance.resolve(MANUAL), NOFOLLOW_LINKS)
                    || !Files.isRegularFile(record, NOFOLLOW_LINKS) || Files.size(record) > 32L * 1024 * 1024)
                return null;
            EnvironmentDirectoryTransaction.validateRoot(game);
            var json = JsonUtil.parseObject(Files.readString(record));
            String version = json.get("runtimeHash").getAsString();
            if (!version.matches("[0-9a-f]{64}") || !name.startsWith(version.substring(0, 16))
                    || (hash != null && !hash.equals(version))) return null;
            ProcessIdentity owner = new ProcessIdentity(json.get("installerPid").getAsLong(),
                    json.get("installerStartedAt").getAsLong());
            if (owner.alive() || !name.equals(json.get("instance").getAsString())) return null;
            EnvironmentManifest manifest = EnvironmentManifest.fromJson(json.getAsJsonObject("manifest"));
            return manifest.globalHash().equals(json.get("manifestHash").getAsString()) ? manifest : null;
        } catch (IOException | RuntimeException invalid) { return null; }
    }

    /** 玩家手动为启动器配置的实例可能有额外用途，永久退出自动复用和清理。 */
    static synchronized void recordManualLaunch(Path game) throws IOException {
        if (!game.endsWith("game") || game.getParent() == null || game.getParent().getParent() == null) return;
        Path root = game.getParent().getParent();
        if (!root.endsWith("client-runtime") || !game.getParent().getFileName().toString().matches(NAME)) return;
        EnvironmentDirectoryTransaction.validateRoot(game);
        try (var channel = openLock(root); var held = channel.lock()) {
            if (Files.isRegularFile(game.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE), NOFOLLOW_LINKS)
                    && Files.notExists(game.getParent().resolve(MANUAL), NOFOLLOW_LINKS))
                Files.createFile(game.getParent().resolve(MANUAL));
        }
    }
}
