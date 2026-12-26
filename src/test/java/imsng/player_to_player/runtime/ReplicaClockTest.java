package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ChunkUploadService;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.server.ReplicaTestCenter;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class ReplicaClockTest {
    private static final ChunkKey KEY = new ChunkKey("minecraft:overworld", -8, 13);

    private static CompoundTag column(long time, long inhabited) {
        var tag = new CompoundTag();
        tag.putInt("xPos", KEY.x());
        tag.putInt("zPos", KEY.z());
        tag.putString("Status", "minecraft:full");
        tag.putLong("LastUpdate", time);
        tag.putLong("InhabitedTime", inhabited);
        var state = new CompoundTag();
        state.putInt("version", 1);
        state.putLong("LastUpdate", 31);
        state.putLong("InhabitedTime", 74);
        state.putByteArray("mod:fixture", new byte[]{2, 5});
        tag.put(ChunkState.KEY, state);
        var ticks = new ListTag();
        for (int pos : new int[]{3, 12}) {
            var tick = new CompoundTag();
            tick.putInt("x", pos);
            ticks.add(tick);
        }
        tag.put("block_ticks", ticks);
        return tag;
    }

    static ControlMessage request(ChunkKey key) {
        var json = new JsonObject();
        json.addProperty("dimension", key.dimension());
        json.addProperty("x", key.x());
        json.addProperty("z", key.z());
        return ControlMessage.of(MessageType.CHUNK_DATA_REQUEST, json);
    }

    static CompoundTag decode(byte[] data) throws Exception {
        return NbtIo.readCompressed(new ByteArrayInputStream(data), NbtAccounter.create(8L << 20));
    }

    @Test
    void centerRetainsBothRootTimesAndAllOtherFieldsWithoutSendingBinary() throws Exception {
        var cache = new ReplicaCache(4096);
        var old = column(5400, 2054);
        cache.put(KEY, ChunkUploadService.compress(old));
        var query = request(KEY);
        var offer = cache.offer(query);
        var usage = new ReplicaCache.Usage();
        for (var current : List.of(column(6400, 2054), column(1L << 48, 1L << 52), column(0, 0))) {
            var fresh = ChunkUploadService.compress(current);
            var response = ReplicaTestCenter.respond(query, KEY, fresh, decode(fresh));
            assertEquals(0, response.binary().length, "只有两个根时间字段变化时不应下载完整区块");
            assertTrue(response.json().has("reuseClockBaseSha256"));
            assertEquals(current, decode(usage.restore(offer, response).binary()));
            assertEquals(current, decode(offer.restore(response).binary()), "重复提议仍引用原始副本");
        }
        assertEquals(3, usage.snapshot().hits());
        assertEquals(3, usage.snapshot().clockHits());
        var exact = ChunkUploadService.compress(old);
        var raw = ReplicaTestCenter.respond(query, KEY, exact, decode(exact));
        assertTrue(raw.json().has("reuseSha256"));
        assertFalse(raw.json().has("reuseClockBaseSha256"));
        assertArrayEquals(exact, offer.restore(raw).binary());
    }

    @Test
    void changesBeyondTheTwoLongsOrUnsupportedFieldsReturnTheWholeColumn() throws Exception {
        var cache = new ReplicaCache(4096);
        cache.put(KEY, ChunkUploadService.compress(column(1, 2)));
        var query = request(KEY);
        var offer = cache.offer(query);
        assertTrue(query.json().has("cachedClockBaseSha256"));
        for (var mutate : List.<Consumer<CompoundTag>>of(
                t -> t.getCompound(ChunkState.KEY).putLong("LastUpdate", 90),
                t -> t.getCompound(ChunkState.KEY).putLong("InhabitedTime", 55),
                t -> t.getCompound(ChunkState.KEY).putByteArray("mod:fixture", new byte[]{4}),
                t -> t.putShort("LastUpdate", (short) 1),
                t -> t.remove("InhabitedTime"),
                t -> t.putString("Status", "minecraft:features"),
                t -> t.getList("block_ticks", 10).getCompound(1).putInt("x", 99),
                t -> t.putLongArray("heightmap", new long[]{9, 7}))) {
            var tag = column(2, 3);
            mutate.accept(tag);
            var current = ChunkUploadService.compress(tag);
            var response = ReplicaTestCenter.respond(query, KEY, current, decode(current));
            assertArrayEquals(current, response.binary());
            assertSame(response, offer.restore(response));
        }
    }

    @Test
    void rejectsMalformedClockProofAndRawProofCombination() throws Exception {
        var cache = new ReplicaCache(4096);
        var base = ChunkUploadService.compress(column(0, 1));
        cache.put(KEY, base);
        var query = request(KEY);
        var offered = cache.offer(query);
        var fresh = ChunkUploadService.compress(column(2, 3));
        var reply = ReplicaTestCenter.respond(query, KEY, fresh, decode(fresh));
        assertTrue(reply.json().has("reuseClockBaseSha256"));
        for (var mutate : List.<Consumer<JsonObject>>of(
                t -> t.remove("lastUpdate"),
                t -> t.addProperty("inhabitedTime", 2.5),
                t -> t.addProperty("x", 0),
                t -> t.addProperty("reuseSha256", query.json().get("cachedSha256").getAsString()),
                t -> t.addProperty("reuseClockBaseSha256", "bad"))) {
            var tampered = reply.json().deepCopy();
            mutate.accept(tampered);
            assertThrows(IllegalArgumentException.class, () ->
                    offered.restore(ControlMessage.of(MessageType.CHUNK_DATA, tampered)));
        }
        assertThrows(IllegalArgumentException.class, () -> offered.restore(
                ControlMessage.of(MessageType.CHUNK_DATA, reply.json(), base)));
    }

    @Test
    void invalidDataWrongCoordinateMissingTimesAndLargeDataCanOnlyOfferExactBytes() {
        var cache = new ReplicaCache(1 << 20);
        var missing = column(10, 11);
        missing.remove("LastUpdate");
        var wrong = column(10, 11);
        wrong.putInt("zPos", 12);
        var large = column(11, 12);
        large.putByteArray("huge", new byte[5 << 20]);
        for (byte[] data : List.of(new byte[]{5}, ChunkUploadService.compress(wrong),
                ChunkUploadService.compress(missing), ChunkUploadService.compress(large))) {
            cache.put(KEY, data);
            var query = request(KEY);
            assertNotNull(cache.offer(query));
            assertTrue(query.json().has("cachedSha256"));
            assertFalse(query.json().has("cachedClockBaseSha256"));
        }
    }
}
