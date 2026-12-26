package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkUploadService;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.util.Sha256;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MergeDraftTest {
    private final UUID source = UUID.randomUUID(), merge = UUID.randomUUID();
    private final ChunkRegistry registry = new ChunkRegistry(null, null);
    private final ChunkKey key = new ChunkKey("minecraft:overworld", -2, 3);
    private final MergeCheckpointBuffer buffer = new MergeCheckpointBuffer(merge, source, Set.of(source));
    private final ChunkDataHandlers data = ChunkDataHandlers.register((type, handler) -> {}, null, registry);
    private final byte[] draft, full;

    MergeDraftTest() {
        SharedConstants.tryDetectVersion();
        registry.tryClaim(key, source);
        var tag = new CompoundTag();
        tag.putInt("xPos", key.x());
        tag.putInt("zPos", key.z());
        tag.putString("Status", "minecraft:full");
        tag.putString("name", "测试");
        draft = ChunkUploadService.compress(imsng.player_to_player.group.CheckpointNbt.ordered(tag));
        tag.putLong("LastUpdate", 112);
        full = ChunkUploadService.compress(imsng.player_to_player.group.CheckpointNbt.ordered(tag));
    }

    private JsonObject frame(String kind, String key, byte[] value) {
        var json = new JsonObject();
        json.addProperty("kind", kind);
        json.addProperty("mergeId", merge.toString());
        json.addProperty("key", key);
        json.addProperty("part", 0);
        json.addProperty("totalBytes", value.length);
        json.addProperty("sha256", Sha256.hex(value));
        return json;
    }

    private JsonObject reference() {
        var json = frame("reference", key.asString(), full);
        json.addProperty("lastUpdate", 112);
        json.addProperty("basis", Sha256.hex(draft));
        return json;
    }

    private void player() {
        byte[] player = {1, 2, 3};
        assertTrue(buffer.offer(frame("player", source.toString(), player), player, registry, data));
    }

    @Test
    void draftAloneIsNotAnAuthorizedFinalChunk() {
        assertTrue(buffer.offer(frame("draft", key.asString(), draft), draft, registry, data));
        player();
        assertTrue(buffer.seal(0).chunkDeltas().isEmpty());
        assertFalse(buffer.offer(reference(), new byte[0], registry, data));
    }

    @Test
    void timestampOnlyReferenceRebuildsTheExactFinalBytesAndRetainsGrant() {
        assertTrue(buffer.offer(frame("draft", key.asString(), draft), draft, registry, data));
        assertTrue(buffer.offer(reference(), new byte[0], registry, data));
        player();
        assertArrayEquals(full, buffer.seal(1).chunkDeltas().get(0).payload());
        buffer.verifyCurrent();
        assertTrue(registry.release(key, source));
        registry.tryClaim(key, source);
        assertThrows(IllegalStateException.class, buffer::verifyCurrent);
    }

    @Test
    void regrantedOrChangedDraftCannotBeReferencedAndFullFallbackRemainsAvailable() {
        var initial = frame("draft", key.asString(), draft);
        assertTrue(buffer.offer(initial, draft, registry, data));
        var wrong = reference();
        wrong.addProperty("basis", Sha256.hex("different"));
        assertFalse(buffer.offer(wrong, new byte[0], registry, data));
        registry.release(key, source);
        registry.tryClaim(key, source);
        assertFalse(buffer.offer(reference(), new byte[0], registry, data));
        assertTrue(buffer.offer(frame("chunk", key.asString(), full), full, registry, data));
        player();
        assertArrayEquals(full, buffer.seal(1).chunkDeltas().get(0).payload());
        buffer.verifyCurrent();
    }
}
