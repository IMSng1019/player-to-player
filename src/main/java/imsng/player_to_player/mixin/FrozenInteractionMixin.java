package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import imsng.player_to_player.group.GroupRuntime;
import net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 暂停 ServerLevel.tick 并不会暂停原版登录后的网络监听器。后者仍执行玩家 doTick、
 * 背包操作和方块交互，可能在两批最终快照之间把同一物品从箱子移到玩家身上。
 * 只屏蔽受管世界冻结期间的写操作，保活、聊天、断开、区块收包确认等继续由原版处理。
 */
@Mixin(value = ServerGamePacketListenerImpl.class, priority = 1100)
public abstract class FrozenInteractionMixin {
    @Shadow public ServerPlayer player;
    @Unique private volatile boolean player_to_player$needsInventorySync;
    @Unique private volatile boolean player_to_player$closeAfterThaw;

    @Unique
    private boolean player_to_player$frozen() {
        // HEAD 也可能从网络线程进入。这里只读服务器身份和 volatile 冻结标记，
        // 所有菜单读取、写回都留给下方监听器的主线程 tick。
        return GroupRuntime.isTickFrozen() && GroupRuntime.isManagedServer(player.server);
    }

    @WrapWithCondition(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;doTick()V"))
    private boolean player_to_player$allowPlayerTick(ServerPlayer current) {
        return !player_to_player$frozen();
    }

    @Inject(method = {
            "handleContainerClick", "handleContainerButtonClick", "handleContainerSlotStateChanged",
            "handleSetCreativeModeSlot", "handlePlaceRecipe", "handleSetCarriedItem", "handlePickItem",
            "handleRenameItem", "handleSelectTrade", "handleSetBeaconPacket", "handleEditBook",
            "handlePlayerAction", "handleUseItem", "handleUseItemOn", "handleInteract",
            "handlePlayerCommand", "handleClientCommand", "handlePlayerAbilities", "handleSignUpdate",
            // 文本过滤会异步返回，入口在冻结前执行过，回调仍可能在两批快照之间落地。
            "updateBookContents", "signBook", "updateSignText",
            "handleSetCommandBlock", "handleSetCommandMinecart", "handleSetStructureBlock",
            "handleSetJigsawBlock", "handleJigsawGenerate", "handleChangeDifficulty", "handleLockDifficulty"
    }, at = @At("HEAD"), cancellable = true)
    private void player_to_player$blockInventoryWrite(CallbackInfo ci) {
        if (player_to_player$frozen()) {
            player_to_player$needsInventorySync = true;
            ci.cancel();
        }
    }

    @Inject(method = {"handleMovePlayer", "handleMoveVehicle", "handlePlayerInput",
            "handlePaddleBoat", "handleTeleportToEntityPacket"}, at = @At("HEAD"), cancellable = true)
    private void player_to_player$blockMovement(CallbackInfo ci) {
        if (player_to_player$frozen()) ci.cancel();
    }

    @Inject(method = "handleContainerClose", at = @At("HEAD"), cancellable = true)
    private void player_to_player$deferClose(CallbackInfo ci) {
        if (player_to_player$frozen()) {
            player_to_player$closeAfterThaw = true;
            player_to_player$needsInventorySync = true;
            ci.cancel();
        }
    }

    // 让原版先处理聊天签名，再在本地执行及跨组指令路由之前拦截，避免中断签名链。
    @Inject(method = "performChatCommand", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/commands/Commands;performCommand(Lcom/mojang/brigadier/ParseResults;Ljava/lang/String;)V"),
            cancellable = true)
    private void player_to_player$blockCommand(CallbackInfo ci) {
        if (player_to_player$frozen()) ci.cancel();
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void player_to_player$repairPredictionAfterAbort(CallbackInfo ci) {
        if (!player_to_player$needsInventorySync || player_to_player$frozen()) return;
        player_to_player$needsInventorySync = false;
        // 提交后旧服保持冻结直至退休。只有恢复演算时才用服务器真实内容纠正客户端预测，
        // 不重放点击和丢弃，避免将失效槽号套在下一次打开的菜单上。
        if (player_to_player$closeAfterThaw) {
            player_to_player$closeAfterThaw = false;
            player.closeContainer();
        }
        player.containerMenu.sendAllDataToRemote();
        player.connection.send(new ClientboundSetCarriedItemPacket(player.getInventory().selected));
    }
}
