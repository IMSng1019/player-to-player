package imsng.player_to_player.env.pack;

import imsng.player_to_player.env.ModPrefixResolver.Target;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

/**
 * 发布前检查。顶层容器是必选项，JAR 内的候选按 ID、提供的别名和版本约束选择。
 * 不为满足依赖自行扩大下载范围。真实 Loader 仍是启动时的最终裁决者。
 */
final class RoleDependencies {
    private final Target role;
    private final List<String> errors;
    private final List<String> warnings;
    private final Map<String, List<FabricPackage>> options = new TreeMap<>();
    private final Map<String, Version> platform;
    private final Set<String> nestedHashes = new HashSet<>();
    private int attempts;

    /** Loader 自己也可以内嵌库。读取当前实际 API 所在的发行文件一次，不能把某个版本的
     * MixinExtras 写死成永远存在的内置 ID。运行环境与被检查的版本不同时不冒充该版本。 */
    private static final class LoaderLibraries {
        private static final FabricPackage ROOT = load();

        private static FabricPackage load() {
            try {
                var source = Version.class.getProtectionDomain().getCodeSource();
                if (source == null || !"file".equals(source.getLocation().getProtocol())) return null;
                var path = Path.of(source.getLocation().toURI());
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
                return FabricPackage.read(path, imsng.player_to_player.util.Sha256.hexOfFile(path));
            } catch (IOException | java.net.URISyntaxException | RuntimeException unavailable) {
                // 非标准开发类路径不一定有独立的 Loader JAR，仍由显式依赖满足检查。
                return null;
            }
        }
    }

    static Map<String, Version> platform(String loader) {
        try {
            return Map.of("minecraft", Version.parse("1.20.4"), "java",
                    Version.parse(Integer.toString(Runtime.version().feature())), "fabricloader", Version.parse(loader));
        } catch (VersionParsingException invalid) {
            throw new IllegalArgumentException("基础运行时版本无效", invalid);
        }
    }

    RoleDependencies(Target role, Map<String, Version> platform, List<String> errors, List<String> warnings) {
        this.role = role;
        this.platform = platform;
        this.errors = errors;
        this.warnings = warnings;
        var loader = LoaderLibraries.ROOT;
        if (loader != null && loader.id().equals("fabricloader")
                && loader.version().compareTo(platform.get("fabricloader")) == 0)
            loader.children().forEach(this::offer);
    }

    static boolean supports(String side, Target target) {
        return side.equals("*") || side.equals(target == Target.SECONDARY_CLIENT ? "client" : "server");
    }

    private void offer(FabricPackage nested) {
        if (!supports(nested.side(), role) || !nestedHashes.add(nested.hash())) return;
        options.computeIfAbsent(nested.id(), k -> new ArrayList<>()).add(nested);
        for (String alias : nested.provides()) options.computeIfAbsent(alias, k -> new ArrayList<>()).add(nested);
        nested.children().forEach(this::offer);
    }

    private static final class Selection {
        final Map<String, FabricPackage> selected = new LinkedHashMap<>();
        final Map<String, FabricPackage> providers = new HashMap<>();

        Selection() { }
        Selection(Selection other) {
            selected.putAll(other.selected);
            providers.putAll(other.providers);
        }

        String register(FabricPackage mod) {
            var duplicate = providers.get(mod.id());
            if (duplicate != null) return mod.id() + " 已由 " + duplicate.id() + " 提供";
            for (String alias : mod.provides()) {
                if (providers.containsKey(alias)) return alias + " 已由 " + providers.get(alias).id() + " 提供";
            }
            selected.put(mod.id(), mod);
            providers.put(mod.id(), mod);
            for (String alias : mod.provides()) providers.put(alias, mod);
            return null;
        }
    }

    Map<String, FabricPackage> resolve(Collection<FabricPackage> roots) {
        var fixed = new Selection();
        for (var mod : roots) {
            String conflict = fixed.register(mod);
            if (conflict != null) errors.add(role + " 重复模组或别名 " + mod.id() + "，" + conflict);
            mod.children().forEach(this::offer);
        }
        // 相同版本再次按摘要排序，结果不依赖文件系统枚举顺序。
        options.values().forEach(entries -> entries.sort(Comparator.comparing(FabricPackage::version)
                .reversed().thenComparing(FabricPackage::hash)));
        var problems = new LinkedHashSet<String>();
        Selection result = solve(fixed, 0, problems);
        if (result == null) {
            for (String issue : problems) errors.add(role + " " + issue);
            return fixed.selected;
        }
        // 未被强制依赖的内嵌模块可由 Loader 舍弃。按可兼容的最高版本记录候选，仅用于提示或显式同版检查。
        for (var entry : options.entrySet()) {
            if (result.providers.containsKey(entry.getKey())) continue;
            for (var item : entry.getValue()) {
                if (!entry.getKey().equals(item.id())) continue;
                var trial = new Selection(result);
                if (trial.register(item) != null) continue;
                Selection accepted = solve(trial, 0, new LinkedHashSet<>());
                if (accepted != null) { result = accepted; break; }
            }
        }
        for (var mod : result.selected.values()) {
            for (var dep : mod.dependencies()) {
                if (!dep.kind().equals("recommends") && !dep.kind().equals("conflicts")) continue;
                Version found = version(result, dep.id());
                if (dep.kind().equals("conflicts") == (found != null && dep.accepts(found)))
                    warnings.add(role + " " + describe(mod, dep, found));
            }
        }
        return result.selected;
    }

    private Version version(Selection selected, String id) {
        FabricPackage found = selected.providers.get(id);
        return found == null ? platform.get(id) : found.version();
    }

    private static String describe(FabricPackage owner, FabricPackage.Dependency dep, Version found) {
        return owner.id() + " " + dep.kind() + " " + dep.id() + " " + dep.expressions()
                + (found == null ? "，此端缺少依赖" : "，实际为 " + found.getFriendlyString());
    }

    /**
     * 单一候选直接入队，多个候选才分支。低版本能满足全部约束时不会因为先看见高版本就误报。
     * 限制分支数及栈深，避免异常描述长时间占用发布线程。
     */
    private Selection solve(Selection result, int depth, Set<String> problems) {
        if (depth > 128 || ++attempts > 8192) {
            problems.add("内嵌依赖组合过多，需整理重复库");
            return null;
        }
        while (true) {
            Map<String, List<FabricPackage>> required = new LinkedHashMap<>();
            for (var mod : result.selected.values()) {
                for (var dep : mod.dependencies()) {
                    boolean hard = dep.kind().equals("depends");
                    if (!hard && !dep.kind().equals("breaks")) continue;
                    Version found = version(result, dep.id());
                    if (found != null) {
                        if (dep.accepts(found) != hard) problems.add(describe(mod, dep, found));
                    } else if (hard) {
                        var possible = required.computeIfAbsent(dep.id(),
                                key -> new ArrayList<>(options.getOrDefault(key, List.of())));
                        possible.removeIf(candidate -> !dep.accepts(candidate.version()));
                        if (possible.isEmpty()) problems.add(describe(mod, dep, null));
                    }
                }
            }
            if (!problems.isEmpty()) return null;
            if (required.isEmpty()) return result;
            boolean advanced = false;
            for (var choices : required.values()) {
                if (choices.size() != 1) continue;
                FabricPackage next = choices.get(0);
                if (result.selected.containsKey(next.id()) && result.selected.get(next.id()).equals(next)) continue;
                String conflict = result.register(next);
                if (conflict != null) {
                    problems.add(conflict);
                    return null;
                }
                advanced = true;
            }
            if (advanced) continue;
            var group = required.entrySet().stream().min(Comparator.comparingInt(e -> e.getValue().size())).orElseThrow();
            for (var candidate : group.getValue()) {
                var trial = new Selection(result);
                var conflict = trial.register(candidate);
                if (conflict != null) { problems.add(conflict); continue; }
                var branch = new LinkedHashSet<String>();
                Selection choice = solve(trial, depth + 1, branch);
                if (choice != null) return choice;
                problems.addAll(branch);
                if (attempts > 8192) break;
            }
            problems.add("无法同时满足 " + group.getKey() + " 的全部依赖条件");
            return null;
        }
    }
}
