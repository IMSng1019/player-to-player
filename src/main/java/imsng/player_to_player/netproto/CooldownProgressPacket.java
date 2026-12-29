package imsng.player_to_player.netproto;

import net.fabricmc.fabric.api.networking.v1.FabricPacket;
import net.fabricmc.fabric.api.networking.v1.PacketType;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

import java.util.Objects;

/**
 * 组服发给刚接入的本人。原版包已经设置剩余刻数，补充包只恢复物品冷却条的总长度。
 * 即使旧端忽略这个频道，实际可用时间也由原版包和服务端共同保证。
 */
public record CooldownProgressPacket(ResourceLocation item, int total, int remaining) implements FabricPacket {
    public static final ResourceLocation ID = new ResourceLocation("player_to_player", "cooldown_progress");
    public static final PacketType<CooldownProgressPacket> TYPE = PacketType.create(ID, CooldownProgressPacket::read);

    public CooldownProgressPacket {
        Objects.requireNonNull(item);
        if (item.toString().length() > 512 || item.getPath().isEmpty() || remaining <= 0 || total < remaining)
            throw new IllegalArgumentException("物品标识或冷却时长无效");
    }

    private static CooldownProgressPacket read(FriendlyByteBuf buf) {
        var packet = new CooldownProgressPacket(new ResourceLocation(buf.readUtf(512)), buf.readVarInt(), buf.readVarInt());
        if (buf.isReadable()) throw new IllegalArgumentException("冷却进度包存在多余内容");
        return packet;
    }

    @Override public void write(FriendlyByteBuf buf) {
        buf.writeUtf(item.toString(), 512);
        buf.writeVarInt(total);
        buf.writeVarInt(remaining);
    }

    @Override public PacketType<?> getType() { return TYPE; }
}
