package imsng.player_to_player.netproto;

import net.fabricmc.fabric.api.networking.v1.FabricPacket;
import net.fabricmc.fabric.api.networking.v1.PacketType;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;

/** 仅在组服游戏连接上报告本人的初始地形已到。无身份、时长或写权字段，不参与中心提交。 */
public enum TerrainReadyPacket implements FabricPacket {
    INSTANCE;

    public static final ResourceLocation ID = new ResourceLocation("player_to_player", "terrain_ready");
    public static final PacketType<TerrainReadyPacket> TYPE = PacketType.create(ID, buf -> {
        if (buf.isReadable()) throw new IllegalArgumentException("地形回执必须为空");
        return INSTANCE;
    });

    @Override public void write(FriendlyByteBuf buf) { }
    @Override public PacketType<?> getType() { return TYPE; }
}
