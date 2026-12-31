package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.MachineAccess;
import imsng.player_to_player.runtime.WorkerBootstrap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** 只围绕真正运行的 ticker 建立来源，不遍历休眠占位项，也不额外调用第三方 getPos。 */
@Mixin(targets = "net.minecraft.world.level.chunk.LevelChunk$BoundTickingBlockEntity")
abstract class MachineTickerMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/entity/BlockEntityTicker;tick("
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;"
                    + "Lnet/minecraft/world/level/block/state/BlockState;"
                    + "Lnet/minecraft/world/level/block/entity/BlockEntity;)V"))
    private void player_to_player$observe(BlockEntityTicker<?> ticker, Level level, BlockPos pos,
                                         BlockState state, BlockEntity entity, Operation<Void> original) {
        if (WorkerBootstrap.simulationLinksEnabled() && level instanceof ServerLevel serverLevel && pos != null
                && GroupRuntime.isManagedLevel(serverLevel) && serverLevel.getServer().isSameThread()) {
            MachineAccess.ticking(serverLevel, pos, () -> original.call(ticker, level, pos, state, entity));
        } else {
            original.call(ticker, level, pos, state, entity);
        }
    }
}
