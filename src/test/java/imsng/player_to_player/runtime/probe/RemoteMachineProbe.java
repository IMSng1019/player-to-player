package imsng.player_to_player.runtime.probe;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 只装入独立 Loom 测试进程的模拟机器。没有调用金织的接口和任何合并实现，
 * 每次真实信标演算时只查另一列是否已加载，不额外给那一列添加票据。
 */
@Mixin(value = BeaconBlockEntity.class, remap = false)
abstract class RemoteMachineProbe {
    @Inject(method = "tick", at = @At("HEAD"))
    private static void sample(Level level, BlockPos pos, BlockState state, BeaconBlockEntity machine, CallbackInfo ci) {
        if (level instanceof ServerLevel server && pos.getX() == 2 && pos.getY() == 112 && pos.getZ() == 2)
            server.getChunkSource().getChunkNow(400, 0);
    }
}
