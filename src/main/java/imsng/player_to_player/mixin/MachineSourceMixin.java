package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.MachineAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 非方块实体的设备也能在计划刻、随机刻、方块事件或移动中访问远处机器。只围绕实际调用建立
 * 来源，保留原始参数、返回值、随机源和异常。优化模组若替换了某个调用点，缺少该项观察时
 * 仍可走空间门控、命名网络或主动声明，不应当因此使整台物理服务器无法启动。
 */
@Mixin(ServerLevel.class)
abstract class MachineSourceMixin {
    @WrapOperation(method = {"tickBlock", "tickChunk"}, require = 0, at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;tick("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/util/RandomSource;)V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/state/BlockState;randomTick("
                    + "Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;Lnet/minecraft/util/RandomSource;)V")
    })
    private void player_to_player$blockSource(BlockState state, ServerLevel level, BlockPos pos, RandomSource random,
                                               Operation<Void> original) {
        if (MachineAccess.observing(level)) {
            MachineAccess.during(level, pos, true, () -> original.call(state, level, pos, random));
        } else original.call(state, level, pos, random);
    }

    @WrapOperation(method = "tickFluid", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/material/FluidState;tick("
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)V"))
    private void player_to_player$fluidSource(FluidState state, Level level, BlockPos pos, Operation<Void> original) {
        if (level instanceof ServerLevel server && MachineAccess.observing(server)) {
            MachineAccess.during(server, pos, true, () -> original.call(state, level, pos));
        } else original.call(state, level, pos);
    }

    @WrapOperation(method = "tickChunk", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/material/FluidState;randomTick("
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/util/RandomSource;)V"))
    private void player_to_player$randomFluidSource(FluidState state, Level level, BlockPos pos, RandomSource random,
                                                   Operation<Void> original) {
        if (level instanceof ServerLevel server && MachineAccess.observing(server)) {
            MachineAccess.during(server, pos, true, () -> original.call(state, level, pos, random));
        } else original.call(state, level, pos, random);
    }

    @WrapOperation(method = "doBlockEvent", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;triggerEvent("
                    + "Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;II)Z"))
    private boolean player_to_player$eventSource(BlockState state, Level level, BlockPos pos, int type, int data,
                                                Operation<Boolean> original) {
        if (level instanceof ServerLevel server && MachineAccess.observing(server)) {
            return MachineAccess.during(server, pos, true, () -> original.call(state, level, pos, type, data));
        }
        return original.call(state, level, pos, type, data);
    }

    @WrapOperation(method = {"tickNonPassenger", "tickPassenger"}, require = 0, at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;tick()V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;rideTick()V")
    })
    private void player_to_player$entitySource(Entity entity, Operation<Void> original) {
        var level = (ServerLevel) (Object) this;
        if (entity instanceof Player || !MachineAccess.observing(level)) {
            original.call(entity);
            return;
        }
        // 原版生物寻路、觅巢会直接检查远处方块实体，不能把栖息地当成机器网络。
        // 原版其余实体只计直接访问，模组注册的移动设备还可用非加载查询找到异组端点。
        ResourceLocation type = EntityType.getKey(entity.getType());
        boolean modded = type != null && !"minecraft".equals(type.getNamespace());
        if (!modded && entity instanceof Mob) {
            original.call(entity);
            return;
        }
        MachineAccess.during(level, entity.blockPosition(), modded, () -> original.call(entity));
    }
}
