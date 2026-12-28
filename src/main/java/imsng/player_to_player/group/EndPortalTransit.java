package imsng.player_to_player.group;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;

/**
 * 只在原版末地门已经判定形状相交、准备调用 changeDimension 时登记。高速落沙与掉落物
 * 可能下一刻就离开门面，不能依靠重复碰撞。等待时不移动、不叠加重力、不预先创建目标副本。
 * 唯一的待处理记录随原实体销毁。普通卸载不额外强保，在线换主时随机器实体的附属列交接。
 */
public final class EndPortalTransit {
    private EndPortalTransit() { }

    public record Contact(BlockPos door, Vec3 velocity) { }

    /** 只用于落沙在同一轮 move 里既触地又碰到末地门的情况。 */
    public interface Landing {
        void player_to_player$finishLanding(Runnable cross);
    }

    public interface Pending {
        Contact player_to_player$contact();
        void player_to_player$contact(Contact contact);
    }

    public static boolean material(Entity entity) {
        return entity instanceof FallingBlockEntity || entity instanceof ItemEntity;
    }

    public static boolean hold(Entity entity, ServerLevel target, BlockPos door) {
        if (!material(entity) || !(entity.level() instanceof ServerLevel source)
                || !GroupRuntime.isManagedLevel(source) || !GroupRuntime.isManagedLevel(target)
                || !GroupRuntime.canSimulate() || GroupRuntime.isExitDraining()) return false;
        var waiting = (Pending) entity;
        if (waiting.player_to_player$contact() != null) return true;
        if (PortalPreloader.readyToChange(entity, target)) return false;
        waiting.player_to_player$contact(new Contact(door.immutable(), entity.getDeltaMovement()));
        return true;
    }

    /** move 最后仍可能按所在方块计算速度乘数。换维使用的是碰撞当时、施加阻力之前的向量。 */
    public static boolean stopAfterContact(Entity entity) {
        var contact = ((Pending) entity).player_to_player$contact();
        if (contact == null) return false;
        entity.setDeltaMovement(contact.velocity());
        return true;
    }

    /**
     * 在原版给 tickCount 加一前重试。只查看已存在的源列，目的地继续走原有短票与授权检查。
     * 若实体被活塞移开或门已拆除，则撤销旧接触，不让一条过期请求在其他位置触发传送。
     */
    public static boolean resume(ServerLevel level, Entity entity) {
        if (!material(entity)) return false;
        var waiting = (Pending) entity;
        var contact = waiting.player_to_player$contact();
        if (contact == null) return false;
        BlockPos door = contact.door();
        var chunk = level.getChunkSource().getChunkNow(door.getX() >> 4, door.getZ() >> 4);
        if (!GroupRuntime.isManagedLevel(level) || chunk == null || entity.level() != level
                || !entity.canChangeDimensions() || entity.isRemoved()) {
            waiting.player_to_player$contact(null);
            return false;
        }
        var state = chunk.getBlockState(door);
        if (!state.is(Blocks.END_PORTAL) || !Shapes.joinIsNotEmpty(
                Shapes.create(entity.getBoundingBox().move(-door.getX(), -door.getY(), -door.getZ())),
                state.getShape(level, door), BooleanOp.AND)) {
            waiting.player_to_player$contact(null);
            return false;
        }
        var target = level.getServer().getLevel(level.dimension() == Level.END ? Level.OVERWORLD : Level.END);
        if (target == null) {
            waiting.player_to_player$contact(null);
            return false;
        }
        if (!PortalPreloader.readyToChange(entity, target)) return true;
        waiting.player_to_player$contact(null);
        entity.setDeltaMovement(contact.velocity());
        // 1.20.4 在 move 内完成换维后，源端 FallingBlockEntity.tick 仍会结算本次着地。
        // 单独调用 entityInside 会漏掉这个分支。保留原版的放置、掉落、游戏规则和模组回调，
        // 不凭物品类型补发沙子。仅对原版实现续接，避免二次进入自定义落沙子类的 tick。
        if (entity.getClass() == FallingBlockEntity.class && entity.onGround()) {
            ((Landing) entity).player_to_player$finishLanding(() -> state.entityInside(level, door, entity));
            return true;
        }
        // 让原版再次检查真实入口并处理换维、黑曜石平台和源实体移除，不手工生成或复制实体。
        state.entityInside(level, door, entity);
        return entity.isRemoved() || waiting.player_to_player$contact() != null;
    }
}
