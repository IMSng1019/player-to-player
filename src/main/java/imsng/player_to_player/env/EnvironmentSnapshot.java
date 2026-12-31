package imsng.player_to_player.env;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 已发布的不可变环境快照。
 * <p>
 * 清单对象本身不可变，{@code snapshotId} 等于完整清单的全局哈希；唯一可变状态是
 * 最后访问时间，它只用于旧版本回收，不参与内容一致性判定。
 */
public final class EnvironmentSnapshot {

    private final String snapshotId;
    private final EnvironmentManifest manifest;
    private final EnvironmentRouting routing;
    private final imsng.player_to_player.env.pack.PackPlan plan;
    private final long createdAtMillis;
    private final AtomicLong lastAccessMillis;
    private record RuntimeFiles(String world, String hash) { }
    private volatile RuntimeFiles runtimeFiles;

    public EnvironmentSnapshot(EnvironmentManifest manifest, long createdAtMillis) {
        this(manifest.globalHash(), manifest, createdAtMillis, createdAtMillis);
    }

    public EnvironmentSnapshot(String snapshotId, EnvironmentManifest manifest,
                               long createdAtMillis, long lastAccessMillis) {
        this(snapshotId, manifest, createdAtMillis, lastAccessMillis, null, null);
    }

    EnvironmentSnapshot(String snapshotId, EnvironmentManifest manifest, long createdAtMillis, long lastAccessMillis,
                        EnvironmentRouting routing, imsng.player_to_player.env.pack.PackPlan plan) {
        if (snapshotId == null || snapshotId.isBlank()) {
            throw new IllegalArgumentException("snapshotId 不能为空");
        }
        if (manifest == null || !snapshotId.equals(manifest.globalHash())) {
            throw new IllegalArgumentException("snapshotId 必须等于完整清单全局哈希");
        }
        this.snapshotId = snapshotId;
        this.manifest = manifest;
        this.routing = routing;
        this.plan = plan;
        this.createdAtMillis = createdAtMillis;
        this.lastAccessMillis = new AtomicLong(Math.max(createdAtMillis, lastAccessMillis));
    }

    /** 只有本机完成分端分析的中心快照能证明这两个角色可使用同一套世界逻辑。 */
    public boolean canSimulateAtCenter() {
        return plan != null && plan.canSimulateAtCenter();
    }

    /** 无法证明计算角色的历史快照只在显式启用自动兼容时回退，不能依据中转的副本推断。 */
    public String simulationRestriction(boolean automatic, boolean sharedDocuments) {
        return plan == null || plan.simulation() == null ? (automatic ? "missing_profile" : "")
                : plan.simulation().restriction(automatic, sharedDocuments);
    }

    public String snapshotId() {
        return snapshotId;
    }

    public EnvironmentManifest manifest() {
        return manifest;
    }

    /** 清单版本覆盖全部可下载数据。入组版本只覆盖启动文件及其分端，动态世界进度不推动换版。 */
    public String runtimeHash(String worldPath, java.util.Map<String, String> properties) {
        RuntimeFiles loaded = runtimeFiles;
        if (loaded == null || !loaded.world().equals(worldPath)) {
            String hash = routing == null ? EnvironmentRuntimeIdentity.hash(manifest, worldPath)
                    : imsng.player_to_player.util.Sha256.hex(
                            EnvironmentRuntimeIdentity.hash(view(ModPrefixResolver.Target.PRIMARY_CLIENT), worldPath)
                            + "\n" + EnvironmentRuntimeIdentity.hash(view(ModPrefixResolver.Target.SECONDARY_CLIENT), worldPath));
            loaded = new RuntimeFiles(worldPath, hash);
            runtimeFiles = loaded;
        }
        return imsng.player_to_player.util.Sha256.hex(loaded.hash() + "\n" + new java.util.TreeMap<>(properties));
    }

    /** 外部只能看到可供玩家使用的清单。私有文件在构建快照时已经剔除。 */
    public EnvironmentManifest view(ModPrefixResolver.Target target) {
        return EnvironmentRouting.view(manifest, routing, target);
    }

    boolean publicPath(String path) {
        return manifest.files().containsKey(path) && (routing != null || EnvironmentRouting.ordinary(path, null));
    }

    boolean allowsUpload(String path) {
        return !EnvironmentRouting.reserved(path) && (plan == null
                ? EnvironmentRouting.ordinary(path, ModPrefixResolver.Target.PRIMARY_CLIENT)
                : plan.roles(path).contains(ModPrefixResolver.Target.PRIMARY_CLIENT));
    }

    public long createdAtMillis() {
        return createdAtMillis;
    }

    public long lastAccessMillis() {
        return lastAccessMillis.get();
    }

    /** 网络线程读取清单或文件时刷新访问时间，保证慢速下载期间快照不会被回收。 */
    public void touch() {
        lastAccessMillis.set(System.currentTimeMillis());
    }
}
