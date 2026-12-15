package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.*;

class PresyncCheckpointTest {
    private static final ChunkKey KEY = new ChunkKey("minecraft:overworld", -1, 0);

    @Test
    void smallColumnsCanFillFiveCaptureBatchesBeforeTheFirstRoundTrip() throws Exception {
        // 模拟中心只在收满 160 格后批量回执。一次仅允许 16 格会让冻结线程停在第 17 格。
        var replies = new ArrayList<CompletableFuture<ControlMessage>>();
        var checkpoint = new PresyncCheckpoint("batch", frame -> {
            var future = new CompletableFuture<ControlMessage>();
            replies.add(future);
            if (replies.size() == 160) replies.forEach(reply -> reply.complete(accepted()));
            return future;
        });
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> {
            for (int x = 0; x < 160; x++)
                checkpoint.stageChunk(new ChunkKey("minecraft:overworld", x, 0), new byte[6144]);
            assertEquals(160, checkpoint.finish());
        });
    }

    @Test
    void waitsForEachPartAndHashesWholeRecord() throws Exception {
        byte[] bytes = new byte[ExitPayloadProtocol.FRAGMENT_BYTES + 1];
        bytes[bytes.length - 1] = 19;
        var frames = new ArrayList<ControlMessage>();
        var replies = new ArrayList<CompletableFuture<ControlMessage>>();
        var checkpoint = new PresyncCheckpoint("test", request -> {
            frames.add(request);
            var reply = new CompletableFuture<ControlMessage>();
            replies.add(reply);
            return reply;
        });
        checkpoint.stageChunk(KEY, bytes);
        assertEquals(1, frames.size());
        replies.get(0).complete(accepted());
        assertEquals(2, frames.size());
        for (int index = 0; index < frames.size(); index++) {
            ControlMessage frame = frames.get(index);
            assertEquals(MessageType.MERGE_CHECKPOINT, frame.type());
            assertEquals("test", frame.json().get("mergeId").getAsString());
            assertEquals("chunk", frame.json().get("kind").getAsString());
            assertEquals(KEY.asString(), frame.json().get("key").getAsString());
            assertEquals(index, frame.json().get("part").getAsInt());
            assertEquals(bytes.length, frame.json().get("totalBytes").getAsInt());
            assertEquals(Sha256.hex(bytes), frame.json().get("sha256").getAsString());
            assertArrayEquals(ExitPayloadProtocol.fragment(bytes, index), frame.binary());
        }
        replies.get(1).complete(accepted());
        assertEquals(1, checkpoint.finish());
        assertThrows(IOException.class, () -> checkpoint.stageChunk(KEY, bytes));
    }

    @Test
    void wrongResponseTypeCannotConfirmTailOrSendNextPart() throws Exception {
        var frames = new ArrayList<ControlMessage>();
        var checkpoint = new PresyncCheckpoint("test", frame -> {
            frames.add(frame);
            return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ERROR, accepted().json()));
        });
        checkpoint.stageChunk(KEY, new byte[ExitPayloadProtocol.FRAGMENT_BYTES + 1]);
        assertThrows(ExecutionException.class, checkpoint::finish);
        assertEquals(1, frames.size());
    }

    @Test
    void playerAnchorMustBeInFinalSnapshotEvenForNegativeCoordinates() throws Exception {
        var frames = new ArrayList<ControlMessage>();
        var checkpoint = new PresyncCheckpoint("test", frame -> {
            frames.add(frame);
            return CompletableFuture.completedFuture(accepted());
        });
        String id = UUID.randomUUID().toString();
        CompoundTag player = new CompoundTag();
        player.putString("Dimension", KEY.dimension());
        ListTag position = new ListTag();
        position.add(DoubleTag.valueOf(-0.25));
        position.add(DoubleTag.valueOf(64));
        position.add(DoubleTag.valueOf(0.25));
        player.put("Pos", position);
        assertThrows(IOException.class, () -> checkpoint.stagePlayer(id, player));
        assertTrue(frames.isEmpty());
        checkpoint.stageChunk(KEY, new byte[]{1});
        byte[] data = checkpoint.stagePlayer(id, player);
        assertEquals(1, checkpoint.finish());
        assertEquals("player", frames.get(1).json().get("kind").getAsString());
        assertArrayEquals(data, frames.get(1).binary());
    }

    private static ControlMessage accepted() {
        JsonObject json = new JsonObject();
        json.addProperty("accepted", true);
        return ControlMessage.of(MessageType.MERGE_CHECKPOINT, json);
    }
}
