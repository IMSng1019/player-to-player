package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** 接收失败不得继续发送尾部成功 ACK；测试直接覆盖实际解码/暂存入口。 */
class PresyncReceiverValidationTest {
    @AfterEach void clean() { PresyncStore.clear(); }

    @Test
    void corruptOrMisplacedChunkFailsInsteadOfSilentlyAcknowledging() {
        PresyncReceiver receiver = new PresyncReceiver(null, null, "test", Set.of(), phase -> { });
        assertThrows(java.io.IOException.class,
                () -> receiver.stageChunk("minecraft:overworld;1;2", new byte[]{1, 2, 3}));
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", 5); tag.putInt("zPos", 2);
        assertThrows(java.io.IOException.class,
                () -> receiver.stageChunk("minecraft:overworld;1;2", ChunkUploadService.compress(tag)));
        assertEquals(0, PresyncStore.size());
    }

    @Test
    void capacityOverflowFailsWithoutReplacingExistingRecords() {
        for (int x = 0; x < 4096; x++)
            PresyncStore.put(new ChunkKey("minecraft:overworld", x, 0), new CompoundTag());
        assertThrows(IllegalStateException.class, () ->
                PresyncStore.put(new ChunkKey("minecraft:overworld", 4096, 0), new CompoundTag()));
        assertEquals(4096, PresyncStore.size());
    }

    @Test
    void cancelledReceiverCannotRefillClearedStore() {
        PresyncReceiver receiver = new PresyncReceiver(null, null, "test", Set.of(), phase -> { });
        receiver.cancel();
        PresyncStore.clear();
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", 1); tag.putInt("zPos", 2);
        assertThrows(java.io.IOException.class, () -> receiver.stageChunk(
                "minecraft:overworld;1;2", ChunkUploadService.compress(tag)));
        assertEquals(0, PresyncStore.size());
    }

    @Test
    void missingMemberMustNotReceiveTailAck(@TempDir Path players) throws Exception {
        var stream = new Script();
        stream.out.writeByte(PresyncProtocol.TYPE_SNAPSHOT_DONE);
        stream.out.writeByte(PresyncProtocol.TYPE_TAIL_DONE);
        var receiver = new PresyncReceiver(stream, players, "missing", Set.of(UUID.randomUUID()), phase -> { });
        assertThrows(IOException.class, receiver::run);
        assertArrayEquals(new byte[]{PresyncProtocol.TYPE_ACK_SNAPSHOT}, stream.replies.toByteArray());
    }

    @Test
    void foreignPlayerCannotTouchAnExistingFile(@TempDir Path players) throws Exception {
        UUID outsider = UUID.randomUUID();
        Path original = players.resolve(outsider + ".dat");
        java.nio.file.Files.writeString(original, "original");
        var stream = new Script();
        stream.out.writeByte(PresyncProtocol.TYPE_SNAPSHOT_DONE);
        PresyncProtocol.writeRecord(stream.out, PresyncProtocol.TYPE_PLAYER, outsider.toString(),
                PlayerStateNbt.encode(new CompoundTag()));
        var receiver = new PresyncReceiver(stream, players, "foreign", Set.of(UUID.randomUUID()), phase -> { });
        IOException error = assertThrows(IOException.class, receiver::run);
        assertTrue(error.getCause().getMessage().contains("不属于本次迁移"));
        assertEquals("original", java.nio.file.Files.readString(original));
        assertArrayEquals(new byte[]{PresyncProtocol.TYPE_ACK_SNAPSHOT}, stream.replies.toByteArray());
    }

    @Test
    void pairedClocksNeedThisTransactionsBaselineAndCannotOverwritePayloadFields() throws Exception {
        var key = new ChunkKey("minecraft:overworld", 1, 2);
        var early = new Script();
        PresyncProtocol.writeChunkClocks(early.out, key.asString(), 100, 700, null);
        var receiver = new PresyncReceiver(early, null, "pair-early", Set.of(), phase -> { });
        assertThrows(IOException.class, receiver::run);
        assertEquals(0, early.replies.size());

        var missing = new Script();
        PresyncProtocol.writeMarker(missing.out, PresyncProtocol.TYPE_SNAPSHOT_DONE);
        PresyncProtocol.writeChunkClocks(missing.out, key.asString(), 100, 700, null);
        var noBase = new PresyncReceiver(missing, null, "pair-missing", Set.of(), phase -> { });
        assertThrows(IllegalStateException.class, noBase::run);
        assertArrayEquals(new byte[]{PresyncProtocol.TYPE_ACK_SNAPSHOT}, missing.replies.toByteArray());

        var conflict = new Script();
        var tag = new CompoundTag();
        tag.putInt("xPos", 1);
        tag.putInt("zPos", 2);
        tag.putLong("InhabitedTime", 99);
        PresyncProtocol.writeChunkClocks(conflict.out, key.asString(), 100, 700, ChunkUploadService.compress(tag));
        var duplicate = new PresyncReceiver(conflict, null, "pair-duplicate", Set.of(), phase -> { });
        IOException error = assertThrows(IOException.class, duplicate::run);
        assertTrue(error.getCause().getMessage().contains("重复时间字段"));
        assertEquals(0, conflict.replies.size());
    }

    @Test
    void timestampCannotUsePreviousTransactionAsBaseline() throws Exception {
        ChunkKey previous = new ChunkKey("minecraft:overworld", -2, 4);
        PresyncStore.put(previous, new CompoundTag());
        var stream = new Script();
        stream.out.writeByte(PresyncProtocol.TYPE_SNAPSHOT_DONE);
        PresyncProtocol.writeStampedChunk(stream.out, previous.asString(), 100, null);
        var receiver = new PresyncReceiver(stream, null, "no-base", Set.of(), phase -> { });
        assertThrows(IllegalStateException.class, receiver::run);
        assertFalse(PresyncStore.take(previous).contains("LastUpdate"));
    }

    private static final class Script implements PresyncChannel {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final ByteArrayOutputStream replies = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        public InputStream inputStream() { return new ByteArrayInputStream(bytes.toByteArray()); }
        public OutputStream outputStream() { return replies; }
        public boolean isOpen() { return true; }
        public void abort() { }
    }
}
