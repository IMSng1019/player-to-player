package imsng.player_to_player.netproto;

import net.fabricmc.fabric.api.networking.v1.FabricPacket;
import net.fabricmc.fabric.api.networking.v1.PacketType;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

import java.util.UUID;

/** 只经原版物理服登录通道提交的一次性配对值，绝不转给组服或中转节点。 */
public record MonitorLoginPacket(UUID nonce) implements FabricPacket {
    public static final PacketType<MonitorLoginPacket> TYPE = PacketType.create(
            new ResourceLocation("player_to_player", "monitor_login"), buf -> new MonitorLoginPacket(buf.readUUID()));

    @Override public void write(FriendlyByteBuf buf) { buf.writeUUID(nonce); }
    @Override public PacketType<?> getType() { return TYPE; }
    @Override public String toString() { return "MonitorLoginPacket"; }
}
