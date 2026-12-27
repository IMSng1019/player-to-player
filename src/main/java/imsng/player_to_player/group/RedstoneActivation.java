package imsng.player_to_player.group;

import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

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

    private record Arrival(UUID origin, CompoundTag torches) { }
    private final Long2ObjectOpenHashMap<Arrival> pending = new Long2ObjectOpenHashMap<>();
    /** 外圈可能只读到 FULL 存档而不进入演算，不能因此每刻遍历所有休眠列。 */
    private final LongOpenHashSet started = new LongOpenHashSet();
    final RedstoneOrder.Timeline<BlockEventData> timeline = new RedstoneOrder.Timeline<>();
    final RedstoneTorchHistory torches = new RedstoneTorchHistory();
    final RedstoneBlockEntities tickers = new RedstoneBlockEntities();

    void install(ServerLevel level, ChunkPos pos, CompoundTag info, long saved) {
        long key = pos.toLong();
        started.remove(key);
        pending.remove(key);
        if (!info.getBoolean("live")) {
            torches.restore(level, pos, info, saved, level.getGameTime());
            return;
        }
        torches.forget(level, key);
        // 不持有整个地形或区块对象。若在激活前再次迁移，仍可直接转交未消费的相对状态。
        pending.put(key, new Arrival(info.getUUID("origin"), RedstoneTorchHistory.deferred(info)));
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
        torches.forget(level, key);
    }

    public boolean waiting(long pos) {
        return !pending.isEmpty() && pending.containsKey(pos);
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

    /**
     * 入口在本刻时间更新后、原版收集第一条方块计划刻之前。只读现有 holder 和票据，
     * 没有 getChunk、同步等待或额外强加载。普通卸载、纯渲染列和其他来源不参与等待。
     * 同一来源的相邻活动列作为一片开始，避免一个容器已有物品而另一边的漏斗还没有资格执行。
     */
    public void begin(ServerLevel level) {
        timeline.resumed();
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
            if (started.contains(key) && chunk != null && level.areEntitiesLoaded(key) && source.isPositionTicking(key))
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
        // 这一刻马上要执行。冻结时剩 1 刻的任务现在应到期，不能再白等一刻。
        long base = level.getGameTime() - 1L;
        ready.forEach((key, chunk) -> {
            started.remove(key.longValue());
            var arrival = pending.remove(key.longValue());
            if (arrival.torches() != null) torches.restore(level, chunk.getPos(), arrival.torches(), base, base);
            chunk.unpackTicks(base);
        });
    }
}
