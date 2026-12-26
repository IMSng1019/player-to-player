package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.RedstoneOrder;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import imsng.player_to_player.server.IdleSimulation;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 保护读成 FULL 存档、但原版还没执行 runPostLoad 的区块。 */
@Mixin(ChunkSerializer.class)
public abstract class ChunkSerializerMixin {
    /**
     * 1.20.4 读取 FULL 时只构造延迟回调。生成邻域可能始终停在结构起点，此时方块实体
     * 还没有放进 LevelChunk 的两个表。随原回调一起保留原有列表，不复制整个地形，
     * 也不按坐标建立缓存，避免卸载、同坐标重载或跨维度时接错一代的数据。
     */
    @WrapOperation(method = "read", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/storage/ChunkSerializer;postLoadChunk(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/level/chunk/LevelChunk$PostLoadProcessor;"))
    private static LevelChunk.PostLoadProcessor player_to_player$rememberDeferred(
            ServerLevel level, CompoundTag tag, Operation<LevelChunk.PostLoadProcessor> original) {
        var processor = original.call(level, tag);
        if (!GroupRuntime.isManagedLevel(level) && !IdleSimulation.owns(level)) {
            return processor;
        }
        return ChunkState.retainPostLoad(processor, tag);
    }

    /**
     * 同时覆盖最终写回、预同步、中心临时接管以及原版保存。只处理本区块实例仍持有的
     * 延迟数据。runPostLoad 之后必须尊重内存里的修改，包括箱子已被打掉的空列表。
     */
    @Inject(method = "write", at = @At("RETURN"))
    private static void player_to_player$saveDeferred(ServerLevel level, ChunkAccess chunk,
                                                     CallbackInfoReturnable<CompoundTag> result) {
        if (chunk instanceof LevelChunk full && full.getLevel() == level) {
            var processor = ((LevelChunkAccess) full).player_to_player$postLoad();
            if (processor != null) ChunkState.restorePostLoad(processor, result.getReturnValue());
            if (GroupRuntime.isManagedLevel(level) || IdleSimulation.owns(level))
                RedstoneOrder.serialize(full, result.getReturnValue());
        }
    }

    /** 原版 read 对已有 FULL 区块返回包装器，计划刻必须跟随其中真实的 LevelChunk。 */
    @Inject(method = "read", at = @At("RETURN"))
    private static void player_to_player$loadOrder(ServerLevel level, PoiManager poi, ChunkPos pos,
                                                  CompoundTag tag, CallbackInfoReturnable<ProtoChunk> result) {
        if ((GroupRuntime.isManagedLevel(level) || IdleSimulation.owns(level))
                && result.getReturnValue() instanceof ImposterProtoChunk wrapper)
            RedstoneOrder.decoded(wrapper.getWrapped(), tag);
    }
}
