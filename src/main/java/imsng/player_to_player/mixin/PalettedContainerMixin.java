package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.UniformSectionPacking;
import net.minecraft.core.IdMap;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** 只包装原版区段持久化编解码器调用 pack 的位置。找不到该位置时由原实现完成全部工作。 */
@Mixin(PalettedContainer.class)
public abstract class PalettedContainerMixin {
    // 1.20.4 的 codec 编码适配函数在当前映射下保留中间名称。不要覆盖整个 pack 方法，
    // 以便普通存档、第三方容器和多值区段继续使用原调用链。
    @WrapOperation(method = "method_38302", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/PalettedContainerRO;pack(Lnet/minecraft/core/IdMap;Lnet/minecraft/world/level/chunk/PalettedContainer$Strategy;)Lnet/minecraft/world/level/chunk/PalettedContainerRO$PackedData;"),
            require = 0)
    private static <T> PalettedContainerRO.PackedData<T> player_to_player$packUniform(
            PalettedContainerRO<T> section, IdMap<T> registry, PalettedContainer.Strategy strategy,
            Operation<PalettedContainerRO.PackedData<T>> original) {
        var packed = UniformSectionPacking.tryPack(section, strategy);
        return packed != null ? packed : original.call(section, registry, strategy);
    }
}
