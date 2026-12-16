package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;

import java.util.Comparator;

/**
 * 原版 PlayerList.respawn 会先移除死者，再同步读床、锚或主世界出生点。受管世界的目标列
 * 可能还在别组手中，必须在移除之前异步等到落点。等待期间旧玩家仍可随本组完成合并，
 * 已经脱离世界的玩家仅携带状态，接管后仍须按新组的授权准备真实落点。
 * 所有检查和续票仅在服务器主线程上执行。
 */
public final class RespawnGate {
    /** 只记录玩家已经按下重生。跨组接管时跟随玩家 NBT，不传递旧连接、坐标或旧组授权。 */
    public interface Request {
        boolean player_to_player$waitingForRespawn();
        void player_to_player$setWaitingForRespawn(boolean waiting);
        boolean player_to_player$detachedLogin();
    }

    private static final TicketType<ChunkPos> LOADING = TicketType.create(
            "player_to_player:respawn", Comparator.comparingLong(ChunkPos::toLong), 40);

    private RespawnGate() {
    }

    public static boolean ready(ServerPlayer player) {
        if (GroupRuntime.isExitDraining() || !GroupRuntime.canSimulate()) return false;
        BlockPos bed = player.getRespawnPosition();
        ServerLevel target = player.server.getLevel(player.getRespawnDimension());
        if (bed != null && target != null) {
            if (!prepare(target, bed)) return false;
            // 1.20.4 最后一个参数为 true 时只验证可用性，不消耗重生锚。原版最终执行时
            // 才真正扣除一次充能。床已破坏或锚失效时还需确认回退出生点。
            if (Player.findRespawnPositionAndUseSpawnBlock(target, bed, player.getRespawnAngle(),
                    player.isRespawnForced(), true).isPresent()) return true;
        }
        ServerLevel overworld = player.server.overworld();
        return prepare(overworld, overworld.getSharedSpawnPos());
    }

    /** 末地平台也会同步读写邻列，和重生共用这张有限期的短票，离开传送门自动到期。 */
    static boolean prepare(ServerLevel level, BlockPos spawn) {
        ChunkClaimClient claims = GroupRuntime.claims();
        if (claims == null) return false;
        ChunkPos center = new ChunkPos(spawn);
        var source = level.getChunkSource();
        // 一圈 FULL 覆盖床两侧和锚周边的候选站位，也覆盖位于列边界的碰撞查询。
        // 短票交由原版距离管理器触发正常认领与冲突合并，断开后自动过期。
        source.addRegionTicket(LOADING, center, 1, center);
        String dimension = level.dimension().location().toString();
        for (int x = center.x - 1; x <= center.x + 1; x++) {
            for (int z = center.z - 1; z <= center.z + 1; z++) {
                if (!claims.isClaimed(new ChunkKey(dimension, x, z)) || source.getChunkNow(x, z) == null) {
                    return false;
                }
            }
        }
        return true;
    }
}
