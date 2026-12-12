package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** 工作服处理移动包和矿车运动时检查沿途区块。只在主线程读取现有状态，不提前取得票据或等待网络。 */
public final class MovementBoundary {
    private MovementBoundary() {
    }

    public static boolean allows(ServerLevel level, Entity mover, double targetX, double targetZ) {
        if (!GroupRuntime.isManagedLevel(level)) return true;
        double x = mover.getX(), z = mover.getZ();
        if (targetX == x && targetZ == z) return true;
        return canCross(mover.getBoundingBox(), x, z, targetX, targetZ, readyIn(level));
    }

    private static Ready readyIn(ServerLevel level) {
        ChunkClaimClient claims = GroupRuntime.claims();
        // 授权可能只是中转来的快照，FULL 也可能来自正在卸载的旧缓存，两个条件缺一不可。
        // getChunkNow 只查看缓存及已完成的 FULL future，不能在这里改用同步 getChunk。
        return (cx, cz) -> claims != null && claims.isClaimed(new ChunkKey(level.dimension().location().toString(), cx, cz))
                && level.getChunkSource().getChunkNow(cx, cz) != null;
    }

    public static boolean allowsRail(ServerLevel level, Entity cart, double railX, double railZ, double maxSpeed) {
        if (!GroupRuntime.isManagedLevel(level)) return true;
        return canFollowRail(cart.getBoundingBox(), cart.getX(), cart.getZ(), railX, railZ,
                cart.getDeltaMovement(), cart.isVehicle(), maxSpeed, readyIn(level));
    }

    /**
     * 1.20.4 的 moveAlongTrack 先用 setPos 把矿车对齐到轨道，再从对齐点调用 move。
     * 弯道上这两段可能方向不同，即使车速为零，对齐也可能把碰撞箱推入隔壁区块。
     * 在第一次写位置前验证整条折线，不让矿车只走完前半段，也不需要回滚实体分区。
     */
    static boolean canFollowRail(AABB box, double x, double z, double railX, double railZ,
                                 Vec3 velocity, boolean occupied, double maxSpeed, Ready ready) {
        if (x != railX || z != railZ) {
            if (!canCross(box, x, z, railX, railZ, ready)) return false;
            box = box.move(railX - x, 0, railZ - z);
        }
        // 此时原版已完成坡度、乘客推动和刹车计算。这里只读速度，按后续 move 的入参逐轴限速。
        double scale = occupied ? 0.75 : 1.0;
        double endX = railX + Mth.clamp(velocity.x * scale, -maxSpeed, maxSpeed);
        double endZ = railZ + Mth.clamp(velocity.z * scale, -maxSpeed, maxSpeed);
        return canCross(box, railX, railZ, endX, endZ, ready);
    }

    @FunctionalInterface
    interface Ready {
        boolean at(int x, int z);
    }

    /**
     * 沿水平位移扫过实体的实际碰撞箱。只查终点会漏掉高速穿过的区块，只查中心线则会
     * 让宽载具斜切进未就绪的边角。逐列算箱体与该列相交的时间，再取这段时间内的 Z 范围，
     * 因而对角线移动也只访问沿途区块，不要求包围整个运动轨迹的大矩形全部加载。
     */
    static boolean canCross(AABB box, double x, double z, double targetX, double targetZ, Ready ready) {
        double dx = targetX - x, dz = targetZ - z;
        int originX = chunk(x), originZ = chunk(z);
        int minX = chunk(box.minX + Math.min(0, dx));
        int maxX = lastChunk(box.maxX + Math.max(0, dx));
        int minZ = chunk(box.minZ + Math.min(0, dz));
        int maxZ = lastChunk(box.maxZ + Math.max(0, dz));
        // 通常移动不会跨区块。包括站在区块内只转头或上下移动，都不用查询归属表。
        if (minX == originX && maxX == originX && minZ == originZ && maxZ == originZ) return true;

        for (int cx = minX; cx <= maxX; cx++) {
            double start = 0, end = 1;
            if (dx != 0) {
                double left = (cx * 16.0 - box.maxX) / dx;
                double right = (cx * 16.0 + 16.0 - box.minX) / dx;
                start = Math.max(0, Math.min(left, right));
                end = Math.min(1, Math.max(left, right));
            }
            int firstZ = chunk(box.minZ + dz * (dz >= 0 ? start : end));
            int lastZ = lastChunk(box.maxZ + dz * (dz >= 0 ? end : start));
            for (int cz = firstZ; cz <= lastZ; cz++) {
                // 登录或传送后碰撞箱可能已跨在边界上，允许平行移动和退回已知区域。
                // 只要继续往邻区深入就重新检查，即便中心点尚未越过边界。
                if ((cx - originX) * dx <= 0 && (cz - originZ) * dz <= 0) continue;
                if (!ready.at(cx, cz)) return false;
            }
        }
        return true;
    }

    private static int chunk(double coordinate) {
        return (int) Math.floor(coordinate) >> 4;
    }

    private static int lastChunk(double exclusiveMax) {
        // 碰撞箱的上界为开区间，恰好贴住区块面时仍允许继续沿面移动。零附近也需向下取整。
        return chunk(Math.nextDown(exclusiveMax));
    }
}
