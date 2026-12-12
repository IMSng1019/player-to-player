package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.MovementBoundary;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 普通矿车与运输矿车由服务端自主运动，不一定有玩家移动包。仅拦截它自身的轨道和脱轨位移。 */
@Mixin(AbstractMinecart.class)
public abstract class MinecartMovementMixin {
    @Shadow protected abstract double getMaxSpeed();

    /** 三种车共用原版轨道位移逻辑。容器车的库存阻力和漏斗吸取仍由原版独立处理。 */
    @Unique
    private static boolean player_to_player$guarded(AbstractMinecart cart) {
        var type = cart.getType();
        return type == EntityType.MINECART || type == EntityType.CHEST_MINECART || type == EntityType.HOPPER_MINECART;
    }

    @Inject(method = "moveAlongTrack", at = @At("HEAD"))
    private void player_to_player$rememberRailSpeed(CallbackInfo ci, @Share("railSpeed") LocalRef<Vec3> speed) {
        AbstractMinecart cart = (AbstractMinecart) (Object) this;
        if (player_to_player$guarded(cart) && cart.level() instanceof ServerLevel level
                && GroupRuntime.isManagedLevel(level)) {
            speed.set(cart.getDeltaMovement());
        }
    }

    @WrapOperation(method = "moveAlongTrack", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/world/entity/vehicle/AbstractMinecart;setPos(DDD)V"))
    private void player_to_player$checkRailStep(AbstractMinecart cart, double x, double y, double z,
            Operation<Void> original, @Share("railSpeed") LocalRef<Vec3> speed, @Cancellable CallbackInfo ci) {
        Vec3 incoming = speed.get();
        if (incoming != null && cart.level() instanceof ServerLevel level
                && !MovementBoundary.allowsRail(level, cart, x, z, getMaxSpeed())) {
            // 只暂停这一次轨道位移。等待时不能反复叠加坡度、刹车或自然减速。
            // 原版轨道会清除重力产生的竖直速度，保留水平动量供区块就绪后重试。
            cart.setDeltaMovement(incoming.x, 0, incoming.z);
            ci.cancel();
            return;
        }
        original.call(cart, x, y, z);
    }

    @ModifyArg(method = "comeOffTrack", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/vehicle/AbstractMinecart;move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V"),
            index = 1)
    private Vec3 player_to_player$checkOffTrackStep(Vec3 step) {
        AbstractMinecart cart = (AbstractMinecart) (Object) this;
        // 直接检查原版限速和地面阻力处理完的位移。保留竖直位移、碰撞和离轨后的自然减速。
        if (player_to_player$guarded(cart) && cart.level() instanceof ServerLevel level
                && !MovementBoundary.allows(level, cart, cart.getX() + step.x, cart.getZ() + step.z)) {
            return new Vec3(0, step.y, 0);
        }
        return step;
    }
}
