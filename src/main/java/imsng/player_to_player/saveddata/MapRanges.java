package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.maps.MapIndex;

import java.util.*;

/**
 * 先预留一段全局地图编号，中心把上界耐久保存后才允许使用。游戏线程只从本机队列取号。
 * 离线未用完的编号允许空洞，绝不回收，以免恢复旧玩家物品时同号异图。
 */
final class MapRanges {
    static final int COUNT = 256;
    record Range(int start, int last) {
        Range {
            if (start < 0 || (long) last - start + 1 != COUNT)
                throw new IllegalArgumentException("地图号段边界无效");
        }
    }

    static Range after(int counter, int existing) {
        int end = Math.max(-1, Math.max(counter, existing));
        if (end > Integer.MAX_VALUE - COUNT) throw new IllegalStateException("地图编号空间已耗尽");
        return new Range(end + 1, end + COUNT);
    }

    private final NavigableMap<Integer, UUID> owners = new TreeMap<>();
    private int highest = -1;

    void observe(int id) { highest = Math.max(highest, id); }

    Range reserve(ServerLevel world, UUID group) {
        var storage = world.getDataStorage();
        MapIndex index = storage.computeIfAbsent(MapIndex.factory(), "idcounts");
        var saved = index.save(new CompoundTag());
        Range range = after(saved.contains("map") ? saved.getInt("map") : -1, highest);
        saved.putInt("map", range.last());
        // 替换整个 MapIndex 前保留其它计数器。中心无人模拟也必须从新的上界继续。
        var advanced = MapIndex.load(saved);
        advanced.setDirty();
        storage.set("idcounts", advanced);
        owners.put(range.start(), group);
        highest = range.last();
        return range;
    }

    boolean owns(UUID group, int id) {
        var entry = owners.floorEntry(id);
        return entry != null && entry.getValue().equals(group) && id - entry.getKey() < COUNT;
    }

    /** 只在计算服本次打开世界期间存活。重放同一回执不能复活已用编号。 */
    static final class Pool {
        private final Deque<Range> ranges = new ArrayDeque<>();
        private UUID epoch;
        private int highest = -1;
        private int next;

        /** 仅在已协商的独立计算服内替换此世界的原版计数器，不注入其它维度或普通服务器的取号方法。 */
        void bind(ServerLevel level) {
            var storage = level.getDataStorage();
            MapIndex original = storage.computeIfAbsent(MapIndex.factory(), "idcounts");
            storage.set("idcounts", new MapIndex() {
                @Override public int getFreeAuxValueForMap() {
                    if (!level.getServer().isSameThread()) throw new IllegalStateException("地图编号只能由服务器线程领取");
                    return Pool.this.take();
                }

                @Override public CompoundTag save(CompoundTag state) {
                    original.save(state);
                    state.putInt("map", Math.max(highest, state.getInt("map")));
                    return state;
                }
            });
        }

        void offer(UUID generation, Range range) {
            if (epoch != null && !epoch.equals(generation)) throw new IllegalStateException("地图号段所属世界已改变");
            epoch = Objects.requireNonNull(generation);
            if (range.last() <= highest) return;
            if (range.start() <= highest) throw new IllegalStateException("地图号段重叠");
            if (ranges.isEmpty()) next = range.start();
            ranges.addLast(range);
            highest = range.last();
        }

        boolean needsMore() {
            return ranges.isEmpty() || (ranges.size() == 1 && ranges.getFirst().last() - next < COUNT / 4);
        }

        int take() {
            if (ranges.isEmpty()) throw new IllegalStateException("计算服尚未取得可用的地图编号");
            int result = next;
            if (next == ranges.getFirst().last()) {
                ranges.removeFirst();
                if (!ranges.isEmpty()) next = ranges.getFirst().start();
            } else next++;
            return result;
        }
    }
}
