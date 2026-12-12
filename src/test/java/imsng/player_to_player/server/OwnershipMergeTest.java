package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.registry.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** 使用真实 HELLO、计划、双方冻结屏障和本地 WAL，传输层以记录报文的内存连接代替。 */
class OwnershipMergeTest {
    @TempDir Path temporary;
    private final GroupTable groups = new GroupTable();
    private final Peer source = new Peer();
    private final Peer target = new Peer();
    private final Map<MessageType, MessageHandler> handlers = new EnumMap<>(MessageType.class);
    private final ChunkKey key = new ChunkKey("minecraft:the_nether", -10, 2);
    private Path wal;
    private ChunkRegistry registry;
    private MergeCoordinator coordinator;
    private JsonObject plan;

    @BeforeEach
    void prepare() {
        wal = temporary.resolve("registry.jsonl");
        registry = new ChunkRegistry(null, null, new RegistryMutationJournal(wal));
        GlobalConfig config = new GlobalConfig();
        ComputeTable computes = new ComputeTable();
        PlayerTable players = new PlayerTable();
        HelloHandler hello = new HelloHandler(config, computes,
                new EnvironmentSnapshotManager(temporary.resolve("source"),
                        temporary.resolve("repository"), List.of(), 10), "world", players, null);
        for (Peer peer : List.of(source, target)) {
            JsonObject request = new JsonObject();
            request.addProperty("version", Protocol.VERSION);
            request.addProperty("clientId", peer.id.toString());
            request.addProperty("playerName", peer == source ? "Source" : "Target");
            request.addProperty("mode", "client");
            hello.handle(peer, ControlMessage.of(MessageType.HELLO, request));
            String environment = "a".repeat(64);
            assertEquals("", EnvironmentAdmissionGate.SERVER.admit(groups, peer.id, environment,
                    () -> environment, () -> groups.createGroup(peer.id)));
        }
        ChunkDataHandlers data = ChunkDataHandlers.register(handlers::put, null, registry);
        coordinator = MergeCoordinator.register(handlers::put, config, registry, groups,
                new ComputeTable(), players, new PermissionRelay(null, groups), data);
        assertTrue(registry.tryClaim(key, source.id).granted());
        JsonObject request = new JsonObject();
        request.addProperty("targetGroupId", target.id.toString());
        handlers.get(MessageType.MERGE_REQUEST).handle(source,
                ControlMessage.of(MessageType.MERGE_REQUEST, request));
        plan = source.message(MessageType.MERGE_PLAN);
        assertEquals(source.id.toString(), plan.getAsJsonArray("sourceMembers").get(0).getAsString());
        assertEquals(1, plan.getAsJsonArray("sourceMembers").size());
        progress(source, "transport_ready");
        progress(target, "transport_ready");
        progress(target, "caught_up");
    }

    @AfterEach
    void cleanup() {
        if (coordinator != null) coordinator.shutdown();
        HelloHandler.clearAll();
        EnvironmentAdmissionGate.SERVER.clear();
    }

    @Test
    void commitMovesOnlyRemainingClaimsAndRejectsDelayedOldPrimaryRequests() {
        var oldAuthority = groups.primaryAuthority(source.id);
        var continuingAuthority = groups.primaryAuthority(target.id);
        ChunkKey released = new ChunkKey("minecraft:overworld", 8, 7);
        assertTrue(registry.tryClaim(released, source.id).granted());
        assertTrue(registry.release(released, source.id));
        progress(source, "switched");
        assertEquals(target.id, groups.groupOf(source.id));
        assertEquals(target.id, registry.ownerOf(key));
        assertEquals(target.id, new RegistryMutationJournal(wal).replay(Map.of()).get(key));
        var inherited = target.message(MessageType.MERGE_COMMIT).getAsJsonArray("inheritedChunks");
        assertEquals(1, inherited.size());
        assertEquals(key.asString(), inherited.get(0).getAsString());
        assertFalse(source.message(MessageType.MERGE_COMMIT).has("inheritedChunks"));
        assertTrue(continuingAuthority.getAsBoolean());
        assertFalse(registry.tryClaim(released, source.id, oldAuthority).granted());
        groups.createGroup(source.id);
        assertFalse(registry.tryClaim(released, source.id, oldAuthority).granted());
        assertTrue(registry.tryClaim(released, source.id, groups.primaryAuthority(source.id)).granted());
    }

    @Test
    void targetReconnectingAfterCaughtUpCannotUseTheOldProcessAck() {
        HelloHandler.unregister(target.id, target);
        Peer replacement = new Peer(target.id);
        HelloHandler hello = new HelloHandler(new GlobalConfig(), new ComputeTable(),
                new EnvironmentSnapshotManager(temporary.resolve("source"),
                        temporary.resolve("repository"), List.of(), 10), "world", new PlayerTable(), null);
        JsonObject request = new JsonObject();
        request.addProperty("version", Protocol.VERSION);
        request.addProperty("clientId", target.id.toString());
        request.addProperty("playerName", "Target");
        request.addProperty("mode", "client");
        hello.handle(replacement, ControlMessage.of(MessageType.HELLO, request));
        progress(source, "switched");
        assertNotNull(source.message(MessageType.MERGE_ABORT));
        assertFalse(replacement.messages.containsKey(MessageType.MERGE_COMMIT));
        assertEquals(source.id, groups.groupOf(source.id));
        assertEquals(source.id, registry.ownerOf(key));
    }

    @Test
    void emptySourceIsAValidMerge() {
        assertTrue(registry.release(key, source.id));
        progress(source, "switched");
        assertEquals(target.id, groups.groupOf(source.id));
        assertEquals(0, target.message(MessageType.MERGE_COMMIT).getAsJsonArray("inheritedChunks").size());
    }

    @Test
    void sourceFreezeBeforeFinalAckAbortsWithoutPublishing() {
        registry.freezeForExit(source.id);
        assertAborted();
    }

    @Test
    void targetExitReservationBeforeFinalAckAbortsWithoutPublishing() {
        coordinator.setExitHandoffGate(target.id::equals);
        assertAborted();
    }

    @Test
    void changedSourceRosterAbortsWithoutMovingClaims() {
        assertTrue(groups.addSecondary(source.id, UUID.randomUUID()));
        assertAborted();
    }

    @Test
    void failedWalAbortsBothPeersWithoutMovingClaims() throws Exception {
        Files.move(wal, temporary.resolve("original.jsonl"));
        Files.createDirectory(wal);
        assertAborted();
    }

    private void assertAborted() {
        progress(source, "switched");
        progress(source, "switched");
        assertEquals(source.id, registry.ownerOf(key));
        for (Peer peer : List.of(source, target)) {
            assertEquals(peer.id, groups.groupOf(peer.id));
            assertNotNull(peer.message(MessageType.MERGE_ABORT));
            assertFalse(peer.messages.containsKey(MessageType.MERGE_COMMIT));
        }
    }

    private void progress(Peer peer, String phase) {
        JsonObject json = new JsonObject();
        json.add("mergeId", plan.get("mergeId"));
        json.addProperty("phase", phase);
        json.addProperty("success", true);
        handlers.get(MessageType.MERGE_PROGRESS).handle(peer, ControlMessage.of(MessageType.MERGE_PROGRESS, json));
    }

    private static final class Peer implements ControlConnection {
        private final UUID id;
        Peer() { this(UUID.randomUUID()); }
        Peer(UUID id) { this.id = id; }
        private final Map<MessageType, JsonObject> messages = new EnumMap<>(MessageType.class);
        private JsonObject message(MessageType type) {
            assertTrue(messages.containsKey(type), () -> "未收到 " + type + "，实际收到 " + messages);
            return messages.get(type);
        }
        public void send(ControlMessage message) { messages.put(message.type(), message.json()); }
        public CompletableFuture<ControlMessage> request(ControlMessage message) { throw new UnsupportedOperationException(); }
        public SocketAddress remoteAddress() { return null; }
        public UUID peerId() { return id; }
        public void setPeerId(UUID value) { assertEquals(id, value); }
        public boolean isOpen() { return true; }
        public void close() { }
    }
}
