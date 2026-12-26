package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.MovementBoundary;
import imsng.player_to_player.group.RespawnGate;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 暂停 ServerLevel.tick 并不会暂停原版登录后的网络监听器。后者仍执行玩家 doTick、
 * 背包操作和方块交互，可能在两批最终快照之间把同一物品从箱子移到玩家身上。
 * 屏蔽受管世界冻结期间的写操作，平时也需阻止移动包把玩家带入尚未就绪的区块。
 * 保活、聊天、断开、区块收包确认等继续由原版处理。
 */
@Mixin(value = ServerGamePacketListenerImpl.class, priority = 1100)
public abstract class FrozenInteractionMixin {
    @Shadow public ServerPlayer player;
    @Shadow private static double clampHorizontal(double value) { throw new AssertionError(); }
    @Unique private volatile boolean player_to_player$needsInventorySync;
    @Unique private volatile boolean player_to_player$closeAfterThaw;
    @Unique private ServerPlayer player_to_player$respawnAfterThaw;
    @Unique private long player_to_player$nextRespawnHint;

    @Unique
    private boolean player_to_player$frozen() {
        // 与 ServerLevelMixin 共用演算条件。中心失联后元数据失效，但合并的显式冻结标志
        // 可能仍为 false。此时玩家 tick 和交互也必须暂停，不能继续触发碰撞、传送和写入。
        return GroupRuntime.isManagedServer(player.server)
                && (GroupRuntime.isExitDraining() || (player.server.isSameThread()
                        ? !GroupRuntime.canSimulate() : !GroupRuntime.acceptsInput()));
    }

    @WrapWithCondition(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;doTick()V"))
    private boolean player_to_player$allowPlayerTick(ServerPlayer current) {
        var request = (RespawnGate.Request) current;
        return !player_to_player$frozen() && !request.player_to_player$waitingForRespawn()
                && !request.player_to_player$detachedLogin();
    }

    /** 原版已在 resetLastActionTime 前切到服务端主线程。等待时保留死者实例和原维度。 */
    @Inject(method = "handleClientCommand", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;resetLastActionTime()V"), cancellable = true)
    private void player_to_player$awaitRespawn(ServerboundClientCommandPacket packet, CallbackInfo ci) {
        if (player_to_player$frozen()) {
            // 快照冻结期间不改玩家 NBT。若本组解冻，重放同一玩家已点击的请求；
            // 连接被替换时随旧监听器丢弃，不会在另一个玩家实体上误执行。
            if (packet.getAction() == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN
                    && (player.wonGame || player.getHealth() <= 0)) {
                player_to_player$respawnAfterThaw = player;
            }
            ci.cancel();
            return;
        }
        if (packet.getAction() != ServerboundClientCommandPacket.Action.PERFORM_RESPAWN
                || (!player.wonGame && player.getHealth() > 0) || !GroupRuntime.isManagedServer(player.server)) return;
        // 通关画面可停留数分钟，进入前取得的短票可能已经过期。实际重生时重新核验。
        boolean waiting = !RespawnGate.ready(player);
        ((RespawnGate.Request) player).player_to_player$setWaitingForRespawn(waiting);
        if (waiting) ci.cancel();
    }

    /** 不阻塞服务端 tick。仍走原版命令处理器，以保留极限模式、模组重生回调等语义。 */
    @Inject(method = "tick", at = @At("HEAD"))
    private void player_to_player$resumeRespawn(CallbackInfo ci) {
        if (player_to_player$respawnAfterThaw != null && !player_to_player$frozen()) {
            boolean samePlayer = player_to_player$respawnAfterThaw == player;
            player_to_player$respawnAfterThaw = null;
            if (samePlayer) {
                player.connection.handleClientCommand(new ServerboundClientCommandPacket(
                        ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
                return;
            }
        }
        RespawnGate.Request request = (RespawnGate.Request) player;
        if (!request.player_to_player$waitingForRespawn()) return;
        if ((!player.wonGame && player.getHealth() > 0) || !GroupRuntime.isManagedServer(player.server)) {
            request.player_to_player$setWaitingForRespawn(false);
        } else if (!player_to_player$frozen() && player.server.getTickCount() % 4 == 0 && RespawnGate.ready(player)) {
            player.connection.handleClientCommand(new ServerboundClientCommandPacket(
                    ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
        } else if (net.minecraft.Util.getMillis() >= player_to_player$nextRespawnHint) {
            player_to_player$nextRespawnHint = net.minecraft.Util.getMillis() + 2500;
            player.sendSystemMessage(net.minecraft.network.chat.Component.literal(player_to_player$frozen()
                    ? "重生请求已保留，正在等待组世界恢复" : "正在准备重生区块，就绪后将自动重生"), true);
        }
    }

    @Inject(method = {
            "handleContainerClick", "handleContainerButtonClick", "handleContainerSlotStateChanged",
            "handleSetCreativeModeSlot", "handlePlaceRecipe", "handleSetCarriedItem", "handlePickItem",
            "handleRenameItem", "handleSelectTrade", "handleSetBeaconPacket", "handleEditBook",
            "handlePlayerAction", "handleUseItem", "handleUseItemOn", "handleInteract",
            "handlePlayerCommand", "handlePlayerAbilities", "handleSignUpdate",
            // 文本过滤会异步返回，入口在冻结前执行过，回调仍可能在两批快照之间落地。
            "updateBookContents", "signBook", "updateSignText",
            "handleSetCommandBlock", "handleSetCommandMinecart", "handleSetStructureBlock",
            "handleSetJigsawBlock", "handleJigsawGenerate", "handleChangeDifficulty", "handleLockDifficulty"
    }, at = @At("HEAD"), cancellable = true)
    private void player_to_player$blockInventoryWrite(CallbackInfo ci) {
        if (player_to_player$frozen() || ((RespawnGate.Request) player).player_to_player$detachedLogin()) {
            player_to_player$needsInventorySync = true;
            ci.cancel();
        }
    }

    @Inject(method = {"handleMovePlayer", "handleMoveVehicle", "handlePlayerInput",
            "handlePaddleBoat", "handleTeleportToEntityPacket"}, at = @At("HEAD"), cancellable = true)
    private void player_to_player$blockMovement(CallbackInfo ci) {
        if (player_to_player$frozen() || ((RespawnGate.Request) player).player_to_player$detachedLogin()) ci.cancel();
    }

    /**
     * 到这里已由原版切回主线程，完成非法坐标、等待传送确认、乘客、睡眠和速度校验，
     * 但尚未起跳或移动。拒绝时使用原版的位置确认流程，防止客户端继续从预测位置发包。
     * 不拦截 setPos 或 teleportTo，登录、跨维度、指令传送仍由原版创建和调度票据。
     */
    @Inject(method = "handleMovePlayer", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/server/level/ServerPlayer;getBoundingBox()Lnet/minecraft/world/phys/AABB;"),
            cancellable = true)
    private void player_to_player$checkPlayerPath(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        if (!packet.hasPosition() || !GroupRuntime.isManagedServer(player.server)) return;
        if (MovementBoundary.allows(player.serverLevel(), player,
                clampHorizontal(packet.getX(player.getX())), clampHorizontal(packet.getZ(player.getZ())))) return;
        player.connection.teleport(player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot());
        ci.cancel();
    }

    /** 此时原版已验证驾驶者和上次记录的根载具。按原版载具回退包纠正预测，不拆散乘客。 */
    @Inject(method = "handleMoveVehicle", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/world/entity/Entity;getBoundingBox()Lnet/minecraft/world/phys/AABB;"),
            cancellable = true)
    private void player_to_player$checkVehiclePath(ServerboundMoveVehiclePacket packet, CallbackInfo ci) {
        if (!GroupRuntime.isManagedServer(player.server)) return;
        Entity vehicle = player.getRootVehicle();
        if (MovementBoundary.allows(player.serverLevel(), vehicle,
                clampHorizontal(packet.getX()), clampHorizontal(packet.getZ()))) return;
        player.connection.send(new ClientboundMoveVehiclePacket(vehicle));
        ci.cancel();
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
