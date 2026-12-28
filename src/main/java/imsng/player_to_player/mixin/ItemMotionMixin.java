package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import imsng.player_to_player.group.EndPortalTransit;
import imsng.player_to_player.group.NetherPortalGate;
import imsng.player_to_player.group.PortalPreloader;
import imsng.player_to_player.group.RedstoneEntities;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 原版静止在地面上的物品按 (tickCount + getId()) % 4 轮流检查是否需要移动。
 * 换 JVM 后 getId 由新世界分配，只在这一个算式上补差，不影响网络、碰撞或实体索引。
 * 普通掉落物和真实卸载后重新创建的对象偏移为零，不把运行信息写进通用实体存档。
 */
@Mixin(ItemEntity.class)
public abstract class ItemMotionMixin implements RedstoneEntities.ItemPhase, NetherPortalGate.WaitingItem {
    @Unique private int player_to_player$motionOffset;
    @Unique private boolean player_to_player$waiting;

    @Override public boolean player_to_player$waitingForExit() {
        return player_to_player$waiting;
    }

    @Override public void player_to_player$waitingForExit(boolean waiting) {
        player_to_player$waiting = waiting;
    }

    /** 末地门在 move 内决定传送。等待期间不能先走完源世界剩下的年龄、速度和合堆步骤。 */
    @Inject(method = "tick", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/world/entity/item/ItemEntity;move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"),
            cancellable = true)
    private void player_to_player$holdAtDoor(CallbackInfo ci) {
        if (EndPortalTransit.stopAfterContact((ItemEntity) (Object) this)) ci.cancel();
    }

    /** 正在等目标列的物品也不能被旁边仍正常运动的另一叠物品合并。 */
    @Inject(method = "isMergable", at = @At("HEAD"), cancellable = true)
    private void player_to_player$holdStack(CallbackInfoReturnable<Boolean> cir) {
        if (PortalPreloader.inTransit((ItemEntity) (Object) this)) cir.setReturnValue(false);
    }

    @Inject(method = "playerTouch", at = @At("HEAD"), cancellable = true)
    private void player_to_player$holdPickup(CallbackInfo ci) {
        if (PortalPreloader.inTransit((ItemEntity) (Object) this)) ci.cancel();
    }

    @Override public int player_to_player$groundPhase() {
        return (((ItemEntity) (Object) this).getId() + player_to_player$motionOffset) & 3;
    }

    @Override public void player_to_player$groundPhase(int phase) {
        player_to_player$motionOffset = (phase - ((ItemEntity) (Object) this).getId()) & 3;
    }

    @ModifyExpressionValue(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/item/ItemEntity;getId()I"), require = 1, allow = 1)
    private int player_to_player$continueGroundPhase(int original) {
        return original + player_to_player$motionOffset;
    }
}
