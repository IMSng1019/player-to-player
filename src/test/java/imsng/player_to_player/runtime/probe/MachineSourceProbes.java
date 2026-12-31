package imsng.player_to_player.runtime.probe;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.animal.Bee;
import org.spongepowered.asm.mixin.Shadow;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 装入独立游戏进程的三种普通模组行为。没有调用金织 API，灯和流体在计划刻仅查询远端的
 * FULL 缓存。移动设备和乘客分别读取第三、第四列，任何一条调用栈缺失都会使测试失败。
 */
@Mixin(value = RedstoneLampBlock.class, remap = false)
abstract class ScheduledDeviceProbe {
    @Inject(method = "tick", at = @At("HEAD"))
    private void sample(BlockState state, ServerLevel level, BlockPos pos, RandomSource random, CallbackInfo ci) {
        if (!pos.equals(new BlockPos(2, 112, 2))) return;
        level.getChunkSource().getChunkNow(400, 0);
        level.scheduleTick(pos, state.getBlock(), 4);
    }
}

@Mixin(value = FluidState.class, remap = false)
abstract class FluidDeviceProbe {
    @Inject(method = "tick", at = @At("HEAD"))
    private void sample(Level level, BlockPos pos, CallbackInfo ci) {
        if (!(level instanceof ServerLevel server) || !pos.equals(new BlockPos(6, 112, 6))) return;
        server.getChunkSource().getChunkNow(401, 0);
        server.scheduleTick(pos, ((FluidState) (Object) this).getType(), 4);
    }
}

/** 固定原版蜜蜂和巢的位置，直接运行原版的蜂巢核对。它没有远程仓储含义。 */
@Mixin(value = Bee.class, remap = false)
abstract class BeeLookupProbe {
    @Shadow BlockPos hivePos;
    @Shadow abstract boolean isHiveValid();

    @Inject(method = "tick", at = @At("HEAD"))
    private void checkHive(CallbackInfo ci) {
        var bee = (Bee) (Object) this;
        if (!bee.getTags().contains("lab_bee")) return;
        hivePos = new BlockPos(33, 112, 5);
        if (!isHiveValid()) throw new AssertionError("测试蜂巢应在原版搜索范围内");
        if (bee.addTag("lab_bee_valid")) System.out.println("SPLIT_PROBE_BEE_VALID");
    }
}

@Mixin(value = ArmorStand.class, remap = false)
abstract class MobileDeviceProbe {
    @Inject(method = "tick", at = @At("HEAD"))
    private void sample(CallbackInfo ci) {
        var device = (ArmorStand) (Object) this;
        if (!(device.level() instanceof ServerLevel server) || !device.getTags().contains("lab_device")) return;
        int z = device.isPassenger() ? -1 : 1;
        if (server.getChunkSource().getChunkNow(400, z) != null)
            server.getBlockEntity(new BlockPos(400 * 16 + 3, 110, z * 16 + 6));
    }
}
