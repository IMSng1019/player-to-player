package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.HashMap;
import java.util.Map;

/**
 * 同一张地图会被多个组重复采样。原版 isDirty 在普通存盘后会清空，不能用它判断上次同步后是否变化。
 * 使用实例身份和标脏次数缓存独立副本，并在冻结与每十秒强制重读，覆盖绕过标脏的扩展代码。
 */
public final class DocumentSnapshots {
    public interface Versioned {
        long player_to_player$dataVersion();
    }

    private record Sample(SavedData source, long revision, int tick, CompoundTag state) { }
    private final Map<String, Sample> cache = new HashMap<>();

    CompoundTag read(String key, SavedData data, int tick, boolean force) {
        long revision = data instanceof Versioned value ? value.player_to_player$dataVersion() : -1;
        Sample old = cache.get(key);
        if (!force && revision >= 0 && old != null && old.source == data && old.revision == revision
                && tick - old.tick >= 0 && tick - old.tick < 200) return old.state;
        CompoundTag snapshot = DocumentMerge.canonical(key, data.save(new CompoundTag()));
        if (old != null && old.state.equals(snapshot)) snapshot = old.state;
        cache.put(key, new Sample(data, revision, tick, snapshot));
        return snapshot;
    }
}
