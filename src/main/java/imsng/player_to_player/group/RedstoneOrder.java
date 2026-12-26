package imsng.player_to_player.group;

import imsng.player_to_player.mixin.LevelClockAccess;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.TickContainerAccess;

import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Function;

/**
 * 原版在每个区块单独保存计划刻时会忘记同优先级的跨列次序。此处只补充缺失的信息，
 * 延迟、优先级和重复项判定仍由原版处理。时间基准由目标维度决定，不修改世界时钟。
 */
public final class RedstoneOrder {
    private static final String TIMING = "timing";
    private static final String TRANSIENT = "player_to_player:scheduled";
    private static final long UNTRACKED = Long.MIN_VALUE;
    private static final Map<ServerLevel, Timeline<BlockEventData>> TIMELINES = new WeakHashMap<>();

    private RedstoneOrder() { }

    public record Key(BlockPos pos, String id) { }
    record Cycle(UUID origin, long tick) { }
    private record Slot(Cycle cycle, int rank) { }

    /** 只随具体的 LevelChunkTicks 实例存活。卸载、重读同一坐标或换世界都不会串用旧队列。 */
    public interface OrderedTicks {
        void player_to_player$setOrders(Map<Key, Long> orders, long base);
        Map<Key, Long> player_to_player$orders();
    }

    static final class Timeline<T> {
        private final UUID identity = UUID.randomUUID();
        private final LinkedHashMap<Cycle, Long> activation = new LinkedHashMap<>();
        private final IdentityHashMap<T, Slot> attached = new IdentityHashMap<>();

        long basis(Cycle cycle, long now) {
            Long known = activation.get(cycle);
            if (known != null && now >= known && now - known <= 40) return known;
            activation.put(cycle, now);
            if (activation.size() > 256) activation.remove(activation.keySet().iterator().next());
            return now;
        }

        /**
         * 只对同一源维度实例、同一逻辑 Tick 的事件恢复顺序。以槽位替换保留其他事件的
         * 原位置。旧世界没有顺序表时按原版顺序追加。已消费或撤销的事件不重新插入。
         */
        void merge(ObjectLinkedOpenHashSet<T> queue, Cycle cycle, List<T> items, int[] positions) {
            if (positions != null) verifyPositions(positions, items.size());
            if (queue.isEmpty()) attached.clear();
            else if (!attached.isEmpty()) {
                var live = new IdentityHashMap<T, Boolean>();
                for (T item : queue) live.put(item, true);
                attached.keySet().removeIf(item -> !live.containsKey(item));
            }
            if (cycle == null || positions == null) {
                queue.addAll(items);
                return;
            }
            for (int i = 0; i < items.size(); i++) {
                T item = items.get(i);
                if (queue.add(item)) attached.put(item, new Slot(cycle, positions[i]));
            }
            if (items.isEmpty()) return;
            var ordered = new java.util.ArrayList<T>();
            var indices = new java.util.ArrayList<Integer>();
            var all = new java.util.ArrayList<>(queue);
            for (int i = 0; i < all.size(); ++i) {
                Slot slot = attached.get(all.get(i));
                if (slot == null || !slot.cycle().equals(cycle)) continue;
                indices.add(i);
                ordered.add(all.get(i));
            }
            if (ordered.size() < 2) return;
            ordered.sort(java.util.Comparator.comparingInt(item -> attached.get(item).rank()));
            for (int i = 0; i < indices.size(); ++i) all.set(indices.get(i), ordered.get(i));
            queue.clear();
            queue.addAll(all);
        }
    }

    private static Timeline<BlockEventData> timeline(ServerLevel level) {
        synchronized (TIMELINES) { return TIMELINES.computeIfAbsent(level, ignored -> new Timeline<>()); }
    }

    private static void verifyPositions(int[] positions, int size) {
        if (positions.length != size) throw new IllegalArgumentException("方块事件序号数量不匹配");
        int previous = -1;
        for (int order : positions) {
            if (order <= previous) throw new IllegalArgumentException("方块事件顺序无效");
            previous = order;
        }
    }

    private static Key key(CompoundTag tag) {
        if (!tag.contains("i", Tag.TAG_STRING) || !tag.contains("x", Tag.TAG_INT)
                || !tag.contains("y", Tag.TAG_INT) || !tag.contains("z", Tag.TAG_INT))
            throw new IllegalArgumentException("计划刻缺少位置或类型");
        return new Key(new BlockPos(tag.getInt("x"), tag.getInt("y"), tag.getInt("z")), tag.getString("i"));
    }

    /** 保存列表不保证与优先队列遍历一致。使用原版的类型及位置配对，包括尚未解包就再次保存的情况。 */
    static <T> long[] orders(ListTag rows, TickContainerAccess<T> container, Function<T, String> name) {
        if (rows.isEmpty() || !(container instanceof LevelChunkTicks<T> ticks)) return null;
        var known = new HashMap<Key, Long>();
        if (ticks instanceof OrderedTicks loaded) known.putAll(loaded.player_to_player$orders());
        ticks.getAll().forEach(task -> known.put(new Key(task.pos(), name.apply(task.type())), task.subTickOrder()));
        if (known.isEmpty()) return null;
        long[] result = new long[rows.size()];
        for (int i = 0; i < rows.size(); ++i) result[i] = known.getOrDefault(key(rows.getCompound(i)), UNTRACKED);
        return result;
    }

    static Map<Key, Long> index(ChunkPos pos, ListTag list, long[] order) {
        if (order.length != list.size()) throw new IllegalArgumentException("计划刻顺序表长度不匹配");
        Map<Key, Long> result = new HashMap<>();
        for (int i = 0; i < order.length; ++i) {
            if (order[i] == UNTRACKED) continue;
            var key = key(list.getCompound(i));
            if (!pos.equals(new ChunkPos(key.pos())) || order[i] < Integer.MIN_VALUE || order[i] >= (1L << 56)
                    || result.put(key, order[i]) != null) throw new IllegalArgumentException("计划刻越界或重复");
        }
        return Map.copyOf(result);
    }

    public static void serialize(LevelChunk full, CompoundTag tag) {
        long[] block = orders(tag.getList("block_ticks", Tag.TAG_COMPOUND), full.getBlockTicks(),
                value -> BuiltInRegistries.BLOCK.getKey(value).toString());
        long[] fluid = orders(tag.getList("fluid_ticks", Tag.TAG_COMPOUND), full.getFluidTicks(),
                value -> BuiltInRegistries.FLUID.getKey(value).toString());
        if (block == null && fluid == null) return;
        CompoundTag data = new CompoundTag();
        if (block != null) data.putLongArray("block_ticks", block);
        if (fluid != null) data.putLongArray("fluid_ticks", fluid);
        tag.put(TRANSIENT, data);
    }

    static void attach(ServerLevel level, CompoundTag terrain, CompoundTag state, int[] ranks) {
        var info = terrain.getCompound(TRANSIENT);
        terrain.remove(TRANSIENT);
        if (info.isEmpty() && ranks.length == 0) return;
        info.putUUID("origin", timeline(level).identity);
        info.putLong("tick", level.getGameTime());
        if (ranks.length > 0) info.putIntArray("events", ranks);
        state.put(TIMING, info);
    }

    static void validate(ChunkPos pos, CompoundTag terrain, CompoundTag state) {
        if (!state.contains(TIMING)) return;
        var info = state.getCompound(TIMING);
        if (!info.hasUUID("origin") || !info.contains("tick", Tag.TAG_LONG))
            throw new IllegalArgumentException("缺少逻辑时间来源");
        if (info.contains("events") && !info.contains("events", Tag.TAG_INT_ARRAY))
            throw new IllegalArgumentException("方块事件序号类型错误");
        verifyPositions(info.getIntArray("events"), state.getList("events", Tag.TAG_COMPOUND).size());
        for (String name : List.of("block_ticks", "fluid_ticks")) {
            if (!info.contains(name)) continue;
            if (!info.contains(name, Tag.TAG_LONG_ARRAY)) throw new IllegalArgumentException("计划刻顺序表类型错误");
            index(pos, terrain.getList(name, Tag.TAG_COMPOUND), info.getLongArray(name));
        }
    }

    /** 在维度主线程上建立共同基准，并让将来新建计划刻排在已经接管的序号之后。 */
    static void install(ServerLevel level, CompoundTag terrain, CompoundTag state,
                        ObjectLinkedOpenHashSet<BlockEventData> queue, List<BlockEventData> events) {
        if (terrain != null) terrain.remove(TRANSIENT);
        if (!state.contains(TIMING)) {
            if (!events.isEmpty()) timeline(level).merge(queue, null, events, null);
            return;
        }
        var info = state.getCompound(TIMING);
        var cycle = new Cycle(info.getUUID("origin"), info.getLong("tick"));
        var timeline = timeline(level);
        timeline.merge(queue, cycle, events, info.getIntArray("events"));
        if (terrain == null || (!info.contains("block_ticks") && !info.contains("fluid_ticks"))) return;
        long highest = Math.max(Arrays.stream(info.getLongArray("block_ticks")).max().orElse(-1),
                Arrays.stream(info.getLongArray("fluid_ticks")).max().orElse(-1));
        var clock = (LevelClockAccess) level;
        if (highest >= clock.player_to_player$order()) clock.player_to_player$order(highest + 1);
        var pending = info.copy();
        pending.putLong("base", timeline.basis(cycle, level.getGameTime()));
        terrain.put(TRANSIENT, pending);
    }

    /** 原版对 FULL 区块先反序列化，再按实际需要调用 unpackTicks。调用发生在哪个线程都不访问世界。 */
    public static void decoded(LevelChunk full, CompoundTag terrain) {
        var info = terrain.getCompound(TRANSIENT);
        if (!info.contains("base", Tag.TAG_LONG)) return;
        if (info.contains("block_ticks")) bind(full, full.getBlockTicks(), terrain, info, "block_ticks");
        if (info.contains("fluid_ticks")) bind(full, full.getFluidTicks(), terrain, info, "fluid_ticks");
    }

    private static void bind(LevelChunk full, Object container, CompoundTag terrain, CompoundTag info, String key) {
        if (!(container instanceof OrderedTicks pending)) throw new IllegalStateException("计算端没有安装计划刻顺序钩子");
        pending.player_to_player$setOrders(index(full.getPos(), terrain.getList(key, Tag.TAG_COMPOUND),
                info.getLongArray(key)), info.getLong("base"));
    }
}
