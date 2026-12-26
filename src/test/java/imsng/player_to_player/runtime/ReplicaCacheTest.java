package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReplicaCacheTest {
    private final ChunkKey key = new ChunkKey("minecraft:overworld", 0, -1);
    private final byte[] data = {3, 4, 5};

    private ControlMessage request(ChunkKey key) {
        JsonObject json = new JsonObject();
        json.addProperty("dimension", key.dimension());
        json.addProperty("x", key.x());
        json.addProperty("z", key.z());
        return ControlMessage.of(MessageType.CHUNK_DATA_REQUEST, json);
    }

    @Test
    void onlyMatchingCenterProofMayReusePinnedBytesAndTheySurviveEviction() {
        var cache = new ReplicaCache(4);
        cache.put(key, data);
        var query = request(key);
        var offered = cache.offer(query);
        assertNotNull(offered);
        assertEquals(Sha256.hex(data), query.json().get("cachedSha256").getAsString());
        var other = new ChunkKey("minecraft:the_end", 0, -1);
        assertNull(cache.offer(request(other)));
        cache.put(other, data);
        assertEquals(1, cache.size());
        assertEquals(3, cache.bytes());
        assertNull(cache.offer(request(key)));
        JsonObject answer = request(key).json();
        answer.addProperty("exists", true);
        answer.addProperty("reuseSha256", Sha256.hex(data));
        var result = offered.restore(ControlMessage.of(MessageType.CHUNK_DATA, answer));
        assertArrayEquals(data, result.binary());
        result.binary()[0] = 0;
        assertArrayEquals(data, offered.restore(ControlMessage.of(MessageType.CHUNK_DATA, answer)).binary());
        answer.addProperty("z", 0);
        assertThrows(IllegalArgumentException.class, () -> offered.restore(ControlMessage.of(MessageType.CHUNK_DATA, answer)));
    }

    @Test
    void measuredTrafficOnlyCountsValidatedMatchesOfOneWorker() {
        var cache = new ReplicaCache(128);
        cache.put(key, data);
        var offered = cache.offer(request(key));
        var usage = new ReplicaCache.Usage();
        var miss = ControlMessage.of(MessageType.CHUNK_DATA, request(key).json(), data);
        assertSame(miss, usage.restore(offered, miss));
        var rejected = ControlMessage.of(MessageType.ERROR);
        assertSame(rejected, usage.restore(offered, rejected));
        var ack = request(key).json();
        ack.addProperty("exists", true);
        ack.addProperty("reuseSha256", Sha256.hex(data));
        assertArrayEquals(data, usage.restore(offered, ControlMessage.of(MessageType.CHUNK_DATA, ack)).binary());
        ack.addProperty("z", 1);
        assertThrows(IllegalArgumentException.class,
                () -> usage.restore(offered, ControlMessage.of(MessageType.CHUNK_DATA, ack)));
        assertEquals(new ReplicaCache.Reuse(3, 1, data.length, 0), usage.snapshot());
        assertEquals(new ReplicaCache.Reuse(0, 0, 0, 0), new ReplicaCache.Usage().snapshot());
    }

    @Test
    void currentCenterPayloadOrErrorAlwaysWinsOverCachedTerrain() {
        var cache = new ReplicaCache(128);
        cache.put(key, data);
        var offered = cache.offer(request(key));
        var changed = ControlMessage.of(MessageType.CHUNK_DATA, request(key).json(), new byte[]{8});
        assertSame(changed, offered.restore(changed));
        var refused = ControlMessage.of(MessageType.ERROR);
        assertSame(refused, offered.restore(refused));
        JsonObject mismatch = request(key).json();
        mismatch.addProperty("exists", true);
        mismatch.addProperty("reuseSha256", Sha256.hex("different"));
        assertThrows(IllegalArgumentException.class, () -> offered.restore(ControlMessage.of(MessageType.CHUNK_DATA, mismatch)));
        cache.put(key, new byte[129]);
        assertEquals(3, cache.bytes());
        cache.clear();
        assertEquals(0, cache.bytes());
        assertNull(cache.offer(request(key)));
    }
}
