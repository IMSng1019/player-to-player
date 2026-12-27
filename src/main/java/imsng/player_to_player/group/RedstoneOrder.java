package imsng.player_to_player.group;

import imsng.player_to_player.mixin.LevelClockAccess;
import imsng.player_to_player.mixin.LevelStateAccess;
import imsng.player_to_player.server.IdleSimulation;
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
import java.util.function.Function;
import java.util.function.LongUnaryOperator;

/**
 * 原版在每个区块单独保存计划刻时会忘记同优先级的跨列次序。此处只补充缺失的信息，
 * 延迟、优先级和重复项判定仍由原版处理。时间基准由目标维度决定，不修改世界时钟。
 */
public final class RedstoneOrder {
    private static final String TIMING = "timing";
    private static final String TRANSIENT = "player_to_player:scheduled";
    private static final long UNTRACKED = Long.MIN_VALUE;

    private RedstoneOrder() { }

    public record Key(BlockPos pos, String id) { }
    record Cycle(UUID origin, long tick) { }
    private record Slot(Cycle cycle, int rank) { }

    /** 只随具体的 LevelChunkTicks 实例存活。卸载、重读同一坐标或换世界都不会串用旧队列。 */
    public interface OrderedTicks {
        void player_to_player$setOrders(Map<Key, Long> orders, LongUnaryOperator activation);
        Map<Key, Long> player_to_player$orders();
    }

    static final class Timeline<T> {
        private final UUID identity = UUID.randomUUID();
        private final LinkedHashMap<Cycle, Long> activation = new LinkedHashMap<>();
        private final IdentityHashMap<T, Slot> attached = new IdentityHashMap<>();
        private IdentityHashMap<T, Integer> frozenRanks;

        /** 分离时各列按原版回调逐列写回。清理第一列之前固定序号，后续列不能重新从零排。 */
        void beforeRemoval(ObjectLinkedOpenHashSet<T> queue) {
            if (queue.isEmpty() || frozenRanks != null) return;
            frozenRanks = new IdentityHashMap<>(queue.size());
            for (T event : queue) frozenRanks.put(event, frozenRanks.size());
        }

        int rank(T event, int ordinal) {
            if (frozenRanks == null) return ordinal;
            // 冻结期由区块服务额外产生的新事件按实际插入顺序排在已存在的队尾。
            return frozenRanks.computeIfAbsent(event, ignored -> frozenRanks.size());
        }

        void resumed() {
            frozenRanks = null;
        }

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

    static Timeline<BlockEventData> timeline(ServerLevel level) {
        return RedstoneActivation.of(level).timeline;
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
        if (block == null && fluid == null && full.getBlockEntities().isEmpty()) return;
        CompoundTag data = tag.getCompound(TRANSIENT);
        if (full.getLevel() instanceof ServerLevel level) RedstoneBlockEntities.capture(level, full, tag, data);
        if (block != null) data.putLongArray("block_ticks", block);
        if (fluid != null) data.putLongArray("fluid_ticks", fluid);
        if (!data.isEmpty()) tag.put(TRANSIENT, data);
    }

    /** 本地 MCA 不负责在线交权，不能留下只能在本次内存编解码过程中使用的临时字段。 */
    public static void clearTransient(CompoundTag terrain) {
        terrain.remove(TRANSIENT);
    }

    /** 仅消费本次 install 已校验的交接信息。普通读盘没有这个标记。 */
    static CompoundTag deferred(CompoundTag terrain) {
        var data = terrain.getCompound(TRANSIENT);
        return data.getBoolean("installed") && data.contains(RedstoneBlockEntities.TICKERS) ? data : null;
    }

    /** 尚未进入原版 postLoad 又被交还时，同步保留未消费的运行数据，不复制旧世界的基准。 */
    static void retain(CompoundTag terrain, CompoundTag pending) {
        var data = new CompoundTag();
        data.put(RedstoneBlockEntities.TICKERS, pending.getList(RedstoneBlockEntities.TICKERS, Tag.TAG_COMPOUND).copy());
        if (pending.contains(RedstoneBlockEntities.ORDER_TICK))
            data.putLong(RedstoneBlockEntities.ORDER_TICK, pending.getLong(RedstoneBlockEntities.ORDER_TICK));
        terrain.put(TRANSIENT, data);
    }

    static void forget(ServerLevel level, long key) {
        RedstoneActivation.of(level).forget(level, key);
        // 交接时已在原版移除 holder 前把事件放进最终快照。原主即使继续演算其他列，
        // 也不能再因一条旧事件主动读回已交还的列。正常走远仍让原版保留队列位置。
        if ((GroupRuntime.isManagedLevel(level) && GroupRuntime.isTickFrozen())
                || (IdleSimulation.owns(level) && !IdleSimulation.isRunning(level))) {
            var queue = ((LevelStateAccess) level).player_to_player$blockEvents();
            timeline(level).beforeRemoval(queue);
            queue.removeIf(event -> ChunkPos.asLong(event.pos()) == key);
            if (queue.isEmpty()) timeline(level).resumed();
        }
    }

    static void attach(ServerLevel level, ChunkPos pos, CompoundTag terrain, CompoundTag state,
                       int[] ranks, boolean continuous) {
        var info = continuous ? terrain.getCompound(TRANSIENT) : new CompoundTag();
        terrain.remove(TRANSIENT);
        var timeline = timeline(level);
        RedstoneActivation.of(level).captureTorches(level, pos, info, continuous);
        if (info.isEmpty() && ranks.length == 0) return;
        // 只有方块实体顺序、没有定时任务时，沿用这版顺序首次出现的刻。
        // 这样空闲漏斗不会使逐刻提交和合并预暂存的整列摘要每刻失效。
        boolean onlyTickers = ranks.length == 0 && info.size() == 2 && info.contains(RedstoneBlockEntities.TICKERS)
                && info.contains(RedstoneBlockEntities.ORDER_TICK);
        info.putUUID("origin", timeline.identity);
        if (continuous) info.putBoolean("live", true);
        info.putLong("tick", onlyTickers ? info.getLong(RedstoneBlockEntities.ORDER_TICK) : level.getGameTime());
        if (ranks.length > 0) info.putIntArray("events", ranks);
        state.put(TIMING, info);
    }

    static void validate(ChunkPos pos, CompoundTag terrain, CompoundTag state) {
        if (!state.contains(TIMING)) return;
        var info = state.getCompound(TIMING);
        if (!info.hasUUID("origin") || !info.contains("tick", Tag.TAG_LONG))
            throw new IllegalArgumentException("缺少逻辑时间来源");
        if (info.contains("live") && (!info.contains("live", Tag.TAG_BYTE) || info.getByte("live") != 1
                || (info.getIntArray("events").length == 0 && info.getLongArray("block_ticks").length == 0
                && info.getLongArray("fluid_ticks").length == 0 && !info.contains(RedstoneBlockEntities.TICKERS)
                && !RedstoneTorchHistory.hasRecords(info)))) throw new IllegalArgumentException("红石交接模式错误");
        if (info.contains("events") && !info.contains("events", Tag.TAG_INT_ARRAY))
            throw new IllegalArgumentException("方块事件序号类型错误");
        verifyPositions(info.getIntArray("events"), state.getList("events", Tag.TAG_COMPOUND).size());
        RedstoneBlockEntities.validate(pos, terrain, info);
        RedstoneTorchHistory.validate(pos, info);
        for (String name : List.of("block_ticks", "fluid_ticks")) {
            if (!info.contains(name)) continue;
            if (!info.contains(name, Tag.TAG_LONG_ARRAY)) throw new IllegalArgumentException("计划刻顺序表类型错误");
            index(pos, terrain.getList(name, Tag.TAG_COMPOUND), info.getLongArray(name));
        }
    }

    /** 在维度主线程上保留序号，并让将来新建计划刻排在已经接管的序号之后。 */
    static void install(ServerLevel level, ChunkPos pos, CompoundTag terrain, CompoundTag state,
                        ObjectLinkedOpenHashSet<BlockEventData> queue, List<BlockEventData> events) {
        if (terrain != null) terrain.remove(TRANSIENT);
        var info = state.getCompound(TIMING);
        var timeline = timeline(level);
        boolean sameWorld = info.hasUUID("origin") && timeline.identity.equals(info.getUUID("origin"));
        long saved = sameWorld || terrain == null ? info.getLong("tick") : terrain.getLong("LastUpdate");
        RedstoneActivation.of(level).install(level, pos, info, saved);
        // 同一维度原版卸载不移除 blockEvents。重复删除、再追加会让本列活塞排到其他列之后。
        // 仅保留本次权威快照仍包含的原对象，外部来源和旧格式仍按整列替换。
        if (!queue.isEmpty()) {
            var retained = sameWorld
                    ? new java.util.HashSet<>(events) : java.util.Set.<BlockEventData>of();
            queue.removeIf(event -> (event.pos().getX() >> 4) == pos.x && (event.pos().getZ() >> 4) == pos.z
                    && !retained.contains(event));
        }
        if (!state.contains(TIMING)) {
            if (!events.isEmpty()) timeline.merge(queue, null, events, null);
            return;
        }
        var cycle = new Cycle(info.getUUID("origin"), info.getLong("tick"));
        if (!events.isEmpty()) timeline.merge(queue, cycle, events, info.getIntArray("events"));
        if (terrain == null || (!info.contains("block_ticks") && !info.contains("fluid_ticks")
                && !info.contains(RedstoneBlockEntities.TICKERS))) return;
        long highest = Math.max(Arrays.stream(info.getLongArray("block_ticks")).max().orElse(-1),
                Arrays.stream(info.getLongArray("fluid_ticks")).max().orElse(-1));
        var clock = (LevelClockAccess) level;
        if (highest >= clock.player_to_player$order()) clock.player_to_player$order(highest + 1);
        var pending = info.copy();
        pending.putBoolean("installed", true);
        terrain.put(TRANSIENT, pending);
    }

    /** 原版对 FULL 区块先反序列化，再按实际需要调用 unpackTicks。调用发生在哪个线程都不访问世界。 */
    public static void decoded(LevelChunk full, CompoundTag terrain) {
        var info = terrain.getCompound(TRANSIENT);
        if (!info.getBoolean("installed")) return;
        if (info.contains("block_ticks")) bind(full, full.getBlockTicks(), terrain, info, "block_ticks");
        if (info.contains("fluid_ticks")) bind(full, full.getFluidTicks(), terrain, info, "fluid_ticks");
    }

    private static void bind(LevelChunk full, Object container, CompoundTag terrain, CompoundTag info, String key) {
        if (!(container instanceof OrderedTicks pending)) throw new IllegalStateException("计算端没有安装计划刻顺序钩子");
        var cycle = new Cycle(info.getUUID("origin"), info.getLong("tick"));
        var timeline = timeline((ServerLevel) full.getLevel());
        // 新快照由 RedstoneActivation 将同一片活动列放在同一刻解包，不再按传输时刻
        // 推断激活时间。否则同一快照中相隔很远、稍后才开始模拟的机器会直接跳过延迟。
        // 没有 live 标记的旧 v15 快照仍兼容原来的短期共同基准，首次解包才开始计时。
        LongUnaryOperator activation = info.getBoolean("live") ? LongUnaryOperator.identity()
                : now -> timeline.basis(cycle, now);
        pending.player_to_player$setOrders(index(full.getPos(), terrain.getList(key, Tag.TAG_COMPOUND),
                info.getLongArray(key)), activation);
    }
}
