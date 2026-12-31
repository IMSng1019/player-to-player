package imsng.player_to_player.env;

import imsng.player_to_player.env.ModPrefixResolver.Target;
import imsng.player_to_player.env.pack.PackPlan;
import imsng.player_to_player.env.pack.SimulationNetworks;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static imsng.player_to_player.env.ModPrefixResolver.Target.*;

/**
 * 快照只含可交给玩家的字节。两个角色都需要的条目没有额外标记，差异表本身作为一个
 * 受摘要保护的文件进入中转缓存，角色改变即使不改动原文件也会得到新 snapshotId。
 * 差异表不进入游戏目录，避免计算服更换专用模组时让渲染客户端无谓重启。
 */
record EnvironmentRouting(Set<String> primaryOnly, Set<String> renderOnly) {
    static final String INDEX = ".p2p-environment-roles.json";
    static final String LOCKS = ".p2p-environment-locks.json";
    static final int MAX_INDEX_BYTES = 32 << 20;

    static boolean reserved(String name) {
        int slash = name.indexOf('/');
        String root = slash < 0 ? name : name.substring(0, slash);
        return root.equalsIgnoreCase(INDEX) || root.equalsIgnoreCase(LOCKS)
                || root.equalsIgnoreCase(SimulationNetworks.FILE);
    }

    static EnvironmentRouting project(PackPlan plan, Set<String> files, Set<String> dirs) throws IOException {
        Set<String> primary = new TreeSet<>(), render = new TreeSet<>();
        Map<String, String> portable = new HashMap<>();
        for (var paths : List.of(files, dirs)) {
            for (var it = paths.iterator(); it.hasNext();) {
                String key = it.next();
                if (reserved(key)) throw new IOException("源目录占用了环境保留路径 " + key);
                var roles = plan.roles(key);
                boolean worker = roles.contains(PRIMARY_CLIENT);
                boolean client = roles.contains(SECONDARY_CLIENT);
                if (!worker && !client) {
                    it.remove();
                    continue;
                }
                EnvironmentDirectoryTransaction.validateRelativePath(key);
                String old = portable.put(key.toLowerCase(Locale.ROOT), key);
                if (old != null) throw new IOException("环境路径在大小写不敏感的文件系统上冲突 " + key + " / " + old);
                if (worker && !client) primary.add(key);
                if (client && !worker) render.add(key);
            }
        }
        return new EnvironmentRouting(Collections.unmodifiableSet(primary), Collections.unmodifiableSet(render));
    }

    byte[] encode() throws IOException {
        byte[] bytes = JsonUtil.GSON.toJson(this).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_INDEX_BYTES) throw new IOException("角色分发索引超过 32 MiB");
        return bytes;
    }

    static EnvironmentRouting read(Path blob, EnvironmentManifest manifest) throws IOException {
        var entry = manifest.files().get(INDEX);
        if (entry.size() > MAX_INDEX_BYTES || Files.size(blob) != entry.size())
            throw new IOException("环境角色索引长度异常");
        byte[] bytes = Files.readAllBytes(blob);
        if (!entry.sha256().equals(Sha256.hex(bytes))) throw new IOException("环境角色索引摘要不符");
        try {
            var parsed = JsonUtil.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), EnvironmentRouting.class);
            var roles = new EnvironmentRouting(Set.copyOf(parsed.primaryOnly), Set.copyOf(parsed.renderOnly));
            if (!Collections.disjoint(roles.primaryOnly, roles.renderOnly)) throw new IOException("角色索引矛盾");
            for (var paths : List.of(roles.primaryOnly, roles.renderOnly)) {
                for (String name : paths) {
                    if (reserved(name) || (!manifest.files().containsKey(name) && !manifest.emptyDirectories().contains(name)))
                        throw new IOException("角色索引引用了未知路径");
                }
            }
            return roles;
        } catch (RuntimeException invalid) {
            throw new IOException("环境角色索引无效", invalid);
        }
    }

    /** null 只代表主、副的公开并集。控制服和中转本地角色不能通过网络枚举。 */
    boolean accepts(String name, Target target) {
        if (target == null) return true;
        if (INDEX.equals(name)) return false;
        if (SimulationNetworks.FILE.equals(name)) return target == PRIMARY_CLIENT;
        return switch (target) {
            case PRIMARY_CLIENT -> !renderOnly.contains(name);
            case SECONDARY_CLIENT -> !primaryOnly.contains(name);
            default -> false;
        };
    }

    static boolean ordinary(String path, Target target) {
        if (target != null && target != PRIMARY_CLIENT && target != SECONDARY_CLIENT) return false;
        if (SimulationNetworks.FILE.equals(path)) return target == null || target == PRIMARY_CLIENT;
        if (!path.startsWith("mods/")) return true;
        var roles = ModPrefixResolver.targetsOf(path.substring(path.lastIndexOf('/') + 1));
        return target == null ? roles.contains(PRIMARY_CLIENT) || roles.contains(SECONDARY_CLIENT) : roles.contains(target);
    }

    static EnvironmentManifest view(EnvironmentManifest manifest, EnvironmentRouting routing, Target target) {
        if (routing != null && target == null) return manifest;
        var files = new TreeMap<>(manifest.files());
        var dirs = new TreeSet<>(manifest.emptyDirectories());
        for (var paths : List.of(files.keySet(), dirs)) {
            paths.removeIf(path -> !(routing == null ? ordinary(path, target) : routing.accepts(path, target)));
        }
        if (files.size() == manifest.files().size() && dirs.size() == manifest.emptyDirectories().size()) return manifest;
        return new EnvironmentManifest(files, dirs);
    }
}
