package imsng.player_to_player.server;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 服主可以把若干模组进度目录声明为单组写入。已有快照批次屏障负责串行化实际写盘，
 * 此表只记录每棵配置子树的写者任期，不持有组表锁做磁盘 IO，不授予额外路径权限。
 * 代次由 GroupTable.primaryAuthority 提供，组被撤销后即使同一 UUID 重登也会失效。
 */
final class EnvironmentWriters {
    private record Owner(UUID id, BooleanSupplier current) { }
    private final List<String> roots;
    private final Map<String, Owner> owners = new HashMap<>();

    EnvironmentWriters(List<String> configured) {
        // 父树与子树同时配置时取父树，防止两个写者分别获得相互重叠的一部分。
        roots = configured.stream().map(path -> path.toLowerCase(Locale.ROOT))
                .distinct().sorted(Comparator.comparingInt(String::length)).toList();
    }

    synchronized String write(String path, UUID id, BooleanSupplier current, boolean tail, Supplier<String> operation) {
        if (!tail && !current.getAsBoolean()) return "not_primary";
        if (roots.isEmpty()) return operation.get();
        String key = path.toLowerCase(Locale.ROOT);
        for (String root : roots) {
            if (!key.equals(root) && !key.startsWith(root + "/")) continue;
            Owner owner = owners.get(root);
            if (owner != null && !owner.current().getAsBoolean()) {
                owners.remove(root);
                owner = null;
            }
            // 沿用现有 conflict 回执，旧主和普通主端都会保存确切的本地冲突文件。
            if (owner != null && !owner.id().equals(id)) return "conflict";
            String status = operation.get();
            // 相同字节重试、写入失败或合并收尾均不能抢占新任期。
            if (!tail && owner == null && status.equals("applied")) owners.put(root, new Owner(id, current));
            return status;
        }
        return operation.get();
    }
}
