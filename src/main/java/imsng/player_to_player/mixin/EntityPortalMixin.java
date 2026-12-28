package imsng.player_to_player.mixin;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.EndPortalTransit;
import imsng.player_to_player.group.NetherPortalGate;
import imsng.player_to_player.group.PortalPreloader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.PortalInfo;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 站入下界门时只读探测预计落点。原版即将换维时，由 {@link NetherPortalGate} 等待实际搜索区。
 * 物品、矿车在实体刻入口暂停，玩家和其他实体仍可自行离开。末地门的短暂物料接触由
 * {@link EndPortalTransit} 保存，实体本身是唯一持有者，移除后不会留下可再次消费的全局记录。
 * 成功换维后再登记两端的分离依赖，预测本身不能转移写权。
 */
@Mixin(Entity.class)
public abstract class EntityPortalMixin implements EndPortalTransit.Pending {
    @Unique private EndPortalTransit.Contact player_to_player$contact;

    @Override public EndPortalTransit.Contact player_to_player$contact() {
        return player_to_player$contact;
    }

    @Override public void player_to_player$contact(EndPortalTransit.Contact contact) {
        player_to_player$contact = contact;
    }

    /** 玩家仍可自行离开传送门。只有下一次真实碰撞才能继续等待，提前返回不消耗冷却。 */
    @Inject(method = "handleNetherPortal", at = @At("HEAD"), cancellable = true)
    private void player_to_player$awaitNetherExit(CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (!NetherPortalGate.material(self) && self.level() instanceof ServerLevel from
                && NetherPortalGate.waiting(self, from)) {
            ((EntityPortalAccess) self).player_to_player$insidePortal(false);
            ci.cancel();
        }
    }

    /** 实体站进下界传送门：目的维度落点提前探测（每 tick 触发，下游限速）。 */
    @Inject(method = "handleInsidePortal(Lnet/minecraft/core/BlockPos;)V", at = @At("HEAD"))
    private void p2p$portalPreload(BlockPos portalPos, CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (self.level() instanceof ServerLevel from && GroupRuntime.isManagedLevel(from)
                && !self.isOnPortalCooldown() && self.canChangeDimensions()) {
            PortalPreloader.onEntityInPortal(self, from);
        }
    }

    /**
     * 末地门直接走 changeDimension，完全不调用 handleInsidePortal。取原版已算出的
     * PortalInfo，不自己查高度图或搜索出口。下界门搜索到的出口也可能偏离预估位置。
     * 玩家从末地返回时若走通关画面，原版没有调用这里，不能擅自预设其重生位置。
     */
    @Inject(method = "findDimensionEntryPoint(Lnet/minecraft/server/level/ServerLevel;)Lnet/minecraft/world/level/portal/PortalInfo;",
            at = @At("RETURN"))
    private void p2p$resolvedPortal(ServerLevel target, CallbackInfoReturnable<PortalInfo> cir) {
        PortalInfo exit = cir.getReturnValue();
        if (exit != null && GroupRuntime.isManagedLevel(target)) {
            PortalPreloader.onResolvedExit(target, exit.pos);
        }
    }

    /** 物品、矿车等使用 Entity 的换维实现，玩家重写了该方法，在 ServerPlayerMixin 单独检查。 */
    @Inject(method = "changeDimension(Lnet/minecraft/server/level/ServerLevel;)Lnet/minecraft/world/entity/Entity;",
            at = @At("HEAD"), cancellable = true)
    private void p2p$awaitPortal(ServerLevel target, CallbackInfoReturnable<Entity> cir) {
        if (!PortalPreloader.readyToChange((Entity) (Object) this, target)) cir.setReturnValue(null);
    }

    /** 原版非玩家跨维度会建立新实体。仅成功返回了新实体才建立两端的分离依赖。 */
    @Inject(method = "changeDimension(Lnet/minecraft/server/level/ServerLevel;)Lnet/minecraft/world/entity/Entity;",
            at = @At("RETURN"))
    private void p2p$machineTransfer(ServerLevel target, CallbackInfoReturnable<Entity> cir) {
        Entity source = (Entity) (Object) this;
        Entity moved = cir.getReturnValue();
        if (moved != null && moved.level() == target && !(source instanceof ServerPlayer)
                && source.level() instanceof ServerLevel from && from != target
                && GroupRuntime.isManagedLevel(from) && GroupRuntime.isManagedLevel(target)) {
            PortalPreloader.onMachineTransfer(source, moved);
        }
    }
}
