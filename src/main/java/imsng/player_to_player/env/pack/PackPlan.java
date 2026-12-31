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
    public record Artifact(String id, String version, String environment, String sha256, Set<Target> roles, String reason) {
        public Artifact {
            // Set.copyOf 的遍历次序不保证跨 JVM 一致。报告按角色声明顺序输出，便于逐次核对差异。
            roles = roles.isEmpty() ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(roles));
        }
    }
    public record Pin(String version, String sha256) { }
    private static final Set<Target> ALL = Set.copyOf(EnumSet.allOf(Target.class));
    private static final Set<Target> HOSTS = Set.of(SERVER, PROXY_SERVER);
    private static final java.util.regex.Pattern PLAYER_DOCUMENT = java.util.regex.Pattern.compile(
            "(?:^|/)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}(?:/|\\.[^/]+$|$)");
    private static final Set<String> CONFIG_ROOTS = Set.of("config", "defaultconfigs", "serverconfig");
    private static final Set<String> SHARED_ROOTS = Set.of("assets", "datapacks", "resourcepacks", "libraries",
            "versions", "kubejs", "scripts", "resources", "mods", "world", "saves", "data", "config", "serverconfig");
    private static final Set<Target> SERVER_SIDE = Set.of(SERVER, PROXY_SERVER, PRIMARY_CLIENT);
    private final PackRules rules;
    private final EnvironmentPathPolicy policy;
    private final Map<String, Artifact> artifacts = new TreeMap<>();
    /** 文件名前缀与纯图形包完全相斥时只记录候选，绝不在发布或安装计划中改变分端。 */
    private final Map<String, String> clientOnlyConflicts = new TreeMap<>();
    private final Map<String, Set<Target>> owners = new HashMap<>();
    private final Map<String, Set<Target>> byId = new TreeMap<>();
    private final Map<Target, Map<String, Pin>> pins = new EnumMap<>(Target.class);
    private final List<String> errors = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private final boolean canSimulateAtCenter;
    private final SimulationProfile simulation;

    public static PackPlan inspect(Path root, PackRules rules, EnvironmentPathPolicy policy,
                                   Set<String> enabledPacks) throws IOException {
        return inspect(root, rules, policy, enabledPacks, ALL, "0.19.3");
    }

    /** 玩家自选模组和中心下发的包合并后，须在退出旧进程前再次核对整套依赖。
     * 这里只查看即将写入 mods 的实际文件，不能重复按名称剔除服主已通过 ID 分配的组件。 */
    public static void validateRenderFiles(Map<String, Path> files, String loaderVersion) throws IOException {
        var roots = new ArrayList<FabricPackage>();
        for (var entry : new TreeMap<>(files).entrySet()) {
            if (!ClientEnvironmentCompatibility.candidate(entry.getKey())) continue;
            Path jar = entry.getValue();
            ManagedPath.check(jar);
            var mod = FabricPackage.read(jar, Sha256.hexOfFile(jar));
            if (mod != null && RoleDependencies.supports(mod.side(), SECONDARY_CLIENT)) roots.add(mod);
        }
        var issues = new ArrayList<String>();
        new RoleDependencies(SECONDARY_CLIENT, RoleDependencies.platform(loaderVersion), issues, new ArrayList<>())
                .resolve(roots);
        if (!issues.isEmpty()) throw new IOException("渲染端安装依赖不完整，请核对本机辅助模组和整合包。"
                + String.join("；", issues.subList(0, Math.min(issues.size(), 5))));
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
        SimulationProfile profile = null;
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
            if (target == PRIMARY_CLIENT) profile = SimulationProfile.inspect(artifacts, resolved, rules);
            var expected = new TreeMap<String, Pin>();
            resolved.forEach((id, mod) -> {
                Pin pin = new Pin(mod.version().getFriendlyString(), mod.hash());
                versions.computeIfAbsent(id, k -> new EnumMap<>(Target.class)).put(target, pin);
                if (rules.lockstepMods().contains(id)) expected.put(id, pin);
                byId.computeIfAbsent(id, k -> EnumSet.noneOf(Target.class)).add(target);
            });
            pins.put(target, Map.copyOf(expected));
        }
        // 无人时让中心打开完整世界，相当于把同一存档交给另一套服务端。逐个比较实际解析到的
        // 模组 ID、版本和内容，包括内嵌依赖。仅渲染或中转端使用的模块两边都为空，不影响演算。
        this.simulation = profile;
        boolean compared = validate.contains(SERVER) && validate.contains(PRIMARY_CLIENT);
        var different = new ArrayList<String>();
        for (var entry : versions.entrySet()) {
            var roles = entry.getValue();
            if (compared && !Objects.equals(roles.get(SERVER), roles.get(PRIMARY_CLIENT)))
                different.add(entry.getKey());
            if (new HashSet<>(roles.values()).size() <= 1) continue;
            String reason = entry.getKey() + " 跨端版本或内容不同 " + entry.getValue();
            if (rules.lockstepMods().contains(entry.getKey())) errors.add(reason);
            else warnings.add(reason);
        }
        canSimulateAtCenter = compared && different.isEmpty();
        if (!different.isEmpty())
            warnings.add("中心与计算服的模组不同，暂停无人接管，在线计算和票据交还不受影响。请核对 "
                    + String.join("、", different));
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
        // 已撤回模组可能留下私有配置。仍存在的服主声明必须继续生效，不能回退到未知配置共享。
        rules.modRoles().forEach((selector, targets) -> {
            String id = selector.split("@", 2)[0];
            if (!byId.containsKey(id)) {
                owner(id, intersect(targets, HOSTS));
                warnings.add("未找到规则指定的模组，继续保留其私有配置 " + selector);
            }
        });
        byId.forEach(this::owner);
    }

    private void classify(String key, String name, FabricPackage mod) {
        String id = mod.id(), version = mod.version().getFriendlyString();
        String selector = rules.modRoles().containsKey(id + "@" + version) ? id + "@" + version : id;
        Set<Target> explicit = rules.modRoles().get(selector);
        // 服主只批准了某个版本、但文件已被升级时不能默默扩大到全部角色。
        if (explicit == null && rules.modRoles().keySet().stream().anyMatch(entry -> entry.startsWith(id + "@"))) {
            errors.add("模组 " + id + " " + version + " 未命中指定版本的分端规则");
            explicit = Set.of();
        }
        String stem = ModPrefixResolver.unprefixed(name.substring(0, name.length() - 4));
        if (explicit == null && ModPrefixResolver.hasPrefix(stem.toLowerCase(Locale.ROOT))) {
            errors.add(key + " 疑似角色前缀大小写错误，请用小写前缀或按 ID 指定角色");
            explicit = Set.of();
        }
        Set<Target> requested = explicit != null ? explicit : ModPrefixResolver.targetsOf(name);
        String reason = explicit != null ? "modRoles " + selector
                : ModPrefixResolver.hasPrefix(name) ? "文件名前缀" : "默认角色与物理端";
        var selected = EnumSet.noneOf(Target.class);
        for (Target target : requested) if (RoleDependencies.supports(mod.side(), target)) selected.add(target);
        if (explicit != null || ModPrefixResolver.hasPrefix(name)) {
            if (!selected.containsAll(requested)) {
                String message = key + " (" + id + ") 角色 " + requested + " 与物理端 " + mod.side() + " 不一致";
                if (selected.isEmpty() && explicit == null && mod.side().equals("client") && policy.includes(key)
                        && !version.isBlank() && version.length() <= 128 && version.chars().noneMatch(Character::isISOControl))
                    clientOnlyConflicts.put(key, id + "@" + version);
                if (selected.isEmpty() || explicit != null) errors.add(message);
                else warnings.add(message + "，按物理端收窄");
            }
        }
        Set<Target> roles = restrict(key, selected);
        if (!policy.includes(key)) reason += "，排除下发";
        artifacts.put(key, new Artifact(id, version, mod.side(), mod.hash(), roles, reason));
        byId.computeIfAbsent(id, k -> EnumSet.noneOf(Target.class)).addAll(roles);
        // 一些旧模组的配置沿用 JAR 的产品名而非 mod id。只去掉连续角色前缀和末尾数字版本。
        owner(stem.replaceFirst("[-_][0-9].*$", ""), roles);
    }

    private Set<Target> restrict(String path, Set<Target> roles) {
        String key = path.toLowerCase(Locale.ROOT);
        // 对顶层 JAR，路径规则只能进一步缩小 ID/前缀的集合，不能给私有 JAR 增加接收者。
        var limit = rules.pathRoles().getOrDefault(key, rules.pathRoles().get("mods"));
        var selected = limit == null ? Set.copyOf(roles) : intersect(roles, limit);
        if (limit != null && !limit.isEmpty() && selected.isEmpty() && !roles.isEmpty())
            errors.add("文件路径与模组角色冲突 " + path);
        return policy.includes(path) ? selected : intersect(selected, HOSTS);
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
        // KubeJS 的启动脚本两端都需要。仅按其明确区分的目录分发物理端专用脚本。
        if (lower.equals("kubejs/server_scripts") || lower.startsWith("kubejs/server_scripts/")) return SERVER_SIDE;
        if (lower.equals("kubejs/client_scripts") || lower.startsWith("kubejs/client_scripts/")) return Set.of(SECONDARY_CLIENT);
        String world = policy.relativeInWorld(lower);
        // 独立玩家数据目录的第一段往往是 UUID，不能从文件名推断其拥有者。
        // 除了上方管理员显式指定的角色，绝不把这棵树当作公共配置分享。
        if (world != null && (world.equals("player-mod-data") || world.startsWith("player-mod-data/")))
            return Set.of(SERVER);
        // 文件布局没有统一约定。其它模组以玩家 UUID 命名的独立档也默认私有。
        // 数据包中同名的资源是静态资产，管理员上方的显式归属仍有最高优先级。
        if (world != null && !world.startsWith("datapacks/") && !world.startsWith("serverconfig/")
                && PLAYER_DOCUMENT.matcher(world).find()) return Set.of(SERVER);
        if (world != null && imsng.player_to_player.env.SavedDataPaths.sharedVanilla(world)) return SERVER_SIDE;
        String data = world == null ? null : imsng.player_to_player.env.SavedDataPaths.dataPath(world);
        String relative = data != null ? data : world == null ? lower : world;
        int slash = relative.indexOf('/');
        String first = slash < 0 ? relative : relative.substring(0, slash);
        if (slash > 0 && (CONFIG_ROOTS.contains(first) || world != null && first.equals("data"))) {
            int end = relative.indexOf('/', slash + 1);
            String file = relative.substring(slash + 1, end < 0 ? relative.length() : end);
            var found = matchOwner(file);
            if (found != null) return found;
            if (!rules.shareUnknownConfigs()) return HOSTS;
            if (data != null) return SERVER_SIDE;
        } else if (!SHARED_ROOTS.contains(first)) {
            // 仅以独立目录或世界根配置推断归属，不解析启动 JAR 的文件名，也不误伤同名数据包。
            if (slash > 0 || world != null) {
                var found = matchOwner(first);
                if (found != null) return found;
                if (world != null && slash < 0 && first.endsWith(".dat"))
                    return rules.shareUnknownConfigs() ? SERVER_SIDE : HOSTS;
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

    /** 仅表示解析出的服务端模组一致。外部服务、自建配置和脚本的语义仍需服主验证。 */
    public boolean canSimulateAtCenter() { return canSimulateAtCenter; }
    public SimulationProfile simulation() { return simulation; }
    public SimulationNetworks networks() { return rules.simulationNetworks(); }

    public Map<String, Artifact> artifacts() { return Collections.unmodifiableMap(artifacts); }
    public Map<String, Pin> pins(Target role) { return pins.getOrDefault(role, Map.of()); }
    public List<String> errors() { return List.copyOf(errors); }
    public List<String> warnings() { return List.copyOf(warnings); }

    /**
     * 离线检查才执行第二轮解析。只给物理客户端唯一可选角色的、按文件名前缀误分端的构建
     * 提供按版本限定的建议。服务端模组的实际运行节点不唯一，不能猜它应由哪台机器执行。
     * 要一起检查所有候选，防止两件互相依赖的客户端模组被误判为缺库。规则、工件和原错误不改。
     */
    public Map<String, List<String>> suggestClientRoles(Path root, Set<Target> validate, String loaderVersion)
            throws IOException {
        if (clientOnlyConflicts.isEmpty() || !validate.contains(SERVER) || !validate.contains(SECONDARY_CLIENT))
            return Map.of();
        var names = new HashSet<String>();
        var duplicates = new HashSet<String>();
        for (var artifact : artifacts.values()) if (!names.add(artifact.id())) duplicates.add(artifact.id());
        var proposed = new TreeMap<>(rules.modRoles());
        var result = new TreeMap<String, List<String>>();
        for (var entry : clientOnlyConflicts.entrySet()) {
            if (duplicates.contains(artifacts.get(entry.getKey()).id())) return Map.of();
            if (proposed.putIfAbsent(entry.getValue(), Set.of(SECONDARY_CLIENT)) != null) return Map.of();
            result.put(entry.getValue(), List.of("client"));
        }
        var trial = new PackRules(Map.copyOf(proposed), rules.pathRoles(), rules.pathOwners(), rules.packOwners(),
                rules.lockstepMods(), rules.shareUnknownConfigs(), rules.simulationScopes(), rules.simulationNetworks());
        var next = inspect(root, trial, policy, Set.of(), validate, loaderVersion);
        if (!next.errors.isEmpty() || !next.artifacts.keySet().equals(artifacts.keySet())) return Map.of();
        for (var item : artifacts.entrySet()) {
            var actual = next.artifacts.get(item.getKey());
            var expected = item.getValue();
            // 重新解析期间文件变化、路径限制或其他组件角色发生连带改变时，拒绝给出过期建议。
            if (!actual.sha256().equals(expected.sha256()) || !actual.roles().equals(
                    clientOnlyConflicts.containsKey(item.getKey()) ? Set.of(SECONDARY_CLIENT) : expected.roles()))
                return Map.of();
        }
        return Collections.unmodifiableMap(result);
    }

    public void requireValid() throws IOException {
        if (!errors.isEmpty()) throw new IOException("环境分端校验失败（" + errors.size() + " 项）" +
                String.join("；", errors.subList(0, Math.min(errors.size(), 10))));
    }
}
