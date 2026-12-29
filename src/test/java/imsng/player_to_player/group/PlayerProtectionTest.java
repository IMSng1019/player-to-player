package imsng.player_to_player.group;

import imsng.player_to_player.netproto.TerrainReadyPacket;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerProtectionTest {
    @Test void earlyOrLateReadyDoesNotRefreshProtectionOrRemoveItDuringLoading() {
        var waiting = new PlayerProtection();
        waiting.inherit(24);
        assertEquals(52, waiting.apply(52), "尚在加载时沿用原版保护");
        assertEquals(16, waiting.forSave(52), "再次切换时不把新连接的临时保护传给下一台");
        waiting.arrived();
        assertEquals(12, waiting.apply(48));
        assertEquals(12, waiting.forSave(12));
        waiting.arrived();
        assertEquals(10, waiting.apply(10), "重复回执不得再次扣减");

        var early = new PlayerProtection();
        early.arrived();
        assertEquals(54, early.apply(54), "名单尚未到达");
        early.inherit(0);
        assertEquals(0, early.apply(48), "旧保护早已结束");
        assertEquals(0, early.forSave(-30), "原版计时器过期后会继续递减");
    }

    @Test void newLoginOldRecordsAndModdedDurationsKeepTheirOwnRules() {
        var saved = new CompoundTag();
        var session = UUID.randomUUID();
        saved.putUUID("session", session);
        assertFalse(PlayerProtection.resumes(saved, session));
        saved.putInt("spawnProtection", 0);
        assertTrue(PlayerProtection.resumes(saved, session));
        assertFalse(PlayerProtection.resumes(saved, UUID.randomUUID()));
        assertFalse(PlayerProtection.resumes(saved, null));
        var state = new PlayerProtection();
        state.arrived();
        assertEquals(58, state.apply(58));
        state.inherit(12);
        assertEquals(100, state.apply(100));
        assertEquals(58, state.apply(58), "不能在模组计时进入原版区间后再次尝试");
        var expired = new PlayerProtection();
        expired.inherit(5);
        expired.arrived();
        assertEquals(0, expired.apply(41));
    }

    @Test void onlyACompleteValidHurtWindowCanTravel() {
        var data = new CompoundTag();
        data.putInt("spawnProtection", 0);
        data.putInt("hurtImmunity", 19);
        assertThrows(IllegalArgumentException.class, () -> PlayerProtection.validate(data));
        for (float value : new float[]{-1, Float.POSITIVE_INFINITY, Float.NaN}) {
            data.putFloat("lastHurt", value);
            assertThrows(IllegalArgumentException.class, () -> PlayerProtection.validate(data));
        }
        data.putFloat("lastHurt", 6.5F);
        assertDoesNotThrow(() -> PlayerProtection.validate(data));
        for (int value : new int[]{0, -1, 21}) {
            data.putInt("hurtImmunity", value);
            assertThrows(IllegalArgumentException.class, () -> PlayerProtection.validate(data));
        }
        data.remove("hurtImmunity");
        assertThrows(IllegalArgumentException.class, () -> PlayerProtection.validate(data));
    }

    @Test void landingNoticeCannotCarryPlayerIdOrDuration() {
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            TerrainReadyPacket.INSTANCE.write(buffer);
            assertFalse(buffer.isReadable());
            assertSame(TerrainReadyPacket.INSTANCE, TerrainReadyPacket.TYPE.read(buffer));
            buffer.writeInt(123);
            assertThrows(RuntimeException.class, () -> TerrainReadyPacket.TYPE.read(buffer));
        } finally {
            buffer.release();
        }
    }
}
