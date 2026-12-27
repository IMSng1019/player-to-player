package imsng.player_to_player.env.pack;

import imsng.player_to_player.env.ClientEnvironmentCompatibility;
import imsng.player_to_player.env.EnvironmentPathPolicy;
import imsng.player_to_player.env.ModPrefixResolver;
import imsng.player_to_player.env.ModPrefixResolver.Target;
import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.Sha256;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static imsng.player_to_player.env.ModPrefixResolver.Target.*;

/**
 * 一轮发布或一次本地启动共用的不可变分端结果。物理端只用于排除不兼容的角色，
 * 不能证明一个专用服务端模组可在玩家电脑上使用。显式角色永远不会因缺库而自动扩张。
 */
public final class PackPlan {
    public record Artifact(String id, String version, String environment, String sha256, Set<Target> roles, String reason) { }
    public record Pin(String version, String sha256) { }
    private static final Set<Target> ALL = Set.copyOf(EnumSet.allOf(Target.class));
    private static final Set<Target> HOSTS = Set.of(SERVER, PROXY_SERVER);
    private static final Set<String> CONFIG_ROOTS = Set.of("config", "defaultconfigs", "serverconfig");
    private final PackRules rules;
    private final EnvironmentPathPolicy policy;
    private final Map<String, Artifact> artifacts = new TreeMap<>();
    private final Map<String, Set<Target>> owners = new HashMap<>();
    private final Map<String, Set<Target>> byId = new TreeMap<>();
    private final Map<Target, Map<String, Pin>> pins = new EnumMap<>(Target.class);
    private final List<String> errors = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    public static PackPlan inspect(Path root, PackRules rules, EnvironmentPathPolicy policy,
                                   Set<String> enabledPacks) throws IOException {
        return inspect(root, rules, policy, enabledPacks, ALL, "0.19.3");
    }

    public static PackPlan inspect(Path root, PackRules rules, EnvironmentPathPolicy policy, Set<String> enabledPacks,
                                   Set<Target> validate, String loaderVersion) throws IOException {
        return new PackPlan(root, rules, policy, enabledPacks, validate, loaderVersion);
    }

    private PackPlan(Path root, PackRules rules, EnvironmentPathPolicy policy, Set<String> enabledPacks,
                     Set<Target> validate, String loaderVersion) throws IOException {
        this.rules = rules;
        this.policy = policy;
        var modules = new TreeMap<String, FabricPackage>();
        var mods = root.resolve("mods");
        ManagedPath.check(root);
        ManagedPath.check(mods);
        if (!Files.notExists(mods, LinkOption.NOFOLLOW_LINKS)) {
            try (var stream = Files.list(mods)) {
                for (var path : stream.sorted().toList()) {
                    String name = path.getFileName().toString();
                    String key = "mods/" + name;
                    if (!ClientEnvironmentCompatibility.candidate(key)) continue;
                    ManagedPath.check(path);
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isHidden(path)) continue;
                    String hash = Sha256.hexOfFile(path);
                    FabricPackage mod;
                    try {
                        mod = FabricPackage.read(path, hash);
                    } catch (IOException | RuntimeException failure) {
                        throw new IOException("无法解析 " + name + "，" + failure.getMessage(), failure);
                    }
                    if (mod == null) {
                        warnings.add(key + " 未声明 Fabric 模组，按普通依赖文件处理");
                        artifacts.put(key, new Artifact("", "", "*", hash,
                                restrict(key, ModPrefixResolver.targetsOf(name)), "普通库"));
                        continue;
                    }
                    modules.put(key, mod);
                    classify(key, name, mod);
                }
            }
        }
        var platform = RoleDependencies.platform(loaderVersion);
        Map<String, Map<Target, Pin>> versions = new TreeMap<>();
        for (Target target : Target.values()) {
            var roots = new ArrayList<FabricPackage>();
            modules.forEach((key, mod) -> {
                if (artifacts.get(key).roles().contains(target)) roots.add(mod);
            });
            // 中转可独立部署，中心安装库无需满足另一台机器的全部可选依赖。
            if (!validate.contains(target)) continue;
            for (String required : List.of("player_to_player", "fabric-api")) {
                if (byId.containsKey(required) && !byId.get(required).contains(target))
                    errors.add(target + " 缺少必装模组 " + required + "，请检查角色与排除表");
            }
            var resolved = new RoleDependencies(target, platform, errors, warnings).resolve(roots);
            var expected = new TreeMap<String, Pin>();
            resolved.forEach((id, mod) -> {
                Pin pin = new Pin(mod.version().getFriendlyString(), mod.hash());
                versions.computeIfAbsent(id, k -> new EnumMap<>(Target.class)).put(target, pin);
                if (rules.lockstepMods().contains(id)) expected.put(id, pin);
                byId.computeIfAbsent(id, k -> EnumSet.noneOf(Target.class)).add(target);
            });
            pins.put(target, Map.copyOf(expected));
        }
        for (var entry : versions.entrySet()) {
            if (new HashSet<>(entry.getValue().values()).size() <= 1) continue;
            String reason = entry.getKey() + " 跨端版本或内容不同 " + entry.getValue();
            if (rules.lockstepMods().contains(entry.getKey())) errors.add(reason);
            else warnings.add(reason);
        }
        if (validate.contains(PRIMARY_CLIENT)) {
            for (String id : rules.lockstepMods()) {
                if (!versions.containsKey(id)) errors.add("指定同版校验的模组不存在 " + id);
            }
            for (String pack : new TreeSet<>(enabledPacks)) {
                String owner = rules.packOwners().getOrDefault(pack, pack);
                Set<Target> usable = byId.get(owner);
                if (usable != null ? !usable.contains(PRIMARY_CLIENT) : rules.packOwners().containsKey(pack))
                    errors.add("已启用数据包 " + pack + " 缺少计算服模组 " + owner);
            }
        }
        for (String id : rules.pathOwners().values()) {
            if (!byId.containsKey(id)) warnings.add("路径所属模组未安装，不向玩家分发 " + id);
        }
        byId.forEach(this::owner);
    }

    private void classify(String key, String name, FabricPackage mod) {
        String id = mod.id(), version = mod.version().getFriendlyString();
        String selector = rules.modRoles().containsKey(id + "@" + version) ? id + "@" + version : id;
        Set<Target> explicit = rules.modRoles().get(selector);
        Set<Target> requested = explicit != null ? explicit : ModPrefixResolver.targetsOf(name);
        String reason = explicit != null ? "modRoles " + selector
                : ModPrefixResolver.hasPrefix(name) ? "文件名前缀" : "默认角色与物理端";
        var selected = EnumSet.noneOf(Target.class);
        for (Target target : requested) if (RoleDependencies.supports(mod.side(), target)) selected.add(target);
        if (explicit != null || ModPrefixResolver.hasPrefix(name)) {
            if (!selected.containsAll(requested)) {
                String message = key + " (" + id + ") 角色 " + requested + " 与物理端 " + mod.side() + " 不一致";
                if (selected.isEmpty() || explicit != null) errors.add(message);
                else warnings.add(message + "，按物理端收窄");
            }
        }
        Set<Target> roles = restrict(key, selected);
        if (!policy.includes(key)) reason += "，排除下发";
        artifacts.put(key, new Artifact(id, version, mod.side(), mod.hash(), roles, reason));
        byId.computeIfAbsent(id, k -> EnumSet.noneOf(Target.class)).addAll(roles);
        // 一些旧模组的配置沿用 JAR 的产品名而非 mod id。只去掉连续角色前缀和末尾数字版本。
        String stem = ModPrefixResolver.unprefixed(name.substring(0, name.length() - 4));
        owner(stem.replaceFirst("[-_][0-9].*$", ""), roles);
    }

    private Set<Target> restrict(String path, Set<Target> roles) {
        if (policy.includes(path)) return Set.copyOf(roles);
        return intersect(roles, HOSTS);
    }

    private static Set<Target> intersect(Set<Target> a, Set<Target> b) {
        var result = EnumSet.noneOf(Target.class);
        result.addAll(a);
        result.retainAll(b);
        return Set.copyOf(result);
    }

    private void owner(String name, Set<Target> roles) {
        if (name.isEmpty()) return;
        // 名称碰撞只保留共同权限。模糊推断不能给私有文件新增接收者。
        owners.merge(normalizedOwner(name), Set.copyOf(roles), PackPlan::intersect);
    }

    private static String normalizedOwner(String value) {
        return value.toLowerCase(Locale.ROOT).replace('-', '_');
    }

    /** 先检查强制排除和确切 JAR 归属，再按最长路径树匹配配置。目录边界必须为完整分段。 */
    public Set<Target> roles(String path) {
        String key = policy.normalize(path);
        var artifact = artifacts.get(key);
        if (artifact != null) return artifact.roles();
        if (!policy.includes(key)) return HOSTS;
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.startsWith("mods/") && (lower.contains("/.") || lower.endsWith(".disabled"))) return Set.of();
        for (String tree = lower; !tree.isEmpty();) {
            var assigned = rules.pathRoles().get(tree);
            if (assigned != null) return assigned;
            String owner = rules.pathOwners().get(tree);
            if (owner != null) return Set.copyOf(byId.getOrDefault(owner, Set.of()));
            int parent = tree.lastIndexOf('/');
            if (parent < 0) break;
            tree = tree.substring(0, parent);
        }
        if (lower.startsWith("mods/")) {
            // 未被发现的顶层候选可能是 Windows 隐藏文件。跨平台复制不能意外将其激活。
            if (ClientEnvironmentCompatibility.candidate(key)) return Set.of();
            Set<Target> selected = ModPrefixResolver.targetsOf(key.substring(key.lastIndexOf('/') + 1));
            int end = lower.indexOf('/', 5);
            var parent = end == -1 ? null : matchOwner(lower.substring(5, end));
            return parent == null ? Set.copyOf(selected) : intersect(selected, parent);
        }
        String world = policy.relativeInWorld(lower);
        String relative = world == null ? lower : world;
        int slash = relative.indexOf('/');
        String first = slash < 0 ? relative : relative.substring(0, slash);
        if (slash > 0 && (CONFIG_ROOTS.contains(first) || world != null && first.equals("data"))) {
            int end = relative.indexOf('/', slash + 1);
            String file = relative.substring(slash + 1, end < 0 ? relative.length() : end);
            var found = matchOwner(file);
            if (found != null) return found;
            if (CONFIG_ROOTS.contains(first) && !rules.shareUnknownConfigs()) return HOSTS;
        } else if (!Set.of("assets", "datapacks", "resourcepacks", "libraries", "versions", "kubejs",
                "scripts", "resources", "mods", "world", "saves", "data", "config", "serverconfig").contains(first)) {
            // 仅以独立目录或世界根配置推断归属，不解析启动 JAR 的文件名，也不误伤同名数据包。
            if (slash > 0 || world != null) {
                var found = matchOwner(first);
                if (found != null) return found;
            }
        }
        return ALL;
    }

    private Set<Target> matchOwner(String file) {
        String stem = normalizedOwner(file);
        // 逐级移除后缀，优先完整名称，兼容 foo-common.toml、foo-server.json、foo/ 等布局。
        while (!stem.isEmpty()) {
            var found = owners.get(stem);
            if (found != null) return found;
            int last = Math.max(stem.lastIndexOf('.'), stem.lastIndexOf('_'));
            if (last < 0) break;
            stem = stem.substring(0, last);
        }
        return null;
    }

    public Map<String, Artifact> artifacts() { return Collections.unmodifiableMap(artifacts); }
    public Map<String, Pin> pins(Target role) { return pins.getOrDefault(role, Map.of()); }
    public List<String> errors() { return List.copyOf(errors); }
    public List<String> warnings() { return List.copyOf(warnings); }

    public void requireValid() throws IOException {
        if (!errors.isEmpty()) throw new IOException("环境分端校验失败（" + errors.size() + " 项）" +
                String.join("；", errors.subList(0, Math.min(errors.size(), 10))));
    }
}
