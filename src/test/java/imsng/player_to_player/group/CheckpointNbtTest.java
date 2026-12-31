package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class CheckpointNbtTest {
    private static final ChunkKey KEY = new ChunkKey("minecraft:overworld", -13, 21);

    /** 保留原来逐节点排序、再交给原版写入的实现作为独立字节基准。 */
    private static String referenceHash(CompoundTag tag) throws IOException {
        var base = CheckpointNbt.ordered(tag);
        base.remove("LastUpdate");
        base.remove("InhabitedTime");
        var bytes = new ByteArrayOutputStream();
        NbtIo.write(base, new DataOutputStream(bytes));
        return Sha256.hex(bytes.toByteArray());
    }

    private static CompoundTag sample(Random random) {
        var tag = new CompoundTag();
        tag.putInt("zPos", KEY.z());
        tag.putLong("LastUpdate", random.nextLong());
        tag.putLong("InhabitedTime", random.nextLong());
        tag.putInt("xPos", KEY.x());
        tag.putString("Status", "minecraft:full");
        var state = new CompoundTag();
        tag.put(ChunkState.KEY, state);
        var rows = new ListTag();
        state.put("内容", rows);
        state.put("", new ListTag());
        for (int i = 0, count = 1 + random.nextInt(25); i < count; i++) {
            var row = new CompoundTag();
            rows.add(row);
            // 散列冲突、空键、宽字符、负值、嵌套同名字段和不同长度的复合列表。
            row.putDouble("BB", random.nextDouble());
            row.putFloat("Aa", random.nextFloat());
            row.putShort("", (short) random.nextInt());
            row.putString("名称\0", "物品📦" + random.nextInt());
            row.putByte("开关", (byte) i);
            row.putLong("LastUpdate", random.nextLong());
            row.putLong("InhabitedTime", random.nextLong());
            var bytes = new byte[random.nextInt(120)];
            random.nextBytes(bytes);
            row.putByteArray("light", bytes);
            row.putLongArray("height", new long[]{Long.MIN_VALUE, random.nextLong()});
            row.putIntArray("indices", new int[]{i, Integer.MIN_VALUE, random.nextInt()});
            var inner = new ListTag();
            inner.add(IntTag.valueOf(random.nextInt()));
            var outer = new ListTag();
            outer.add(inner);
            outer.add(new ListTag());
            row.put("nested", outer);
        }
        return tag;
    }

    @Test void digestAndFullCompressedBytesMatchTheOriginalOrderedNbtWithoutChangingTheInput() throws Exception {
        var random = new Random(179);
        for (int i = 0; i < 64; i++) {
            var column = sample(random);
            var untouched = column.copy();
            var expected = new ByteArrayOutputStream();
            NbtIo.writeCompressed(CheckpointNbt.ordered(column), expected);
            assertEquals(referenceHash(column), CheckpointNbt.replicaBase(KEY, column));
            assertArrayEquals(expected.toByteArray(), CheckpointNbt.compress(column));
            assertEquals(untouched, column);
        }
    }

    @Test void presyncContentMatchesThePreviousEncoderForMixedAndMissingRootClocks() throws Exception {
        var random = new Random(84);
        for (int i = 0; i < 120; i++) {
            var tag = sample(random);
            if (i % 3 == 1) tag.remove("LastUpdate");
            if (i % 3 == 2) tag.putString("LastUpdate", "legacy");
            if (i % 4 == 1) tag.remove("InhabitedTime");
            if (i % 4 == 2) tag.putInt("InhabitedTime", 111);
            if (i % 4 == 3) tag.putString("InhabitedTime", "mod");
            var original = tag.copy();
            var previous = CheckpointNbt.ordered(tag);
            if (previous.contains("LastUpdate", net.minecraft.nbt.Tag.TAG_LONG)) {
                previous.remove("LastUpdate");
                if (previous.contains("InhabitedTime", net.minecraft.nbt.Tag.TAG_LONG)) previous.remove("InhabitedTime");
            }
            assertArrayEquals(ChunkUploadService.compress(previous), CheckpointNbt.compressContent(tag));
            assertArrayEquals(ChunkUploadService.compress(CheckpointNbt.ordered(tag)), CheckpointNbt.compress(tag));
            assertEquals(original, tag);
        }
    }

    @Test void onlyRootClocksMayBeExcludedFromBaseComparison() throws Exception {
        var column = sample(new Random(341));
        var hash = referenceHash(column);
        var first = CheckpointNbt.compress(column);
        column.putLong("LastUpdate", 987);
        column.putLong("InhabitedTime", 650);
        assertEquals(hash, CheckpointNbt.replicaBase(KEY, column));
        assertFalse(java.util.Arrays.equals(first, CheckpointNbt.compress(column)));
        column.getCompound(ChunkState.KEY).getList("内容", 10).getCompound(0).putLong("LastUpdate", 987);
        assertNotEquals(hash, CheckpointNbt.replicaBase(KEY, column));
        assertEquals(referenceHash(column), CheckpointNbt.replicaBase(KEY, column));
        column.putInt("LastUpdate", 987);
        assertNull(CheckpointNbt.replicaBase(KEY, column));
    }
}
