package imsng.player_to_player.mixin;

import imsng.player_to_player.group.PortalPreloader;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 方块漏斗和漏斗矿车最终都从这里尝试收取掉落物。只跳过原版已经尝试换维、
 * 正等目标列授权的物品。保留漏斗自己的优先级、冷却及扫描其余物品的原版逻辑。
 */
@Mixin(HopperBlockEntity.class)
public abstract class PortalHopperMixin {
    @Inject(method = "addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/entity/item/ItemEntity;)Z",
            at = @At("HEAD"), cancellable = true)
    private static void player_to_player$skipDepartingItem(Container hopper, ItemEntity item,
                                                         CallbackInfoReturnable<Boolean> cir) {
        if (PortalPreloader.inTransit(item)) cir.setReturnValue(false);
    }
}
