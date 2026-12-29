package imsng.player_to_player.group;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PlayerStateNbtTest {

    @Test
    void malformedOnlineCooldownsAreRejectedBeforeProfilePublication() throws Exception {
        var player = validPlayer(0.5, 64.0, -0.5);
        var state = new CompoundTag();
        state.putUUID("session", java.util.UUID.randomUUID());
        state.putInt("version", 1);
        var items = new CompoundTag();
        state.put("items", items);
        player.put("player_to_player:cooldowns", state);
        for (int[] invalid : new int[][]{{100}, {100, -1}, {100, 0}, {100, 101}, {0, 1}}) {
            items.putIntArray("minecraft:shield", invalid);
            assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
        }
        items.putIntArray("minecraft:shield", new int[]{100, 52});
        assertEquals(player, PlayerStateNbt.decodeValidated(gzip(player)));
        items.putIntArray("not valid", new int[]{20, 2});
        assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
    }

    @Test
    void loginProtectionHasAnOptionalBoundedIntegerAndDoesNotNeedAnItem() throws Exception {
        var player = validPlayer(0.5, 64.0, -0.5);
        var timers = new CompoundTag();
        timers.putUUID("session", java.util.UUID.randomUUID());
        timers.putInt("version", 1);
        timers.put("items", new CompoundTag());
        player.put(PlayerCooldowns.KEY, timers);
        // 只有物品表的旧记录可以继续读取，零刻是已经过期的合法状态，不能与缺项混淆。
        assertEquals(player, PlayerStateNbt.decodeValidated(gzip(player)));
        for (int value : new int[]{0, 1, 59, 60}) {
            timers.putInt("spawnProtection", value);
            assertEquals(player, PlayerStateNbt.decodeValidated(gzip(player)));
        }
        for (int value : new int[]{-1, 61, Integer.MAX_VALUE}) {
            timers.putInt("spawnProtection", value);
            assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
        }
        timers.putLong("spawnProtection", 20L);
        assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
    }

    @Test
    void decodesValidPhysicalServerPlayerState() throws Exception {
        CompoundTag decoded = PlayerStateNbt.decodeValidated(
                gzip(validPlayer(-92.0, 119.0, 8.0)));

        assertEquals("minecraft:overworld", decoded.getString("Dimension"));
        assertEquals(-92.0, decoded.getList("Pos", 6).getDouble(0), 0.0);
    }

    @Test
    void rejectsEmptyPayload() {
        assertThrows(IOException.class,
                () -> PlayerStateNbt.decodeValidated(new byte[0]));
    }

    @Test
    void rejectsMissingDimension() throws Exception {
        CompoundTag tag = validPlayer(1.0, 64.0, 1.0);
        tag.remove("Dimension");

        assertThrows(IOException.class,
                () -> PlayerStateNbt.decodeValidated(gzip(tag)));
    }

    @Test
    void rejectsNonStringDimension() throws Exception {
        CompoundTag tag = validPlayer(1.0, 64.0, 1.0);
        tag.putInt("Dimension", 0);

        assertThrows(IOException.class,
                () -> PlayerStateNbt.decodeValidated(gzip(tag)));
    }

    @Test
    void rejectsShortPositionList() throws Exception {
        CompoundTag tag = validPlayer(1.0, 64.0, 1.0);
        ListTag pos = new ListTag();
        pos.add(DoubleTag.valueOf(1.0));
        pos.add(DoubleTag.valueOf(64.0));
        tag.put("Pos", pos);

        assertThrows(IOException.class,
                () -> PlayerStateNbt.decodeValidated(gzip(tag)));
    }

    @Test
    void rejectsNonFinitePosition() throws Exception {
        CompoundTag tag = validPlayer(Double.NaN, 64.0, 1.0);

        assertThrows(IOException.class,
                () -> PlayerStateNbt.decodeValidated(gzip(tag)));
    }

    @Test
    void pendingItemsNeedBoundedRealStackDataAndPreserveUnknownModNbt() throws Exception {
        var player = validPlayer(1, 64, -3);
        String key = "player_to_player:pending_items";
        player.putString(key, "not a list");
        assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
        var items = new ListTag();
        var stack = new CompoundTag();
        stack.putString("id", "test:preserved");
        var data = new CompoundTag();
        data.putLong("serial", 501);
        stack.put("tag", data);
        items.add(stack);
        player.put(key, items);
        assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
        stack.putByte("Count", (byte) 3);
        assertEquals(player, PlayerStateNbt.decodeValidated(gzip(player)));
        stack.putByte("Count", (byte) -1);
        assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
        stack.putByte("Count", (byte) 1);
        for (int i = 0; i < 256; ++i) items.add(stack.copy());
        assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(gzip(player)));
    }

    @Test
    void rejectsPayloadAboveDecompressedLimit() throws Exception {
        CompoundTag tag = validPlayer(1.0, 64.0, 1.0);
        tag.putByteArray("Padding",
                new byte[(int) PlayerStateNbt.MAX_PLAYER_NBT_BYTES + 1]);

        assertThrows(IOException.class,
                () -> PlayerStateNbt.decodeValidated(gzip(tag)));
    }

    private static CompoundTag validPlayer(double x, double y, double z) {
        CompoundTag tag = new CompoundTag();
        tag.putString("Dimension", "minecraft:overworld");
        ListTag pos = new ListTag();
        pos.add(DoubleTag.valueOf(x));
        pos.add(DoubleTag.valueOf(y));
        pos.add(DoubleTag.valueOf(z));
        tag.put("Pos", pos);
        return tag;
    }

    private static byte[] gzip(CompoundTag tag) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, out);
        return out.toByteArray();
    }
}
