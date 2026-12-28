package imsng.player_to_player.group;

import imsng.player_to_player.api.ChunkDataAdapter;
import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import imsng.player_to_player.mixin.LevelStateAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityTickList;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 每个 ServerLevel 独立持有。只负责有运行态的在线交接，不改变普通区块的原版加载等级。
 * 1.20.4 的 startTickingChunk 可能比实体索引可用早一刻。此时若立即把 SavedTick
 * 换成绝对到期时间，等第一轮完整演算时中继器已比活塞多走了一刻。
 */
public final class RedstoneActivation {
    public interface Owner {
        RedstoneActivation player_to_player$redstone();
    }

    static RedstoneActivation of(ServerLevel level) {
        return ((Owner) level).player_to_player$redstone();
    }

    private record Arrival(UUID origin, CompoundTag torches, List<ChunkDataAdapter.Timed> timers) { }
    private final Long2ObjectOpenHashMap<Arrival> pending = new Long2ObjectOpenHashMap<>();
    /** 外圈可能只读到 FULL 存档而不进入演算，不能因此每刻遍历所有休眠列。 */
    private final LongOpenHashSet started = new LongOpenHashSet();
    final RedstoneOrder.Timeline<BlockEventData> timeline = new RedstoneOrder.Timeline<>();
    final RedstoneTorchHistory torches = new RedstoneTorchHistory();
    final RedstoneBlockEntities tickers = new RedstoneBlockEntities();
    final RedstoneEntities entities = new RedstoneEntities();

    void install(ServerLevel level, ChunkPos pos, CompoundTag state, CompoundTag info, long saved) {
        long key = pos.toLong();
        entities.install(key, info);
        started.remove(key);
        pending.remove(key);
        if (!RedstoneOrder.continuous(info)) {
            torches.restore(level, pos, info, saved, level.getGameTime());
            return;
        }
        torches.forget(level, key);
        // 不持有整个地形或区块对象。若在激活前再次迁移，仍可直接转交未消费的相对状态。
        var timers = ChunkDataRegistry.hasTimers(state) ? ChunkDataRegistry.INSTANCE.timers(state)
                : List.<ChunkDataAdapter.Timed>of();
        pending.put(key, new Arrival(info.getUUID("origin"), RedstoneTorchHistory.deferred(info), timers));
    }

    void captureTorches(ServerLevel level, ChunkPos pos, CompoundTag info, boolean continuous) {
        var arrival = pending.get(pos.toLong());
        if (arrival != null && arrival.torches() != null) {
            info.merge(arrival.torches());
            if (!continuous) RedstoneTorchHistory.markUnloaded(info);
        } else torches.capture(level, pos, info, continuous);
    }

    void forget(ServerLevel level, long key) {
        started.remove(key);
        pending.remove(key);
        tickers.forget(key);
        entities.forget(key);
        torches.forget(level, key);
    }

    public boolean waiting(long pos) {
        return !pending.isEmpty() && pending.containsKey(pos);
    }

    boolean waitingFor(long key, ChunkDataAdapter.Timed timer) {
        var arrival = pending.get(key);
        if (arrival == null) return false;
        for (var bound : arrival.timers()) if (bound == timer) return true;
        return false;
    }

    UUID source(long key) {
        var arrival = pending.get(key);
        return arrival == null ? null : arrival.origin();
    }

    /** 在原版首次请求解包时登记。没有这一步就不主动执行任何一列的 unpackTicks。 */
    public boolean defer(long pos) {
        if (!waiting(pos)) return false;
        started.add(pos);
        return true;
    }

    public void beforeBlockEntities(ServerLevel level) {
        tickers.beforeTick(level);
    }

    public void freezeEntities(ServerLevel level) {
        entities.freeze(level);
    }

    /** 物品和矿车不能在相邻的漏斗还未激活时抢跑。未接管维度直接返回原版操作。 */
    public Consumer<Entity> beforeEntities(EntityTickList list, Consumer<Entity> tick) {
        entities.beforeTick(list);
        if (pending.isEmpty()) return tick;
        return entity -> {
            if (entity instanceof Player || !waiting(entity.chunkPosition().toLong())) tick.accept(entity);
        };
    }

    /**
     * 入口在本刻时间更新后、原版收集第一条方块计划刻之前。只读现有 holder 和票据，
     * 没有 getChunk、同步等待或额外强加载。普通卸载、纯渲染列和其他来源不参与等待。
     * 同一来源的相邻活动列作为一片开始，避免一个容器已有物品而另一边的漏斗还没有资格执行。
     */
    public void begin(ServerLevel level) {
        timeline.resumed();
        entities.begin();
        if (started.isEmpty()) return;
        var source = level.getChunkSource();
        var holders = ((ChunkMapSplitAccess) source.chunkMap).player_to_player$updatingChunks();
        Map<Long, LevelChunk> ready = new HashMap<>();
        var waiting = new ArrayDeque<Long>();
        for (var row : pending.long2ObjectEntrySet()) {
            long key = row.getLongKey();
            var holder = holders.get(key);
            if (holder == null || !holder.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)
                    || !level.shouldTickBlocksAt(key)) continue;
            LevelChunk chunk = holder.getTickingChunk();
            // 已读入实体列不代表这些实体已经在活动表中。只等原有票据确实要求的
            // ENTITY_TICKING 提升，纯方块演算区照常启动，不能为矿车扩大模拟距离。
            if (started.contains(key) && chunk != null && level.areEntitiesLoaded(key) && source.isPositionTicking(key)
                    && (!entities.awaitingActors(key) || !holder.getFullStatus().isOrAfter(FullChunkStatus.ENTITY_TICKING)
                    || ((LevelStateAccess) level).player_to_player$entityManager().canPositionTick(chunk.getPos())))
                ready.put(key, chunk);
            else waiting.add(key);
        }
        // 只从未就绪的活动列向四邻传播。每个原本就绪的坐标至多移出一次，不按整个维度冻结。
        while (!waiting.isEmpty() && !ready.isEmpty()) {
            long key = waiting.removeFirst();
            int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
            UUID origin = pending.get(key).origin();
            for (long neighbour : new long[]{ChunkPos.asLong(x - 1, z), ChunkPos.asLong(x + 1, z),
                    ChunkPos.asLong(x, z - 1), ChunkPos.asLong(x, z + 1)}) {
                if (ready.containsKey(neighbour) && pending.get(neighbour).origin().equals(origin)) {
                    ready.remove(neighbour);
                    waiting.add(neighbour);
                }
            }
        }
        if (ready.isEmpty()) return;
        RedstoneOrder.assignImportedOrders(level, ready, this::source);
        var timers = new TreeMap<Long, List<ChunkDataAdapter.Timed>>();
        // 这一刻马上要执行。冻结时剩 1 刻的任务现在应到期，不能再白等一刻。
        long base = level.getGameTime() - 1L;
        ready.forEach((key, chunk) -> {
            started.remove(key.longValue());
            var arrival = pending.remove(key.longValue());
            entities.activate(key.longValue());
            if (arrival.torches() != null) torches.restore(level, chunk.getPos(), arrival.torches(), base, base);
            chunk.unpackTicks(base);
            if (!arrival.timers().isEmpty()) timers.put(key, arrival.timers());
        });
        // 全批原版任务均已入队，所有列解除等待后再按列、适配器注册名的稳定顺序回调。
        // 每列只在首次真正演算前通知一次，普通读盘与空载荷不触发。
        timers.forEach((pos, adapters) -> {
            ChunkPos column = new ChunkPos(pos);
            for (var adapter : adapters) adapter.resume(level, column, base);
        });
    }
}
