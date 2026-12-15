package imsng.player_to_player.mixin;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.PortalPreloader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.portal.PortalInfo;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 传送门预检的注入点（Phase 4，规范"玩家进入传送门……提前加载另外一个维度的
 * 未知区块检查是否被其他组加载"；判定与协议逻辑全部在 {@link PortalPreloader}）。
 * <p>
 * 注入 {@code Entity.handleInsidePortal(BlockPos)}（签名已 javap 核实）——
 * 玩家<b>站进下界传送门</b>的第一时间（原版从此处开始 4 秒传送等待计时）即触发
 * 目的维度落点的只读探测：被其他组占用 → 提前打合并触发信号，让预连接/预同步
 * 借等待窗口先跑起来。不取消原版逻辑（探测纯旁路）；跨维度加载的正确性
 * 本就由区块申请门控保证，此处只负责规范要求的"提前"。
 * <p>
 * 仅在受管服务端维度探测。物品和矿车也可能跨维度，按落点合并重复探测。
 */
@Mixin(Entity.class)
public abstract class EntityPortalMixin {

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
