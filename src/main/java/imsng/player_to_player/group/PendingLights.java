package imsng.player_to_player.group;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongFunction;

/**
 * 方块改变后，原版光照在另一线程传播。区块的 isLightCorrect 只表示初次照明完成，
 * 不保证这一次方块改动已经反映在光层内。在 POST_UPDATE 确认前只能传递地形，
 * 不能让接管方把旧光当作已经计算完的结果。每个维度独立，所有状态只由主线程读写。
 */
public final class PendingLights {
    public interface Owner {
        PendingLights player_to_player$pendingLights();
    }

    static final int BUDGET = 128;
    private static final int LIMIT = 8192;
    private static final class Column {
        final long key;
        CompletableFuture<?> fence;
        boolean changed = true;

        Column(long key) { this.key = key; }
    }

    private final Long2ObjectOpenHashMap<Column> jobs = new Long2ObjectOpenHashMap<>();
    private final ArrayDeque<Column> order = new ArrayDeque<>();
    private boolean overflow;
    private boolean warned;

    public static PendingLights of(ServerLevel level) {
        return ((Owner) level).player_to_player$pendingLights();
    }

    /** 同一刻同列的开关、液体和区段状态变化只需一份证明。 */
    public void changed(long key) {
        if (overflow) return;
        var job = jobs.get(key);
        if (job != null) {
            job.changed = true;
            return;
        }
        if (jobs.size() >= LIMIT) {
            // 不能因丢弃了无法追踪的坐标误报光照完成。本维度余下时间退回由读取方重新照明。
            overflow = true;
            jobs.clear();
            order.clear();
            LoggerFactory.getLogger("player_to_player/light").warn(
                    "[P2P-DIAG] event=light_queue_full limit={} 本维度后续交接将重算光照", LIMIT);
            return;
        }
        job = new Column(key);
        jobs.put(key, job);
        order.addLast(job);
    }

    static void tick(ServerLevel level) {
        var pending = of(level);
        if (pending.order.isEmpty()) return;
        var engine = level.getChunkSource().getLightEngine();
        pending.advance(key -> engine.waitForPendingTasks(ChunkPos.getX(key), ChunkPos.getZ(key)));
    }

    /** 只提交带区块优先级的光照完成标记，不取区块、不增添票据、不在服务器线程等待。 */
    void advance(LongFunction<CompletableFuture<?>> submit) {
        int remaining = Math.min(order.size(), BUDGET);
        for (int i = 0; i < remaining; i++) {
            var job = order.removeFirst();
            if (job.fence != null && job.fence.isDone()) {
                if (!job.changed && !job.fence.isCompletedExceptionally()) {
                    jobs.remove(job.key);
                    continue;
                }
                // 旧任务完成前本列再次变化，或任务异常 / 取消，需等待下一轮真正成功的任务。
                job.fence = null;
            }
            if (job.fence == null) {
                job.changed = false;
                try {
                    job.fence = Objects.requireNonNull(submit.apply(job.key));
                } catch (RuntimeException failure) {
                    if (!warned) LoggerFactory.getLogger("player_to_player/light").warn(
                            "[P2P-DIAG] event=light_wait_failed type={} 受影响的交接列将重算光照",
                            failure.getClass().getSimpleName());
                    warned = true;
                }
            }
            order.addLast(job);
        }
    }

    /**
     * 水平传播可达 15 格，角落光源也会影响对角列。只撤销独立快照里的完成标记。
     * 保留各光层和扩展字段，由接管时的原版 / 光照模组按自身格式重新计算。
     */
    void protect(ChunkPos pos, CompoundTag tag) {
        if ((!overflow && jobs.isEmpty()) || !tag.contains("isLightOn")) return;
        for (int x = -1; x <= 1; ++x) {
            for (int z = -1; z <= 1; ++z) {
                if (overflow || jobs.containsKey(ChunkPos.asLong(pos.x + x, pos.z + z))) {
                    tag.remove("isLightOn");
                    return;
                }
            }
        }
    }
}
