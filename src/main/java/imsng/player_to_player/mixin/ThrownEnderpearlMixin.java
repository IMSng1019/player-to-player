package imsng.player_to_player.mixin;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.PearlHandoff;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.projectile.ThrownEnderpearl;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 仅在受管服务端接管跨组的珍珠。其余世界与逻辑客户端完全保留原版路径。 */
@Mixin(ThrownEnderpearl.class)
public abstract class ThrownEnderpearlMixin {

    /** 交接双方等待同一事务裁决时都停飞。 */
    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void p2p$pause(CallbackInfo ci) {
        ThrownEnderpearl self = (ThrownEnderpearl) (Object) this;
        if (self.level() instanceof ServerLevel level && GroupRuntime.isManagedLevel(level)
                && PearlHandoff.paused(self, level)) {
            ci.cancel();
        }
    }

    /** 原版已经计算位置、重力、碰撞。仅将仍存活的实体从本 tick 的终点交给下一组。 */
    @Inject(method = "tick()V", at = @At("RETURN"))
    private void p2p$outboundCheck(CallbackInfo ci) {
        ThrownEnderpearl self = (ThrownEnderpearl) (Object) this;
        if (self.level() instanceof ServerLevel level && GroupRuntime.isManagedLevel(level)) {
            PearlHandoff.afterTick(self, level);
        }
    }

    /** 保留真实目标上的弹射物事件和碰撞效果，只把后续玩家处理交给抛出者所在组。 */
    @Inject(method = "onHit(Lnet/minecraft/world/phys/HitResult;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/projectile/ThrowableItemProjectile;onHit(Lnet/minecraft/world/phys/HitResult;)V",
                    shift = At.Shift.AFTER), cancellable = true)
    private void p2p$remoteHit(HitResult result, CallbackInfo ci) {
        ThrownEnderpearl self = (ThrownEnderpearl) (Object) this;
        if (self.level() instanceof ServerLevel level && GroupRuntime.isManagedLevel(level)
                && PearlHandoff.onRemoteHit(self, level)) {
            ci.cancel();
        }
    }
}
