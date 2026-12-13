package imsng.player_to_player.metadata;

import imsng.player_to_player.world.WorldIdentity;
import imsng.player_to_player.world.WorldIdentityMarker;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Objects;
import java.util.UUID;

/**
 * 中心存档与日志的配对。停服最后一次提交生成随机标记，由原版最终保存写入 level.dat。
 * 每次启动在 WAL 锚点内清除正常结束标志。异常退出时优先采用已确认的日志，只有配对成功
 * 且上次正常结束，才允许把离线字段修改带入新版本。绝不以最后修改时间猜测存档先后。
 */
public final class MetadataRecovery {
    static final String DISK_TOKEN = "player_to_player:save";
    private static final String TOKEN = "__p2pSaveId";
    private static final String CLEAN = "__p2pClean";

    private MetadataRecovery() { }

    /** 在打开区块日志、注册表和网络之前完成恢复，冲突不能触发旧状态对新存档的写入。 */
    public static MetadataStore open(MinecraftServer server, WorldIdentityMarker marker, Path directory) throws IOException {
        Path root = server.getWorldPath(LevelResource.ROOT);
        CompoundTag disk = MetadataOriginalData.take(root);
        CompoundTag live = MetadataRuntime.capture(server);
        MetadataOriginalData.preserve(live, disk);
        CompoundTag tag = new CompoundTag();
        tag.put("Data", live);
        String worldId = WorldIdentity.ofLevelData(tag).orElseThrow(() -> new IOException("无法确定元数据世界身份"));
        MetadataLineage lineage = new MetadataLineage(UUID.fromString(marker.instanceId), marker.recoveryId);
        MetadataStore store = MetadataStore.open(directory.resolve(worldId), worldId, live,
                (previous, exists) -> reconcile(previous, exists, disk, live, lineage, marker.preferJournal));
        try {
            CompoundTag data = store.snapshot().data();
            MetadataRuntime.apply(server, data);
            server.getWorldData().overworldData().setGameTime(data.getLong("Time"));
            MetadataRuntime.setCommittedData(server, data);
            MetadataOriginalData.allowSaves(root);
            return store;
        } catch (RuntimeException failure) {
            try { store.close(); } catch (IOException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    static void seal(CompoundTag data) {
        data.putString(TOKEN, UUID.randomUUID().toString());
        data.putBoolean(CLEAN, true);
    }

    static void stamp(CompoundTag level, CompoundTag committed) {
        level.remove(DISK_TOKEN);
        if (committed.contains(TOKEN, Tag.TAG_STRING)) level.putString(DISK_TOKEN, committed.getString(TOKEN));
    }

    static CompoundTag reconcile(CompoundTag previous, boolean exists, CompoundTag disk, CompoundTag live,
                                 MetadataLineage lineage, boolean preferJournal) throws IOException {
        boolean legacy = !previous.contains(MetadataLineage.INSTANCE) && !previous.contains(MetadataLineage.RECOVERY);
        if (exists && !legacy && !lineage.equals(MetadataLineage.require(previous))) {
            throw new IOException("日志所属实例或恢复代次不匹配，请恢复配套备份或明确从世界重新导入");
        }
        if (preferJournal && !exists) throw new IOException("没有可供恢复的元数据日志");
        if (disk.contains(DISK_TOKEN)) validateToken(disk.getString(DISK_TOKEN));
        if (exists && !preferJournal) {
            if (!Objects.equals(previous.get(TOKEN), disk.get(DISK_TOKEN)))
                throw conflict(lineage, "存档与日志的保存标记不一致");
            // 旧协议从未记录正常停服。字段一致时可直接升级，否则无法区分回档与崩溃。
            if (legacy) {
                for (String key : previous.getAllKeys()) {
                    var owner = MetadataFieldPolicy.ownership(key);
                    if ((owner == MetadataAdapter.Ownership.COORDINATOR
                            || owner == MetadataAdapter.Ownership.LOCAL_CLOCK
                            || owner == MetadataAdapter.Ownership.SIMULATION_GROUP)
                            && !Objects.equals(previous.get(key), disk.get(key)))
                        throw conflict(lineage, "旧版日志与原存档字段冲突 " + key);
                }
            }
        }
        boolean offline = exists && !preferJournal && !legacy && previous.getBoolean(CLEAN);
        CompoundTag result = exists ? previous.copy() : live.copy();
        // 只按完整顶层字段替换，允许离线删除自定义字段和 Boss 条目。启动字段取当前成功
        // 加载的原版对象，避免旧格式生成器、已移除的数据包或版本标记重新进入快照。
        HashSet<String> keys = new HashSet<>(previous.getAllKeys());
        keys.addAll(live.getAllKeys());
        keys.addAll(disk.getAllKeys());
        for (String key : keys) {
            if (key.startsWith("__p2p") || key.equals(DISK_TOKEN) || key.equals("Player")) continue;
            var owner = MetadataFieldPolicy.ownership(key);
            if (owner == MetadataAdapter.Ownership.STARTUP) {
                replace(result, key, live);
            } else if (offline && !Objects.equals(disk.get(key), previous.get(key))) {
                // 原版在加载阶段会用 server.properties 重设默认模式或难度，显式离线修改优先。
                replace(result, key, disk.contains(key) ? disk : live);
            }
        }
        if (exists && legacy) MetadataOriginalData.preserve(result, live);
        result.remove("Player");
        result.remove(DISK_TOKEN);
        if (disk.contains(DISK_TOKEN)) result.putString(TOKEN, disk.getString(DISK_TOKEN));
        else result.remove(TOKEN);
        result.putBoolean(CLEAN, false);
        lineage.putInto(result);
        return result;
    }

    private static void replace(CompoundTag destination, String key, CompoundTag source) {
        if (source.contains(key)) destination.put(key, Objects.requireNonNull(source.get(key)).copy());
        else destination.remove(key);
    }

    private static void validateToken(String value) throws IOException {
        try {
            if (UUID.fromString(value).toString().equals(value)) return;
        } catch (IllegalArgumentException ignored) {
            // 包含私有键但值不合法，不应将损坏的标记当成旧版本。
        }
        throw new IOException("level.dat 中的保存标记格式错误");
    }

    private static IOException conflict(MetadataLineage lineage, String reason) {
        return new IOException(reason + "。请备份 world 和 player-to-player，恢复配套备份，或将一行指令写入 "
                + "player-to-player/recovery.txt 后重启。保留日志用 use-journal " + lineage.instanceId()
                + "，隔离所有旧运行状态并从完整世界回档用 restore-world " + lineage.instanceId());
    }
}
