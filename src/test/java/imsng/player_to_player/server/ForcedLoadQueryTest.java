package imsng.player_to_player.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class ForcedLoadQueryTest {
    private static final String DIM = "minecraft:overworld";
    private final GroupTable groups = new GroupTable();
    private final ChunkRegistry registry = new ChunkRegistry(null, null);
    private final Node a = new Node(), b = new Node();
    private final Map<UUID, Node> peers = Map.of(a.id, a, b.id, b);
    private final ChunkKey left = key(-10), right = key(14), inactive = key(100);
    private static ChunkKey key(int x) { return new ChunkKey(DIM, x, -1); }

    ForcedLoadQueryTest() {
        groups.createGroup(a.id);
        groups.createGroup(b.id);
        registry.tryClaim(left, a.id);
        registry.tryClaim(right, b.id);
    }

    private CompletableFuture<String> query() {
        var query = new ForcedLoadQuery(DIM, null);
        return query.request(groups, registry, peers::get, () -> Set.of(left, inactive), Runnable::run);
    }

    @Test
    void liveOwnersOverrideOldDiskTicketsWhileUnclaimedForcedChunksSurvive() {
        var result = query();
        assertNotNull(a.request);
        assertNotNull(b.request);
        a.finish();
        assertFalse(result.isDone());
        b.finish(right);
        String answer = result.join();
        assertTrue(answer.contains("[14, -1]"));
        assertTrue(answer.contains("[100, -1]"));
        assertFalse(answer.contains("[-10, -1]"));
        assertEquals(2, registry.size(), "查询不能给未占用列加票");
    }

    @Test
    void oldOwnerOrPartialResponsesNeverProduceAPartialGlobalCount() {
        var result = query();
        a.finish(left);
        registry.release(left, a.id);
        registry.tryClaim(left, a.id);
        b.finish(right);
        assertEquals(ForcedLoadQuery.RETRY, result.join());
    }

    @Test
    void rejectingOwnerDoesNotEraseKnownLocations() {
        var result = query();
        a.finish(left);
        b.answer.completeExceptionally(new java.io.IOException("disconnected"));
        assertEquals(ForcedLoadQuery.RETRY, result.join());
    }

    @Test
    void reportingSomeoneElsesPositionIsRejected() {
        var result = query();
        a.finish(right);
        b.finish();
        assertEquals(ForcedLoadQuery.RETRY, result.join());
    }

    @Test
    void frozenOrReassembledGroupMustNotBeUsed() {
        var result = query();
        a.finish();
        groups.removeClient(a.id);
        groups.createGroup(a.id);
        b.finish();
        assertEquals(ForcedLoadQuery.RETRY, result.join());
        registry.freezeForDisconnect(b.id);
        assertEquals(ForcedLoadQuery.RETRY, query().join());
    }

    private static final class Node implements ControlConnection {
        private final UUID id = UUID.randomUUID();
        final CompletableFuture<ControlMessage> answer = new CompletableFuture<>();
        ControlMessage request;
        public void send(ControlMessage message) { fail(); }
        public CompletableFuture<ControlMessage> request(ControlMessage message) {
            request = message;
            assertEquals(MessageType.FORCELOAD_QUERY, message.type());
            assertEquals(DIM, message.json().get("dimension").getAsString());
            return answer;
        }
        void finish(ChunkKey... keys) {
            JsonObject result = request.json().deepCopy();
            result.addProperty("ready", true);
            JsonArray positions = new JsonArray();
            for (var key : keys) positions.add(Long.toString(ChunkPos.asLong(key.x(), key.z())));
            result.add("positions", positions);
            answer.complete(ControlMessage.of(MessageType.FORCELOAD_QUERY, result));
        }
        public java.net.SocketAddress remoteAddress() { return null; }
        public UUID peerId() { return id; }
        public void setPeerId(UUID id) { fail(); }
        public boolean isOpen() { return true; }
        public void close() { }
    }
}
