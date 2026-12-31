package imsng.player_to_player.group;

import imsng.player_to_player.mixin.LevelClockAccess;
import imsng.player_to_player.mixin.PistonMotionAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * 只在受管维度主线程使用。原版按加入世界的先后推进方块实体，逐列重建则会改成
 * 区块到达顺序及区块内部哈希表顺序。漏斗争用、运动方块互相更新时可以直接观察到差异。
 * 运行数据跟随维度实例，绝不以静态强引用挂住旧世界或触发同步加载。
 */
final class RedstoneBlockEntities {
    static final String TICKERS = "tickers";
    static final String ORDER_TICK = "orderTick";

    private record Restored(RedstoneOrder.Cycle cycle, int rank, BlockEntity entity) { }
    private record Entry(int slot, int rank, BlockPos pos, TickingBlockEntity ticker) { }

    private final Map<Long, Map<BlockPos, Restored>> incoming = new HashMap<>();
    private boolean changed;
    private Map<BlockPos, Integer> indices = Map.of();
    private long orderTick;
    private long indexedAt;
    private int indexedSize = -1;

    private static RedstoneBlockEntities of(ServerLevel level) {
        return RedstoneActivation.of(level).tickers;
    }

    /** 同一批快照只遍历一次全维度队列。原版在遍历期间新增的项排在现有队尾。 */
    private Map<BlockPos, Integer> indices(ServerLevel level) {
        var access = (LevelClockAccess) level;
        var active = access.player_to_player$tickers();
        var pending = access.player_to_player$pendingTickers();
        long tick = level.getGameTime();
        int count = active.size() + pending.size();
        if (indexedSize == count && indexedAt == tick) return indices;
        Map<BlockPos, Integer> next = new HashMap<>();
        index(active, 0, next);
        index(pending, active.size(), next);
        // 连续两次交接之间可能没有任何模拟。只计算原版下一次会看到的顺序，
        // 保存本身不能重排当前正在遍历的队列，更不能提前执行漏斗或活塞。
        if (changed) arrange(active, pending, (slot, entry) -> next.put(entry.pos(), slot));
        if (!indices.equals(next)) {
            indices = next;
            orderTick = tick;
        }
        indexedAt = tick;
        indexedSize = count;
        return indices;
    }

    private static void index(List<TickingBlockEntity> list, int offset, Map<BlockPos, Integer> indices) {
        for (var ticker : list) {
            BlockPos pos = tickingPosition(ticker);
            if (pos != null) indices.put(pos, offset);
            ++offset;
        }
    }

    /**
     * Lithium 等模组会把休眠实体换成 isRemoved() 仍为 false、getPos() 返回 null 的占位项。
     * 它仍占用原版队列槽位，但没有可归属到区块的坐标。存盘和首刻重排必须采用同一判据，
     * 跳过该项时也要递增槽号，不移除、不唤醒，更不能拿原点代替而误配另一台机器。
     */
    private static BlockPos tickingPosition(TickingBlockEntity ticker) {
        return ticker.isRemoved() ? null : ticker.getPos();
    }

    private static BlockPos position(CompoundTag tag) {
        return new BlockPos(tag.getInt("x"), tag.getInt("y"), tag.getInt("z"));
    }

    /** 只为已被原版实际写出的实体附加信息。尚未 postLoad 的列沿用原回调所持快照。 */
    static void capture(ServerLevel level, LevelChunk chunk, CompoundTag terrain, CompoundTag timing) {
        if (chunk.getBlockEntities().isEmpty() || !level.getServer().isSameThread()) return;
        var order = of(level);
        var ranks = order.indices(level);
        var entries = new ListTag();
        for (Tag raw : terrain.getList("block_entities", Tag.TAG_COMPOUND)) {
            var saved = (CompoundTag) raw;
            BlockPos pos = position(saved);
            var entity = chunk.getBlockEntities().get(pos);
            if (entity == null || entity.isRemoved() || saved.getBoolean("keepPacked")) continue;
            Integer rank = ranks.get(pos);
            // 第三方活塞子类可以有自己的存档格式，不能替它猜测 progress 的含义。
            boolean moving = entity instanceof PistonMovingBlockEntity && "minecraft:piston".equals(saved.getString("id"));
            if (rank == null && !moving) continue;
            var entry = new CompoundTag();
            entry.putLong("pos", pos.asLong());
            if (rank != null) entry.putInt("rank", rank);
            if (moving) {
                var piston = (PistonMovingBlockEntity) entity;
                // getProgress(1) 是本刻的物理进度。黏性活塞短脉冲还会判断是否刚在本刻移动，
                // 因此传相等关系，不能把源维度的绝对 gameTime 塞进另一条时间线。
                entry.putFloat("motion", piston.getProgress(1));
                entry.putBoolean("ticked", piston.getLastTicked() == level.getGameTime());
            }
            entries.add(entry);
        }
        if (!entries.isEmpty()) {
            timing.put(TICKERS, entries);
            timing.putLong(ORDER_TICK, order.orderTick);
        }
    }

    /** 未经校验的网络状态不得进入方块实体回调，也不能用其他列的坐标改变本地次序。 */
    static void validate(ChunkPos column, CompoundTag terrain, CompoundTag timing) {
        if (timing.contains(ORDER_TICK) && (!timing.contains(TICKERS) || !timing.contains(ORDER_TICK, Tag.TAG_LONG)))
            throw new IllegalArgumentException("方块实体顺序时间格式错误");
        if (!timing.contains(TICKERS)) return;
        var saved = terrain.getList("block_entities", Tag.TAG_COMPOUND);
        if (!(timing.get(TICKERS) instanceof ListTag entries) || entries.getElementType() != Tag.TAG_COMPOUND
                || entries.size() > saved.size()) throw new IllegalArgumentException("方块实体顺序表格式错误");
        Map<BlockPos, CompoundTag> byPosition = new HashMap<>();
        for (Tag raw : saved) {
            var block = (CompoundTag) raw;
            if (!block.contains("x", Tag.TAG_INT) || !block.contains("y", Tag.TAG_INT)
                    || !block.contains("z", Tag.TAG_INT) || block.getBoolean("keepPacked")) continue;
            if (byPosition.put(position(block), block) != null) throw new IllegalArgumentException("重复方块实体坐标");
        }
        var ranks = new HashSet<Integer>();
        for (Tag raw : entries) {
            var entry = (CompoundTag) raw;
            BlockPos pos = BlockPos.of(entry.getLong("pos"));
            var block = byPosition.remove(pos);
            if (!entry.contains("pos", Tag.TAG_LONG) || !column.equals(new ChunkPos(pos)) || block == null)
                throw new IllegalArgumentException("方块实体顺序越界、重复或缺少对应存档");
            if (entry.contains("rank") && (!entry.contains("rank", Tag.TAG_INT) || entry.getInt("rank") < 0
                    || !ranks.add(entry.getInt("rank")))) throw new IllegalArgumentException("方块实体序号无效");
            if (entry.contains("motion") || entry.contains("ticked")) {
                float current = entry.getFloat("motion");
                float previous = block.getFloat("progress");
                if (!"minecraft:piston".equals(block.getString("id")) || !block.contains("progress", Tag.TAG_FLOAT)
                        || !entry.contains("motion", Tag.TAG_FLOAT) || !entry.contains("ticked", Tag.TAG_BYTE)
                        || (entry.getByte("ticked") != 0 && entry.getByte("ticked") != 1)
                        || !Float.isFinite(current) || !Float.isFinite(previous)
                        || previous < 0 || current < previous || current > 1)
                    throw new IllegalArgumentException("运动活塞交接进度无效");
            } else if (!entry.contains("rank")) throw new IllegalArgumentException("空方块实体交接记录");
        }
    }

    /** 原版 runPostLoad 回调已经生成真实对象，此处不调用 getBlockEntity 以免唤醒休眠列。 */
    static void restore(LevelChunk chunk, CompoundTag timing) {
        if (!(chunk.getLevel() instanceof ServerLevel level)) return;
        var order = of(level);
        var cycle = new RedstoneOrder.Cycle(timing.getUUID("origin"),
                timing.getLong(timing.contains(ORDER_TICK) ? ORDER_TICK : "tick"));
        Map<BlockPos, Restored> column = new HashMap<>();
        for (Tag raw : timing.getList(TICKERS, Tag.TAG_COMPOUND)) {
            var entry = (CompoundTag) raw;
            var pos = BlockPos.of(entry.getLong("pos"));
            var entity = chunk.getBlockEntities().get(pos);
            if (entity == null || entity.isRemoved()) continue;
            if (entity instanceof PistonMovingBlockEntity piston && entry.contains("motion")) {
                var motion = (PistonMotionAccess) piston;
                motion.player_to_player$progress(entry.getFloat("motion"));
                motion.player_to_player$lastTicked(level.getGameTime() - (entry.getBoolean("ticked") ? 0 : 1));
            }
            if (entry.contains("rank")) column.put(pos, new Restored(cycle, entry.getInt("rank"), entity));
        }
        if (!column.isEmpty()) {
            order.incoming.put(chunk.getPos().toLong(), column);
            order.changed = true;
            order.indexedSize = -1;
        }
    }

    /** 随 holder 一起释放引用。已取过的列序号留到本批结束，避免逐列卸载反复重建索引。 */
    public void forget(long key) {
        incoming.remove(key);
    }

    /**
     * 等原版自行注册完成，首次模拟前一次性按源序号重排。只交换同一来源同一刻的槽位，
     * 不把整个队列变成坐标序，也不改变其他玩家机器或模组新注册项的位置。
     * 保留仍存活的关联，邻列晚一轮到达时仍可插回。旧对象被拆掉后同坐标的新对象不继承。
     */
    public void beforeTick(ServerLevel level) {
        indexedSize = -1;
        if (!changed) return;
        changed = false;
        var access = (LevelClockAccess) level;
        var active = access.player_to_player$tickers();
        var pending = access.player_to_player$pendingTickers();
        arrange(active, pending, (slot, entry) -> {
            if (slot < active.size()) active.set(slot, entry.ticker());
            else pending.set(slot - active.size(), entry.ticker());
        });
    }

    private void arrange(List<TickingBlockEntity> active, List<TickingBlockEntity> pending,
                         BiConsumer<Integer, Entry> apply) {
        Map<RedstoneOrder.Cycle, List<Entry>> groups = new HashMap<>();
        collect(active, 0, groups);
        collect(pending, active.size(), groups);
        for (var group : groups.values()) {
            if (group.size() < 2) continue;
            var sorted = new ArrayList<>(group);
            sorted.sort(Comparator.comparingInt(Entry::rank));
            for (int i = 0; i < group.size(); ++i) {
                if (group.get(i).ticker() != sorted.get(i).ticker())
                    apply.accept(group.get(i).slot(), sorted.get(i));
            }
        }
    }

    private void collect(List<TickingBlockEntity> list, int offset, Map<RedstoneOrder.Cycle, List<Entry>> groups) {
        for (var ticker : list) {
            BlockPos pos = tickingPosition(ticker);
            if (pos != null) {
                var column = incoming.get(ChunkPos.asLong(pos));
                var restored = column == null ? null : column.get(pos);
                if (restored != null && !restored.entity().isRemoved())
                    groups.computeIfAbsent(restored.cycle(), ignored -> new ArrayList<>())
                        .add(new Entry(offset, restored.rank(), pos, ticker));
            }
            ++offset;
        }
    }
}
