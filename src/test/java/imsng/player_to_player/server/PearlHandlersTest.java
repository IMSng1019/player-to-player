package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageHandler;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** 用可控的消息顺序和超时队列复现多个 Worker 间的交接，测试不依赖线程调度。 */
class PearlHandlersTest {
    private static final String DIMENSION = "minecraft:overworld";
    private final Map<MessageType, MessageHandler> handlers = new EnumMap<>(MessageType.class);
    private final Map<UUID, Peer> peers = new HashMap<>();
    private final List<Runnable> timeouts = new ArrayList<>();
    private final GroupTable groups = new GroupTable();
    private final ChunkRegistry chunks = new ChunkRegistry(null, null);
    private final Peer a = primary(), b = primary(), c = primary();
    private final UUID pearl = UUID.randomUUID(), hop = UUID.randomUUID(), life = UUID.randomUUID();
    private final ChunkKey key = new ChunkKey(DIMENSION, -2, 0);
    private final UUID thrower = UUID.randomUUID();

    private final UUID world = UUID.randomUUID();
    @TempDir Path registryDir;
    private PearlHandlers center;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        groups.addSecondary(a.id, thrower);
        assertTrue(chunks.tryClaim(key, b.id).granted());
        assertTrue(chunks.tryClaim(new ChunkKey(DIMENSION, -4, 0), c.id).granted());
        restart(world);
    }

    private void restart(UUID worldId) {
        if (center != null) {
            center.close();
        }
        handlers.clear();
        center = PearlHandlers.register(handlers::put, groups, chunks, new PearlLedger(registryDir, worldId),
                peers::get, timeouts::add, Runnable::run);
    }

    @AfterEach void close() {
        center.close();
    }

    @Test void interruptedPrepareRemainsAbortedAfterRestart() {
        send(a, begin(b, hop, -2));
        restart(world);
        prepare(b, hop, true);
        assertFalse(b.result());
        send(a, message("status", hop, 13));
        assertFalse(a.result());
        send(a, begin(b, hop, -2));
        assertEquals(2, b.inbox.size(), "旧请求重发不能再次投递");
        timeouts.get(0).run();
        assertEquals(2, a.inbox.size(), "重启前的计时器不能回写新状态");
    }

    @Test void offlineLandingStaysConsumedAcrossReconnectAndRestart() {
        send(a, begin(b, hop, -2));
        prepare(b, hop, true);
        peers.remove(a.id);
        hit(b, hop, -18);
        peers.put(a.id, a);
        restart(world);
        hit(b, hop, -18);
        assertEquals(1, a.inbox.size(), "离线时的落点不能补传");
        send(b, message("status", hop, 76));
        assertTrue(b.last().json().get("retired").getAsBoolean());
    }

    @Test void restartPreservesDeliveryAndRejectsReplayedHitsAndClonedEntities() {
        send(a, begin(b, hop, -2));
        prepare(b, hop, true);
        restart(world);
        send(a, message("status", hop, 43));
        assertTrue(a.result());
        hit(b, hop, -18);
        assertEquals(MessageType.PEARL_LANDED, a.last().type());
        restart(world);
        hit(b, hop, -18);
        assertEquals(3, a.inbox.size());
        send(a, begin(b, UUID.randomUUID(), -2));
        assertTrue(a.last().json().get("retired").getAsBoolean());
        assertEquals(2, b.inbox.size(), "不能通过换交接编号重新生成已落地珍珠");
    }

    @Test void failedAttemptIsRetiredWhenRetryOrSubsequentHopCommits() {
        send(a, begin(b, hop, -2));
        prepare(b, hop, false);
        UUID retry = UUID.randomUUID();
        send(a, begin(b, retry, -2));
        prepare(b, retry, true);
        restart(world);
        send(a, message("status", hop, 55));
        assertFalse(a.result());
        assertTrue(a.last().json().get("retired").getAsBoolean());
        UUID next = UUID.randomUUID();
        JsonObject onward = begin(c, next, -4);
        onward.addProperty("previousHop", retry.toString());
        send(b, onward);
        prepare(c, next, true);
        restart(world);
        send(b, message("status", retry, 56));
        assertTrue(b.result());
        assertTrue(b.last().json().get("retired").getAsBoolean());
        hit(c, next, -55);
        assertEquals(MessageType.PEARL_LANDED, a.last().type());
    }

    @Test void restoredPearlCanResumeWithNewChunkOwner() {
        send(a, begin(b, hop, -2));
        prepare(b, hop, true);
        restart(world);
        JsonObject restore = message("status", hop, 43);
        restore.addProperty("incoming", true);
        restore.addProperty("dimension", DIMENSION);
        restore.addProperty("x", -2);
        restore.addProperty("z", 0);
        send(c, restore);
        assertTrue(c.inbox.isEmpty(), "持有原记录不能代替区块所有权");
        assertTrue(chunks.release(key, b.id));
        assertTrue(chunks.tryClaim(key, c.id).granted());
        send(c, restore);
        assertTrue(c.result());
        restart(world);
        hit(b, hop, -18);
        assertEquals(1, a.inbox.size());
        hit(c, hop, -18);
        assertEquals(MessageType.PEARL_LANDED, a.last().type());
    }

    @Test void worldInstancesStaySeparateAndUnreadableDecisionsFailClosed() throws IOException {
        send(a, begin(b, hop, -2));
        prepare(b, hop, true);
        UUID otherWorld = UUID.randomUUID();
        restart(otherWorld);
        hit(b, hop, -18);
        assertEquals(1, a.inbox.size());
        send(a, message("status", hop, 14));
        assertFalse(a.result());
        restart(world);
        send(a, message("status", hop, 15));
        assertTrue(a.result());
        Path record = registryDir.resolve("pearls").resolve(world.toString())
                .resolve(pearl.toString().substring(0, 2)).resolve(pearl + ".json");
        Files.writeString(record, "{}");
        assertThrows(IOException.class, () -> new PearlLedger(registryDir, world).read(pearl));
        send(a, message("status", hop, 16));
        assertEquals(15, a.last().rid(), "损坏不能被静默处理为未提交");
    }

    @Test void ackRequiresTheRecipientAndDoesNotLeakTheSourceRequestId() {
        send(a, begin(b, hop, -2));
        send(a, begin(b, hop, -2));
        assertTrue(a.inbox.isEmpty());
        assertEquals(1, b.inbox.size());
        assertFalse(b.last().hasRid());
        assertEquals("offer", b.last().json().get("phase").getAsString());
        prepare(c, hop, true);
        assertTrue(a.inbox.isEmpty(), "第三方不能代答");
        prepare(b, hop, true);
        assertTrue(a.result());
        assertEquals(12L, a.last().rid());
        assertTrue(b.result());
        assertEquals(48L, b.last().rid());
        timeouts.get(0).run();
        assertEquals(1, a.inbox.size(), "已提交的事务不能因迟来的超时而撤销");
        send(a, message("status", hop, 101));
        assertTrue(a.result());
        assertEquals(101L, a.last().rid());
        assertEquals(2, b.inbox.size(), "查询结果不得再次投递");
    }

    @Test void failedInjectionAndTimeoutKeepSourceAndSuppressLateAccept() {
        send(a, begin(b, hop, -2));
        prepare(b, hop, false);
        assertFalse(a.result());
        assertFalse(b.result());
        UUID retry = UUID.randomUUID();
        send(a, begin(b, retry, -2));
        timeouts.get(1).run();
        assertFalse(a.result());
        prepare(b, retry, true);
        assertFalse(b.result());
        hit(b, retry, -18);
        assertEquals(2, a.inbox.size(), "回滚后的目标实体不再允许上报落点");
    }

    @Test void ownerAndClaimAreRevalidatedBeforeCommit() {
        send(a, begin(c, hop, -2));
        assertFalse(a.result());
        assertTrue(c.inbox.isEmpty());
        JsonObject forged = begin(b, UUID.randomUUID(), -2);
        forged.addProperty("throwerUuid", c.id.toString());
        send(a, forged);
        assertFalse(a.result());
        assertTrue(b.inbox.isEmpty());
        send(a, begin(b, UUID.randomUUID(), -1)); // 仅四邻相邻亦可交接
        assertEquals(1, b.inbox.size());
        assertTrue(chunks.release(key, b.id));
        prepare(b, UUID.fromString(b.last().json().get("transferId").getAsString()), true);
        assertFalse(b.result());
        assertFalse(a.result());
    }

    @Test void replacedSessionCannotCompleteAnOffer() {
        send(a, begin(b, hop, -2));
        peers.put(b.id, new Peer(b.id));
        prepare(b, hop, true);
        prepare(peers.get(b.id), hop, true);
        assertTrue(a.inbox.isEmpty());
        timeouts.get(0).run();
        assertFalse(a.result());
    }

    @Test void chainedHandoffUsesOriginalThrowerAndConsumesOnlyOneValidLanding() {
        send(a, begin(b, hop, -2));
        prepare(b, hop, true);
        UUID next = UUID.randomUUID();
        JsonObject onward = begin(c, next, -4);
        onward.addProperty("previousHop", hop.toString());
        onward.addProperty("throwerUuid", c.id.toString());
        onward.remove("life");
        send(b, onward);
        prepare(c, next, true);
        assertTrue(c.result());
        hit(b, hop, -18);     // 上一跳的过时碰撞
        hit(c, hop, -55);     // 错误编号
        hit(c, next, 2000);   // 越出持有组及其四邻
        hit(c, next, Double.NaN);
        assertEquals(1, a.inbox.size());
        hit(c, next, -55);
        hit(c, next, -55);
        assertEquals(2, a.inbox.size());
        assertEquals(MessageType.PEARL_LANDED, a.last().type());
        assertEquals(thrower.toString(), a.last().json().get("throwerUuid").getAsString());
        assertEquals(life.toString(), a.last().json().get("life").getAsString());
    }

    private Peer primary() {
        Peer peer = new Peer(UUID.randomUUID());
        groups.createGroup(peer.id);
        peers.put(peer.id, peer);
        return peer;
    }

    private JsonObject message(String phase, UUID transfer, long rid) {
        JsonObject j = new JsonObject();
        j.addProperty("phase", phase);
        j.addProperty("transferId", transfer.toString());
        j.addProperty("pearlId", pearl.toString());
        j.addProperty(Protocol.RID_FIELD, rid);
        return j;
    }

    private JsonObject begin(Peer target, UUID transfer, int x) {
        JsonObject j = message("begin", transfer, 12);
        j.addProperty("targetGroupId", target.id.toString());
        j.addProperty("throwerUuid", thrower.toString());
        j.addProperty("life", life.toString());
        j.addProperty("dimension", DIMENSION);
        j.addProperty("x", x);
        j.addProperty("z", 0);
        return j;
    }

    private void prepare(Peer target, UUID transfer, boolean success) {
        JsonObject j = message("prepared", transfer, 48);
        j.addProperty("accepted", success);
        send(target, j);
    }

    private void send(Peer from, JsonObject body) {
        handlers.get(MessageType.PEARL_HANDOFF).handle(from,
                ControlMessage.of(MessageType.PEARL_HANDOFF, body, new byte[]{1}));
    }

    private void hit(Peer from, UUID transfer, double x) {
        JsonObject j = message("hit", transfer, 0);
        j.remove(Protocol.RID_FIELD);
        j.addProperty("dimension", DIMENSION);
        j.addProperty("x", x);
        j.addProperty("y", 65.0);
        j.addProperty("z", 0);
        handlers.get(MessageType.PEARL_LANDED).handle(from, ControlMessage.of(MessageType.PEARL_LANDED, j));
    }

    private static final class Peer implements ControlConnection {
        private final UUID id;
        private final List<ControlMessage> inbox = new ArrayList<>();

        Peer(UUID id) { this.id = id; }
        ControlMessage last() { return inbox.get(inbox.size() - 1); }
        boolean result() { return last().json().get("handedOff").getAsBoolean(); }

        @Override public void send(ControlMessage m) { inbox.add(m); }
        @Override public CompletableFuture<ControlMessage> request(ControlMessage m) { throw new AssertionError(); }
        @Override public SocketAddress remoteAddress() { return null; }
        @Override public UUID peerId() { return id; }
        @Override public void setPeerId(UUID id) { throw new UnsupportedOperationException(); }
        @Override public boolean isOpen() { return true; }
        @Override public void close() {}
    }
}
