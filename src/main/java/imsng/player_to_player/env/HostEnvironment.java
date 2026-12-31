package imsng.player_to_player.env;

import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.env.ModPrefixResolver.Target;
import imsng.player_to_player.env.pack.PackPlan;
import imsng.player_to_player.env.pack.PackRules;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import static imsng.player_to_player.env.ModPrefixResolver.Target.*;

/**
 * 本机宿主和分发源分离。启动工具在 Fabric 发现前选择 JAR，preLaunch 只做二次核验。
 * 不在运行中卸载容器或修改 Loader 内部集合，不给已应用的 Mixin 制造虚假的卸载状态。
 */
record HostEnvironment(Path root, Target role, PackPlan plan, EnvironmentPathPolicy policy, String simulationReason) {
    private static volatile Map<String, ClientEnvironmentCompatibility.LoadedMod> centerMods;

    static HostEnvironment inspect(Path game, String loader, boolean allRoles) throws IOException {
        Path root = game.toAbsolutePath().normalize();
        EnvironmentDirectoryTransaction.validateRoot(root);
        P2PPaths paths = new P2PPaths(root);
        EnvironmentDirectoryTransaction.validateRoot(paths.root());
        Path settings = paths.globalConfig();
        ManagedPath.check(settings);
        Target role = SERVER;
        // 无配置时预览新建中心的默认值；现有文件缺字段则保留旧版策略。检查工具始终只读总配置。
        boolean automatic = true, single = false, shared = false;
        var exclusions = new ArrayList<String>();
        if (!Files.notExists(settings, LinkOption.NOFOLLOW_LINKS)) {
            try {
                var config = JsonUtil.parseObject(Files.readString(settings));
                automatic = JsonUtil.getBoolean(config, "automaticCompatibility", false);
                single = JsonUtil.getBoolean(config, "singleComputeGroup", false);
                shared = JsonUtil.getBoolean(config, "sharedWorldDocuments", false);
                String mode = JsonUtil.getString(config, "mode", "");
                if (mode.equalsIgnoreCase("proxy_server")) role = PROXY_SERVER;
                else if (!mode.equalsIgnoreCase("server")) throw new IOException("专用服务器模式必须是 server 或 proxy_server");
                if (config.has("nonEnvironmentPaths") && !config.get("nonEnvironmentPaths").isJsonNull())
                    config.getAsJsonArray("nonEnvironmentPaths").forEach(value -> exclusions.add(value.getAsString()));
            } catch (RuntimeException invalid) {
                throw new IOException("无法读取本机节点模式或排除表，保留原配置", invalid);
            }
        }
        Path properties = root.resolve("server.properties");
        ManagedPath.check(properties);
        if (Files.isRegularFile(properties, LinkOption.NOFOLLOW_LINKS)) {
            var settingsFile = new Properties();
            try (var reader = Files.newBufferedReader(properties)) { settingsFile.load(reader); }
            String world = settingsFile.getProperty("level-name","world");
            exclusions.addAll(EnvironmentPathPolicy.worldMetadataExclusions(root,root.resolve(world)));
        }
        var rules = PackRules.load(paths.environmentRules());
        var policy = EnvironmentPathPolicy.create(exclusions);
        var roles = allRoles ? EnumSet.allOf(Target.class) : role == SERVER
                ? EnumSet.of(SERVER, PRIMARY_CLIENT, SECONDARY_CLIENT) : EnumSet.of(PROXY_SERVER);
        var plan = PackPlan.inspect(root, rules, policy, Set.of(), roles, loader);
        var suggestions = plan.suggestClientRoles(root, roles, loader);
        writeReport(paths.environmentReport(), plan, suggestions);
        try {
            plan.requireValid();
        } catch (IOException invalid) {
            if (suggestions.isEmpty()) throw invalid;
            throw new IOException(invalid.getMessage() + "。已在 environment-report.json 的 suggestedRules 中生成"
                    + "经依赖校验的分端建议。请先核对是否可向玩家分发，当前配置未改变。", invalid);
        }
        String reason = single ? "configured" : plan.simulation() == null ? ""
                : plan.simulation().restriction(automatic, shared);
        return new HostEnvironment(root, role, plan, policy, reason);
    }

    /** 服主主动检查时列出将参与分端的路径，不复制 JAR、配置和世界数据，也不新建正式快照。 */
    void preview() throws IOException {
        var inventory = EnvironmentSnapshotStore.Inventory.scan(root, policy, Set.of());
        var files = new TreeMap<String, Set<Target>>();
        var blocked = new TreeSet<String>();
        for (var item : inventory.files().entrySet()) {
            var key = item.getKey();
            var roles = new TreeSet<>(plan.roles(key));
            files.put(key, roles);
            if (EnvironmentRouting.reserved(key)) blocked.add(key);
            if (roles.contains(PRIMARY_CLIENT) || roles.contains(SECONDARY_CLIENT)) {
                try { EnvironmentSecrets.check(key, item.getValue()); }
                catch (EnvironmentSecrets.PrivateConfig privateFile) { blocked.add(key); }
            }
        }
        for (String directory : inventory.emptyDirectories()) {
            if (EnvironmentRouting.reserved(directory)) blocked.add(directory);
            files.put(directory + "/", new TreeSet<>(plan.roles(directory)));
        }
        Path report = new P2PPaths(root).environmentFilesReport();
        ManagedPath.check(report);
        ManagedPath.check(report.resolveSibling(report.getFileName() + ".tmp"));
        JsonUtil.writeFileAtomic(report, Map.of("files", files, "blocked", blocked));
        if (!blocked.isEmpty()) throw new IOException("以下配置可能包含凭据或占用保留路径，请先处理 " + blocked);
        EnvironmentRouting.project(plan, inventory.files().keySet(), inventory.emptyDirectories());
    }

    static void writeReport(Path report, PackPlan plan) throws IOException {
        writeReport(report, plan, Map.of());
    }

    private static void writeReport(Path report, PackPlan plan, Map<String, List<String>> suggestions) throws IOException {
        ManagedPath.check(report.getParent());
        ManagedPath.check(report);
        ManagedPath.check(report.resolveSibling(report.getFileName() + ".tmp"));
        Map<String, Object> result = new TreeMap<>();
        result.put("artifacts", plan.artifacts());
        result.put("errors", plan.errors());
        result.put("warnings", plan.warnings());
        if (!suggestions.isEmpty()) result.put("suggestedRules", Map.of("modRoles", suggestions));
        if (plan.simulation() != null) result.put("simulation", plan.simulation());
        if (!plan.networks().isEmpty()) result.put("simulationNetworks", plan.networks().definitions());
        JsonUtil.writeFileAtomic(report, result);
    }

    /**
     * 清单的哈希同时包含文件名和内容。另一次启动若改了 JAR 会使用另一目录，运行中的
     * 旧进程可继续持有自己的文件。只复用完整相同的副本；意外文件不自动删除。
     */
    synchronized Path install(Target target) throws IOException {
        Map<String, EnvironmentManifest.Entry> entries = new TreeMap<>();
        for (var item : plan.artifacts().entrySet()) {
            if (!item.getValue().roles().contains(target)) continue;
            String name = item.getKey().substring("mods/".length());
            EnvironmentDirectoryTransaction.validateRelativePath(name);
            Path source = root.resolve(item.getKey());
            ManagedPath.check(source);
            entries.put(name, new EnvironmentManifest.Entry(item.getValue().sha256(), Files.size(source)));
        }
        var manifest = new EnvironmentManifest(entries);
        var directory = new P2PPaths(root).roleMods(target, manifest.globalHash());
        EnvironmentDirectoryTransaction.validateRoot(directory);
        Files.createDirectories(directory.getParent());
        Path lock = directory.resolveSibling("install.lock");
        ManagedPath.check(lock);
        try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS); var lease = channel.lock()) {
            EnvironmentDirectoryTransaction.recover(directory);
            if (!Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                EnvironmentDirectoryTransaction.verify(directory, manifest);
                return directory;
            }
            try (var staging = new EnvironmentDirectoryTransaction()) {
                Path stage = staging.stage(directory, manifest);
                for (String name : entries.keySet()) {
                    Path file = root.resolve("mods").resolve(name);
                    ManagedPath.check(file.getParent());
                    ManagedPath.check(file);
                    Files.copy(file, stage.resolve(name), LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
                }
                // commit 逐个检查目标文件的实际 SHA-256 后才给调用者返回可启动目录。
                staging.commit();
            }
        }
        return directory;
    }

    void verify(Map<String, ClientEnvironmentCompatibility.LoadedMod> loaded) throws IOException {
        verify(plan, role, loaded);
    }

    static void verify(PackPlan plan, Target target,
                       Map<String, ClientEnvironmentCompatibility.LoadedMod> loaded) throws IOException {
        var expected = new TreeMap<>(plan.pins(target));
        for (var artifact : plan.artifacts().values()) {
            if (!artifact.id().isEmpty() && artifact.roles().contains(target))
                expected.put(artifact.id(), new PackPlan.Pin(artifact.version(), artifact.sha256()));
        }
        var issues = new ArrayList<String>();
        expected.forEach((id, pin) -> {
            var actual = loaded.get(id);
            if (actual == null || !pin.version().equals(actual.version()) || !pin.sha256().equals(actual.sha256()))
                issues.add("缺失或内容不符 " + id);
        });
        for (var mod : loaded.values()) {
            if (mod.nested() || mod.developmentOnly() || Set.of("fabricloader", "minecraft", "java").contains(mod.id())) continue;
            if (!expected.containsKey(mod.id())) issues.add("额外加载 " + mod.id());
        }
        if (!issues.isEmpty()) throw new IOException(target + " 的实际模组与分端清单不一致，" +
                String.join("，", issues.subList(0, Math.min(10, issues.size()))) +
                "。请从游戏目录执行 java -jar mods/<金织发行包>.jar launch，按角色重新生成目录并启动。");
    }

    /** 在游戏创建世界之前阻止错误目录继续启动。计算子进程由自己的 IPC 和清单屏障管理。 */
    static void verifyStartup(FabricLoader loader) {
        if (loader.isDevelopmentEnvironment() || !System.getProperty("p2p.worker.session", "").isBlank()) return;
        try {
            var version = loader.getModContainer("fabricloader").orElseThrow().getMetadata().getVersion().getFriendlyString();
            var host = inspect(loader.getGameDir(), version, false);
            var loaded = FabricRuntimeMods.capture().mods();
            host.verify(loaded);
            if (host.role == SERVER) centerMods = loaded;
        } catch (IOException error) {
            throw new IllegalStateException("宿主环境预检失败，" + error.getMessage(), error);
        }
    }

    /** 运行中的中心不能把磁盘上的新版 JAR 当成其当前已加载版本发布。 */
    static void verifyRunningCenter(PackPlan plan) throws IOException {
        var installed = centerMods;
        if (installed != null) verify(plan, SERVER, installed);
    }
}
