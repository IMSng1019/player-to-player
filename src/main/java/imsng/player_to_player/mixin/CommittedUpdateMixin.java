package imsng.player_to_player.mixin;

import imsng.player_to_player.group.DurableTicks;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 强同步模式的发布屏障。仅延后已登录连接中由世界线程发出的方块、背包和装备变更。
 * 普通会话、配置握手、保活、断开、附有专门发送回调的包和第三方自定义载荷保持原有时序。
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class CommittedUpdateMixin {
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
            at = @At("HEAD"), cancellable = true)
    private void player_to_player$commitFirst(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        if (!DurableTicks.enabled() || listener != null
                || !((Object) this instanceof ServerGamePacketListenerImpl game)) return;
        if (!(packet instanceof ClientboundBlockUpdatePacket || packet instanceof ClientboundSectionBlocksUpdatePacket
                || packet instanceof ClientboundBlockEntityDataPacket || packet instanceof ClientboundBlockChangedAckPacket
                || packet instanceof ClientboundContainerSetContentPacket || packet instanceof ClientboundContainerSetSlotPacket
                || packet instanceof ClientboundSetEquipmentPacket || packet instanceof ClientboundTakeItemEntityPacket))
            return;
        if (DurableTicks.defer(game.player.server, () -> {
            if (game.player.connection == game && game.isAcceptingMessages()) game.send(packet);
        })) ci.cancel();
    }
}
