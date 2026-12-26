package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.DurableTicks;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 在原版已经切到游戏主线程之后排队。保留 PacketUtils 创建的原始任务和连接检查，
 * 不在网络线程读取世界，不延后握手、保活和可能依赖自定义缓冲区生命周期的模组载荷。
 */
@Mixin(PacketUtils.class)
public abstract class DurableInputMixin {
    @WrapOperation(method = "ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/util/thread/BlockableEventLoop;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/thread/BlockableEventLoop;executeIfPossible(Ljava/lang/Runnable;)V"))
    private static void player_to_player$input(BlockableEventLoop<?> loop, Runnable task, Operation<Void> original,
            Packet<?> packet, PacketListener listener, BlockableEventLoop<?> target) {
        if (DurableTicks.enabled() && listener instanceof ServerGamePacketListenerImpl game
                && !(packet instanceof ServerboundCustomPayloadPacket || packet instanceof ServerboundKeepAlivePacket
                || packet instanceof ServerboundPongPacket)) {
            original.call(loop, (Runnable) () -> DurableTicks.input(game.player.server, task));
        } else original.call(loop, task);
    }
}
