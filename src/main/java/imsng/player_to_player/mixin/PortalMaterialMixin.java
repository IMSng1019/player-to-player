package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.EndPortalTransit;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 落沙在 move 内已经碰到末地门时，源端可能还要执行同一刻的着地分支。
 * 区块授权不能跨线程保留 Java 调用栈。只在重新确认真实门面后，借原版 tick 的 move
 * 调用点回到该分支，恢复碰撞后的时间和速度，跳过已经执行过的物理位移。
 */
@Mixin(FallingBlockEntity.class)
public abstract class PortalMaterialMixin implements EndPortalTransit.Landing {
    /** 一次同步续接的局部回调，不经过网络，不保留到下一轮原版演算。 */
    @Unique private Runnable player_to_player$landing;

    @Override public void player_to_player$finishLanding(Runnable cross) {
        var falling = (FallingBlockEntity) (Object) this;
        if (player_to_player$landing != null) throw new IllegalStateException("不能重入末地门着地结算");
        int time = falling.time;
        Vec3 velocity = falling.getDeltaMovement();
        player_to_player$landing = () -> {
            // 时间和重力在首次实际移动前已计入。恢复后，目标端和源端都只观察到一次。
            falling.time = time;
            falling.setDeltaMovement(velocity);
            cross.run();
        };
        try {
            falling.tick();
        } finally {
            player_to_player$landing = null;
        }
    }

    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/item/FallingBlockEntity;move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"))
    private void player_to_player$moveOrContinue(FallingBlockEntity actor, MoverType type, Vec3 velocity,
                                                Operation<Void> original) {
        if (player_to_player$landing == null) original.call(actor, type, velocity);
        else player_to_player$landing.run();
    }

    /** 原版在 move 后首先查询所在世界，随后判断落地或超时。尚未获准时两者都推迟。 */
    @Inject(method = "tick", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/world/entity/item/FallingBlockEntity;level()Lnet/minecraft/world/level/Level;"),
            cancellable = true)
    private void player_to_player$holdAtDoor(CallbackInfo ci) {
        if (EndPortalTransit.stopAfterContact((FallingBlockEntity) (Object) this)) ci.cancel();
    }
}
