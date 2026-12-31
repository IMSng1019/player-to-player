package imsng.player_to_player.mixin;

import imsng.player_to_player.group.MachineAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 直接访问目标方块实体。只被动记录位置，读取成功与否继续由原版及现有认领门控决定。 */
@Mixin(Level.class)
abstract class MachineTargetMixin {
    @Inject(method = "getBlockEntity", at = @At("HEAD"))
    private void player_to_player$observe(BlockPos pos, CallbackInfoReturnable<BlockEntity> callback) {
        if ((Object) this instanceof ServerLevel level && pos != null)
            MachineAccess.accessed(level, pos.getX() >> 4, pos.getZ() >> 4, true);
    }
}
