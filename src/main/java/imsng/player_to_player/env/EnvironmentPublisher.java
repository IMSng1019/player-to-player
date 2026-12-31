package imsng.player_to_player.env;

import imsng.player_to_player.env.pack.PackPlan;
import imsng.player_to_player.env.pack.PackRules;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.Sha256;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static imsng.player_to_player.env.ModPrefixResolver.Target.*;

/**
 * 中心服独有的发布检查。元数据分析在原有快照后台线程串行执行，不在网络线程打开 JAR。
 * 监管角色由服主本机配置决定；不会接受中转端或申请下载的客户端提供的规则。
 */
public final class EnvironmentPublisher {
    private final PackRules rules;
    private final Set<String> enabledPacks;
    private final String loader;
    private final Path report;
    private final String worldPath;
    private PackPlan checked;
    private String fingerprint;

    public EnvironmentPublisher(PackRules rules, Set<String> enabledPacks, String loader, Path report) {
        this(rules, enabledPacks, loader, report, "world");
    }

    public EnvironmentPublisher(PackRules rules, Set<String> enabledPacks, String loader, Path report, String worldPath) {
        this.worldPath = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath);
        this.rules = rules;
        this.enabledPacks = Set.copyOf(enabledPacks);
        this.loader = loader;
        this.report = report;
    }

    PackPlan prepare(Path source, EnvironmentPathPolicy policy, boolean verify, Set<String> changes) throws IOException {
        if (checked != null && !verify && changes.stream().noneMatch(path ->
                path.equalsIgnoreCase("mods") || path.regionMatches(true, 0, "mods/", 0, 5))) return checked;
        // 先对根 JAR 比较真实摘要。配置连续回传或周期扫描时，库未变化就不重复展开嵌套模块。
        if (checked != null && unchanged(source, checked)) return checked;
        PackPlan plan = PackPlan.inspect(source, rules, policy, enabledPacks,
                EnumSet.of(SERVER, PRIMARY_CLIENT, SECONDARY_CLIENT), loader);
        if (report != null) HostEnvironment.writeReport(report, plan);
        plan.requireValid();
        HostEnvironment.verifyRunningCenter(plan);
        if (!unchanged(source, plan)) throw new IOException("分析期间模组目录发生变化，等待稳定版本");
        // 仅在本地仓库保存策略指纹。权限缩紧或模组归属变化后，不能通过旧快照继续读取已撤回文件。
        var scope = new ArrayList<Object>(List.of(new TreeMap<>(rules.pathOwners()),
                sorted(rules.pathRoles()), sorted(rules.modRoles()), new TreeMap<>(rules.packOwners()),
                new TreeSet<>(rules.lockstepMods()),
                rules.shareUnknownConfigs(), new TreeMap<>(rules.simulationScopes()), policy.exclusions(),
                plan.artifacts().entrySet().stream().map(item -> List.of(item.getKey(), item.getValue().sha256(),
                        new TreeSet<>(item.getValue().roles()))).toList()));
        // 没有启用设备网络的世界继续沿用旧指纹，避免升级空规则后失去旧快照的复用资格。
        if (!rules.simulationNetworks().isEmpty()) scope.add(rules.simulationNetworks().definitions());
        fingerprint = Sha256.hex(JsonUtil.GSON.toJson(scope));
        checked = plan;
        return plan;
    }

    private static Map<String, ?> sorted(Map<String, Set<ModPrefixResolver.Target>> value) {
        Map<String, Object> sorted = new TreeMap<>();
        value.forEach((name, targets) -> sorted.put(name, new TreeSet<>(targets)));
        return sorted;
    }

    private static boolean unchanged(Path root, PackPlan plan) throws IOException {
        Path folder = root.resolve("mods");
        ManagedPath.check(folder);
        if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) return plan.artifacts().isEmpty();
        int count = 0;
        try (var files = Files.newDirectoryStream(folder)) {
            for (var file : files) {
                String path = "mods/" + file.getFileName();
                if (!ClientEnvironmentCompatibility.candidate(path)) continue;
                ManagedPath.check(file);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isHidden(file)) continue;
                var artifact = plan.artifacts().get(path);
                if (artifact == null || !artifact.sha256().equals(Sha256.hexOfFile(file))) return false;
                count++;
            }
        }
        return count == plan.artifacts().size();
    }

    String fingerprint() { return fingerprint; }

    void verifyResources(EnvironmentSnapshot snapshot) throws IOException {
        if (enabledPacks.stream().anyMatch(name -> name.startsWith("file/")))
            EnvironmentPackAudit.verifyFiles(enabledPacks, worldPath, snapshot.view(PRIMARY_CLIENT));
        // 在快照发布线程预计算静态身份，避免首名玩家预检时在网络线程遍历大型清单。
        snapshot.runtimeHash(worldPath, Map.of());
    }

    /** 枚举后再核对实际物化的字节，禁止让相同文件名的新 JAR 继承旧角色。 */
    static void verify(PackPlan plan, Map<String, EnvironmentManifest.Entry> files) throws IOException {
        for (var item : plan.artifacts().entrySet()) {
            var artifact = item.getValue();
            boolean exposed = artifact.roles().contains(PRIMARY_CLIENT) || artifact.roles().contains(SECONDARY_CLIENT);
            var file = files.get(item.getKey());
            if (exposed != (file != null) || file != null && !artifact.sha256().equals(file.sha256()))
                throw new IOException("环境分端与实际模组文件不符 " + item.getKey());
        }
    }
}
