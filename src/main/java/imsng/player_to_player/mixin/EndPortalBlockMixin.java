package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.EndPortalTransit;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.EndPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** 保留原版碰撞形状、骑乘及维度存在性判定。只有确定发生的物料穿越才可能等待。 */
@Mixin(EndPortalBlock.class)
public abstract class EndPortalBlockMixin {
    @WrapOperation(method = "entityInside", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;changeDimension(Lnet/minecraft/server/level/ServerLevel;)Lnet/minecraft/world/entity/Entity;"))
    private Entity player_to_player$holdMaterial(Entity actor, ServerLevel target, Operation<Entity> original,
                                                 BlockState state, Level level, BlockPos pos, Entity entity) {
        return EndPortalTransit.hold(actor, target, pos) ? null : original.call(actor, target);
    }
}
