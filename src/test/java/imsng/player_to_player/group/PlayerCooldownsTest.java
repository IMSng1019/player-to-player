package imsng.player_to_player.group;

import imsng.player_to_player.netproto.CooldownProgressPacket;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 验证旧客户端无会话、普通重登、新旧组不同游戏时钟和模组物品 ID 的线格式。 */
class PlayerCooldownsTest {
    private static final ResourceLocation ID = new ResourceLocation("machine_mod", "tools/laser");

    @Test void onlyTheSameControlLoginCanResumeTheRemainingTicks() {
        var login = UUID.randomUUID();
        var saved = new CompoundTag();
        saved.putUUID("session", login);
        saved.putInt("version", 1);
        var entries = new CompoundTag();
        entries.putIntArray(ID.toString(), new int[]{1800, 1745});
        saved.put("items", entries);
        assertEquals(List.of(new CooldownProgressPacket(ID, 1800, 1745)), PlayerCooldowns.forSession(saved, login));
        assertTrue(PlayerCooldowns.forSession(saved, UUID.randomUUID()).isEmpty());
        assertTrue(PlayerCooldowns.forSession(saved, null).isEmpty());
        assertTrue(PlayerCooldowns.forSession(new CompoundTag(), login).isEmpty());
    }

    @Test void cooldownProgressCodecIsExactAndRejectsImpossibleOrSurplusData() {
        var packet = new CooldownProgressPacket(ID, 300, 27);
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            packet.write(buffer);
            assertEquals(packet, CooldownProgressPacket.TYPE.read(buffer));
            assertEquals(0, buffer.readableBytes());
            packet.write(buffer);
            buffer.writeByte(1);
            // Fabric PacketType 会给解码异常补充频道名，原始校验错误保留在 cause 中。
            var invalid = assertThrows(RuntimeException.class, () -> CooldownProgressPacket.TYPE.read(buffer));
            assertInstanceOf(IllegalArgumentException.class, invalid.getCause());
        } finally {
            buffer.release();
        }
        assertThrows(IllegalArgumentException.class, () -> new CooldownProgressPacket(ID, 300, 301));
        assertThrows(IllegalArgumentException.class, () -> new CooldownProgressPacket(ID, 10, 0));
    }
}
