package imsng.player_to_player.group;

import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import imsng.player_to_player.mixin.EntityPortalAccess;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;

import java.util.Comparator;

/**
 * 原版 PortalForcer 在实体刻中同步等待 POI 和候选出口。若这时还要先合并，旧主又必须等
 * 本刻结束才能交权，就会循环等待。这里只为已经达到穿门条件的实体异步准备原版将要读取的列。
 * 不提前产生 PORTAL 票据，不自行选择或创建出口。离开后 UNKNOWN 短票按原版规则失效。
 */
public final class NetherPortalGate {
    private NetherPortalGate() { }

    /**
     * 下界门在上一刻登记接触，下一刻才尝试换维。必须区分已接触与确实被授权等待挡住，
     * 否则会错误阻止原版在第一刻末尾就能完成的漏斗吸取。
     */
    public interface WaitingItem {
        boolean player_to_player$waitingForExit();
        void player_to_player$waitingForExit(boolean waiting);
    }

    public static boolean material(Entity entity) {
        return entity instanceof ItemEntity || entity instanceof AbstractMinecart;
    }

    /** 入口仅被管理中的服务端主线程调用。原版对乘客、冷却、传送等待时长的限制保留。 */
    public static boolean waiting(Entity entity, ServerLevel from) {
        var portal = (EntityPortalAccess) entity;
        if (!portal.player_to_player$insidePortal() || portal.player_to_player$portalTime() < entity.getPortalWaitTime()
                || !GroupRuntime.isManagedLevel(from) || !from.getServer().isNetherEnabled()
                || entity.isPassenger() || !entity.canChangeDimensions() || entity.isOnPortalCooldown()) return false;
        var target = from.getServer().getLevel(from.dimension() == Level.NETHER ? Level.OVERWORLD : Level.NETHER);
        if (target == null || !GroupRuntime.isManagedLevel(target)) return false;
        var entrance = portal.player_to_player$portalEntrance();
        if (entrance == null) return false;
        var door = from.getChunkSource().getChunkNow(entrance.getX() >> 4, entrance.getZ() >> 4);
        // 原版使用上一轮实体碰撞已经登记的接触。即便红石在两次实体刻之间熄灭门，
        // 找出口仍会继续，findDimensionEntryPoint 会自行处理入口方块已不存在的情况。
        // 仅防止等待中的物料被外力推开、或入口列已不在本世界时继续使用旧坐标。
        if (door == null || !entity.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(entrance))) {
            portal.player_to_player$insidePortal(false);
            return false;
        }

        double scale = DimensionType.getTeleportationScale(from.dimensionType(), target.dimensionType());
        var center = target.getWorldBorder().clampToBounds(entity.getX() * scale, entity.getY(), entity.getZ() * scale);
        int distance = target.dimension() == Level.NETHER ? 16 : 128;
        // 与 1.20.4 PoiManager.ensureLoadedAndValid 相同，只读 EMPTY，不能为搜索范围生成完整地形。
        if (!available(target, new ChunkPos(center), distance / 16, ChunkStatus.EMPTY)) return true;
        var candidates = target.getPoiManager().getInSquare(type -> type.is(PoiTypes.NETHER_PORTAL),
                        center, distance, PoiManager.Occupancy.ANY)
                .map(record -> record.getPos()).filter(target.getWorldBorder()::isWithinBounds)
                .sorted(Comparator.comparingDouble((BlockPos pos) -> pos.distSqr(center)).thenComparingInt(BlockPos::getY))
                .iterator();
        while (candidates.hasNext()) {
            var pos = candidates.next();
            var chunk = new ChunkPos(pos);
            if (!available(target, chunk, 0, ChunkStatus.FULL)) return true;
            var full = target.getChunkSource().getChunkNow(chunk.x, chunk.z);
            if (full == null) return true;
            if (!full.getBlockState(pos).hasProperty(BlockStateProperties.HORIZONTAL_AXIS)) continue;
            // 大门框最大宽度为 21 格。左右最多跨两列，均在成功传送后原版半径三的票内。
            return !available(target, chunk, 2, ChunkStatus.FULL);
        }
        // 原版非玩家找不到门时不会创建门，继续让原版处理失败和冷却。玩家可触发建门搜索。
        return entity instanceof ServerPlayer && !available(target, new ChunkPos(center), 2, ChunkStatus.FULL);
    }

    /**
     * 不调用会 managedBlock 的 ServerChunkCache.getChunkFuture。先登记与 getChunk 相同的
     * UNKNOWN 票据，等正常的 DistanceManager 更新建立 holder 后，仅启动并轮询原版 future。
     * 任何一次拒绝、取消或尚未交付都不能当成空地形或放行信号。
     */
    private static boolean available(ServerLevel level, ChunkPos center, int radius, ChunkStatus status) {
        var claims = GroupRuntime.claims();
        if (claims == null || GroupRuntime.isExitDraining()) return false;
        var cache = level.getChunkSource();
        var holders = ((ChunkMapSplitAccess) cache.chunkMap).player_to_player$updatingChunks();
        var manager = cache.chunkMap.getDistanceManager();
        int ticket = ChunkLevel.byStatus(status);
        boolean ready = true;
        for (int x = center.x - radius; x <= center.x + radius; x++) {
            for (int z = center.z - radius; z <= center.z + radius; z++) {
                var holder = holders.get(ChunkPos.asLong(x, z));
                var key = new ChunkKey(level.dimension().location().toString(), x, z);
                var pos = new ChunkPos(x, z);
                // 较强的现有票据已经覆盖这次读取。若仅靠本次 UNKNOWN 票据达到所需等级，
                // 即便这一列已到位也要续到整片就绪，否则中心列和外圈会交替降级、永远错开。
                if (holder != null && holder.getTicketLevel() < ticket && claims.isClaimed(key)
                        && cache.getChunkNow(x, z) != null) continue;
                manager.addTicket(TicketType.UNKNOWN, pos, ticket, pos);
                if (holder == null || holder.getTicketLevel() > ticket) {
                    ready = false;
                    continue;
                }
                var future = holder.getOrScheduleFuture(status, cache.chunkMap);
                var completed = future.isCompletedExceptionally() ? null : future.getNow(null);
                if (completed == null || completed.left().isEmpty() || !claims.isClaimed(key)
                        || status == ChunkStatus.FULL && cache.getChunkNow(x, z) == null) {
                    ready = false;
                    claims.renewLandingContact(key, System.nanoTime());
                }
            }
        }
        return ready;
    }
}
