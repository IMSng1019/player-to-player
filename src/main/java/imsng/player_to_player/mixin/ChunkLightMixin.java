package imsng.player_to_player.mixin;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.PendingLights;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 观察原版真正交给光照引擎的变化，不重写光照算法，也不重复调用模组方块的属性查询。
 * 区段空/非空变化和普通发光、遮光变化都必须覆盖，未接管世界不登记。
 */
@Mixin(LevelChunk.class)
abstract class ChunkLightMixin {
    @Inject(method = "setBlockState", require = 0, at = {
            @At(value = "INVOKE", shift = At.Shift.AFTER, target =
                    "Lnet/minecraft/world/level/lighting/LevelLightEngine;checkBlock(Lnet/minecraft/core/BlockPos;)V"),
            @At(value = "INVOKE", shift = At.Shift.AFTER, target =
                    "Lnet/minecraft/world/level/lighting/LevelLightEngine;updateSectionStatus(Lnet/minecraft/core/BlockPos;Z)V")
    })
    private void player_to_player$lightPending(BlockPos pos, BlockState state, boolean moved,
                                              CallbackInfoReturnable<BlockState> callback) {
        var chunk = (LevelChunk) (Object) this;
        if (chunk.getLevel() instanceof ServerLevel level && GroupRuntime.isManagedLevel(level)
                && level.getServer().isSameThread()) PendingLights.of(level).changed(chunk.getPos().toLong());
    }
}
