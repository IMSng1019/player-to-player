package imsng.player_to_player.group;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 单个维度、主线程专用。相邻列并不一定在同一 tick 完成最后一次写回，移动过的实体可能
 * 同时存在于两个不同时间的快照中。索引不改写输入 NBT，避免影响上传中的快照和重试。
 */
public final class EntityColumnIndex {
    private record Column(long key, long tick, CompoundTag tag) {}

    private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
    private final Map<UUID, Column> owners = new HashMap<>();

    public boolean containsKey(long key) {
        return columns.containsKey(key);
    }

    public CompoundTag put(long key, CompoundTag tag, long tick, Predicate<UUID> live) {
        CompoundTag old = remove(key);
        Column column = new Column(key, tick, tag);
        columns.put(key, column);
        if (tag != null) visit(tag.getList("Entities", Tag.TAG_COMPOUND), id -> {
            // 原版已入世（包括隐藏分区）的实体优先。两份休眠列则按同一世界时间线
            // 上的 LastUpdate 判定，时间相同按列坐标打破平局，不依赖网络抵达顺序。
            if (live.test(id)) return;
            Column previous = owners.get(id);
            if (previous == null || tick > previous.tick || tick == previous.tick && key < previous.key) {
                owners.put(id, column);
            }
        });
        return old;
    }

    public CompoundTag remove(long key) {
        Column old = columns.remove(key);
        if (old == null || old.tag == null) return null;
        // 只摘除当前版本的索引。较新列移交出去后，不能让旧列里的副本重新复活。
        visit(old.tag.getList("Entities", Tag.TAG_COMPOUND), id -> owners.remove(id, old));
        return old.tag;
    }

    private static void visit(ListTag list, Consumer<UUID> visitor) {
        for (var raw : list) {
            var entity = (CompoundTag) raw;
            if (entity.hasUUID("UUID")) visitor.accept(entity.getUUID("UUID"));
            if (entity.contains("Passengers")) visit(entity.getList("Passengers", Tag.TAG_COMPOUND), visitor);
        }
    }

    public boolean accepts(long key, UUID id) {
        Column owner = owners.get(id);
        if (owner != null) return owner.key == key;
        Column column = columns.get(key);
        // 旧版存档可能没有 UUID，由原版解码时分配。只对未建索引的少量实体复查原标签，
        // 区分新分配的标识和另一列已释放的旧副本。
        return column != null && column.tag != null
                && !contains(column.tag.getList("Entities", Tag.TAG_COMPOUND), id);
    }

    private static boolean contains(ListTag list, UUID id) {
        for (var raw : list) {
            var entity = (CompoundTag) raw;
            if (entity.hasUUID("UUID") && entity.getUUID("UUID").equals(id)) return true;
            if (entity.contains("Passengers") && contains(entity.getList("Passengers", Tag.TAG_COMPOUND), id))
                return true;
        }
        return false;
    }

    public CompoundTag read(long key, Predicate<UUID> live) {
        Column column = columns.get(key);
        if (column == null || column.tag == null) return null;
        return filter(column.tag, id -> owners.get(id) == column && !live.test(id));
    }

    static CompoundTag filter(CompoundTag tag, Predicate<UUID> keep) {
        var entities = tag.getList("Entities", Tag.TAG_COMPOUND);
        var retained = filterTree(entities, keep);
        if (retained == entities) return tag;
        if (retained.isEmpty()) return null;
        var copy = tag.copy();
        copy.put("Entities", retained);
        return copy;
    }

    /** 遇到重复节点只剥离该节点。保留其余乘客及嵌套乘客，未冲突的树复用原标签。 */
    private static ListTag filterTree(ListTag list, Predicate<UUID> keep) {
        ListTag result = null;
        for (int i = 0; i < list.size(); i++) {
            var item = list.getCompound(i);
            boolean duplicate = item.hasUUID("UUID") && !keep.test(item.getUUID("UUID"));
            var passengers = item.getList("Passengers", Tag.TAG_COMPOUND);
            var retained = filterTree(passengers, keep);
            if (duplicate || passengers != retained) {
                if (result == null) {
                    result = new ListTag();
                    for (int j = 0; j < i; j++) result.add(list.get(j));
                }
                if (duplicate) {
                    for (Tag rider : retained) {
                        // 乘客原本可跨列。若旧载具已不属于本列，独立存活的乘客应落在旧座位，
                        // 防止其成为越过当前列写入边界的根实体。原始快照不做原地修改。
                        CompoundTag detached = ((CompoundTag) rider).copy();
                        if (item.contains("Pos", Tag.TAG_LIST)) detached.put("Pos", item.get("Pos").copy());
                        result.add(detached);
                    }
                    continue;
                }
                item = item.copy();
                if (retained.isEmpty()) item.remove("Passengers");
                else item.put("Passengers", retained);
            }
            if (result != null) result.add(item);
        }
        return result == null ? list : result;
    }
}
