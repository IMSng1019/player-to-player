package imsng.player_to_player.group;

import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import imsng.player_to_player.mixin.DistanceManagerAccess;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.SplitRegion;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * 生成完成后，原版仍按票据传播等级保留一圈调度槽。重载同一片地形时，这一圈中的
 * 大量 holder 从未请求过 EMPTY，所以可以在保留传播等级的同时归还已经闲置的数据。
 * 分离时等待玩家离开且世界已冻结。平时只在长时间没有新加载后，分批清除纯结构缓存。
 */
public final class GenerationFringe {
    private static final int SPLIT_BATCH = 32;
    private static final int IDLE_BATCH = 8;
    private static final int QUIET_TICKS = 400;
    private int quietTicks = -1;

    /** 每个维度独立计时。任何新加载都打断本轮清理，避免跑图时反复释放、申请同一条边。 */
    public void onLoad() {
        quietTicks = 0;
    }

    /** 平时不轮询整个世界。闲置后按每 tick 八列的上限渐进回收，等网络写回跟上再继续。 */
    public boolean idleDue(ServerLevel level) {
        if (quietTicks < 0) return false;
        if (quietTicks < QUIET_TICKS) {
            quietTicks++;
            return false;
        }
        var releases = GroupRuntime.preUnloads();
        return GroupRuntime.isManagedLevel(level) && !GroupRuntime.isExitDraining()
                && GroupRuntime.canSimulate() && !SplitMonitor.busy()
                && GroupRuntime.claims() != null && releases != null && releases.hasIdleCapacity();
    }

    /** 选出候选后若耗尽时间预算，避免下一 tick 再次扫描全部 holder 并无效地复制调度表。 */
    public void deferIdle() {
        if (quietTicks >= QUIET_TICKS) quietTicks = QUIET_TICKS - 20;
    }

    /** 没有区块数据、没有待执行的 EMPTY 加载或保存任务，且至多需要结构起点。 */
    static boolean vacant(ChunkHolder holder) {
        var save = holder.getChunkToSave();
        var read = holder.getFutureIfPresentUnchecked(ChunkStatus.EMPTY);
        return outer(holder) && save.isDone() && !save.isCompletedExceptionally() && save.getNow(null) == null
                && read.isDone() && !read.isCompletedExceptionally() && read.getNow(null).left().isEmpty()
                && holder.getLastAvailable() == null;
    }

    private static boolean outer(ChunkHolder holder) {
        int ticket = holder.getTicketLevel();
        // 1.20.4 最外一层仍满足 isLoaded，但 generationStatus(45) 已经是 EMPTY。
        var stage = ChunkLevel.generationStatus(ticket);
        return ChunkLevel.isLoaded(ticket) && (stage == ChunkStatus.STRUCTURE_STARTS || stage == ChunkStatus.EMPTY)
                && holder.getFullChunk() == null;
    }

    /** 记录旧槽及其原始等级。卸载期间不能从已降级的 holder 反推原来的传播值。 */
    public record Candidate(ChunkHolder holder, int ticket) { }

    /**
     * 原版邻区生成任务可能仍引用候选区块。按最大生成距离再加预约的四邻保护，连同已经进入
     * pendingUnloads 的任务一起检查。远处等待其他组授权的请求不得阻塞本次分离。
     */
    static boolean near(List<SplitRegion> regions, String dimension, int x, int z, int margin) {
        for (var region : regions) {
            if (dimension.equals(region.dimension())
                    && (long) x >= (long) region.minX() - margin && (long) x <= (long) region.maxX() + margin
                    && (long) z >= (long) region.minZ() - margin && (long) z <= (long) region.maxZ() + margin) {
                return true;
            }
        }
        return false;
    }

    public List<Candidate> select(ServerLevel level, List<SplitRegion> regions) {
        var claims = GroupRuntime.claims();
        if (claims == null || !GroupRuntime.isManagedLevel(level)) return List.of();
        boolean idle = regions.isEmpty();
        // 有未完成任务时最多每秒重新检查一次。确认没有候选后休眠，下一次真实读才重新计时。
        if (idle) deferIdle();
        String dimension = level.dimension().location().toString();
        if (!idle && regions.stream().noneMatch(r -> r.dimension().equals(dimension))) return List.of();
        var map = level.getChunkSource().chunkMap;
        var access = (ChunkMapSplitAccess) map;
        var distance = (DistanceManagerAccess) map.getDistanceManager();
        int margin = ChunkStatus.maxDistance() + 1;
        for (var pending : access.player_to_player$pendingUnloads().values()) {
            var pos = pending.getPos();
            if (idle || near(regions, dimension, pos.x, pos.z, margin)) return List.of();
        }
        if (!distance.player_to_player$futureUpdates().isEmpty()) return List.of();
        var result = new ArrayList<Candidate>();
        // 不能只看外圈本身。某个邻区的生成任务可能仍持有本列，即使本列的结构阶段已完成。
        // 快照或保存链尚在推进时推迟整批，不手动清 future，不更改任何真实票据。
        for (var holder : access.player_to_player$updatingChunks().values()) {
            var pos = holder.getPos();
            if (!idle && !near(regions, dimension, pos.x, pos.z, margin)) continue;
            var save = holder.getChunkToSave();
            if (!save.isDone() || save.isCompletedExceptionally()) return List.of();
            if (result.size() == (idle ? IDLE_BATCH : SPLIT_BATCH) || !outer(holder) || save.getNow(null) == null) continue;
            // 无分离预约时只考虑从未推进过生物群系、光照或实体加载的结构起点缓存。
            // 不主动清退已有完整地形、雕刻结果或因票据降级而处于外圈的旧 FULL。
            if (idle && (save.getNow(null).getStatus() != ChunkStatus.STRUCTURE_STARTS
                    || holder.getLastAvailableStatus() != ChunkStatus.STRUCTURE_STARTS)) continue;
            var key = new ChunkKey(dimension, pos.x, pos.z);
            if (!idle && regions.stream().noneMatch(r -> r.protects(key))) continue;
            var direct = distance.player_to_player$tickets().get(pos.toLong());
            if (direct != null && !direct.isEmpty()) continue;
            if (level.areEntitiesLoaded(pos.toLong()) || !claims.isClaimed(key)) continue;
            result.add(new Candidate(holder, holder.getTicketLevel()));
        }
        if (idle) quietTicks = result.isEmpty() ? -1 : QUIET_TICKS;
        return result;
    }
}
