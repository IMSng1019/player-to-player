package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.p2p.P2PTransport;
import imsng.player_to_player.p2p.ReliableChannel;
import imsng.player_to_player.p2p.TcpTunnel;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class StandbyMirrorTest {
    private final UUID host = UUID.randomUUID(), backup = UUID.randomUUID();

    @Test
    void electedMemberReceivesOnlyAcknowledgedSnapshotsAndStopsWhenRevoked() throws Exception {
        Wire a = new Wire(), b = new Wire();
        a.peer = b;
        b.peer = a;
        var source = new ReliableChannel(a, "standby-host");
        var target = new ReliableChannel(b, "standby-backup");
        var allowed = new AtomicBoolean(true);
        var slot = new CountDownLatch(1);
        var consent = new JsonObject();
        consent.addProperty("source", host.toString());
        consent.addProperty("backup", backup.toString());
        consent.addProperty("lease", UUID.randomUUID().toString());
        try (var sender = new StandbyMirror(host, 1024, 256 * 1024, id -> fail(), id -> allowed.get());
             var receiver = new StandbyMirror(backup, 1024, 256 * 1024, id -> target, id -> true)) {
            sender.plan(host, false, consent);
            receiver.plan(host, true, consent);
            JsonObject header = JsonUtil.parseObject(TcpTunnel.readHeader(source, 5));
            assertEquals("standby", header.get("op").getAsString());
            assertFalse(sender.accept(UUID.randomUUID(), header, source, slot::countDown));
            var stale = header.deepCopy();
            stale.addProperty("lease", UUID.randomUUID().toString());
            assertFalse(sender.accept(backup, stale, source, slot::countDown));
            assertTrue(sender.accept(backup, header, source, slot::countDown));
            var rejected = new JsonObject();
            rejected.addProperty("written", false);
            var success = new JsonObject();
            success.addProperty("written", true);
            var message = new JsonObject();
            message.addProperty("dimension", "minecraft:overworld");
            message.addProperty("x", 1);
            message.addProperty("z", 2);
            sender.confirmed(ControlMessage.of(MessageType.CHUNK_DATA_UPLOAD, message, new byte[]{9}),
                    ControlMessage.of(MessageType.CHUNK_DATA_UPLOAD, rejected));
            sender.confirmed(ControlMessage.of(MessageType.PLAYER_DATA_UPLOAD, message, new byte[]{3}),
                    ControlMessage.of(MessageType.PLAYER_DATA, success));
            assertEquals(0, receiver.cache().size());
            var batch = new ChunkDeltaBatch(UUID.randomUUID(), 0, 1, List.of(
                    ChunkDelta.of(new ChunkKey("minecraft:overworld", 0, 0), 1, new byte[]{2}),
                    ChunkDelta.of(new ChunkKey("minecraft:the_end", 0, 0), 2, new byte[]{3,4})));
            sender.confirmed(ControlMessage.of(MessageType.CHUNK_DATA_BATCH, new JsonObject(), batch.encode()),
                    ControlMessage.of(MessageType.CHUNK_DATA_BATCH, success));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (receiver.cache().size() < 2 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(2, receiver.cache().size());
            assertEquals(3, receiver.cache().bytes());
            assertEquals(new StandbyMirror.ReplicaStats(2, 3), receiver.replicaFor(host));
            assertEquals(0, receiver.replicaFor(UUID.randomUUID()).chunks());
            assertNull(receiver.cache().offer(ControlMessage.of(MessageType.CHUNK_DATA_REQUEST, message)));
            allowed.set(false);
            assertTrue(slot.await(5, TimeUnit.SECONDS), "成员撤销后主端必须归还接待名额");
            receiver.plan(backup, false, null);
            assertEquals(2, receiver.cache().size(), "晋升后保留数据，等待中心逐列确认");
            assertEquals(0, receiver.replicaFor(backup).chunks(), "旧组缓存不得冒充新组的备用进度");
            receiver.close();
            assertEquals(0, receiver.cache().size());
        } finally {
            source.abort();
            target.abort();
            a.executor.shutdownNow();
            b.executor.shutdownNow();
        }
    }

    @Test void committedTickStreamRecoversFromDropsAndStaysBoundToItsLease() throws Exception {
        Wire a = new Wire(), b = new Wire();
        a.peer = b;
        b.peer = a;
        var source = new ReliableChannel(a, "strict-host");
        var target = new ReliableChannel(b, "strict-backup");
        var slot = new CountDownLatch(1);
        var sample = new TickRelayTest();
        var consent = new JsonObject();
        consent.addProperty("source", sample.host.toString());
        consent.addProperty("backup", backup.toString());
        consent.addProperty("lease", UUID.randomUUID().toString());
        try (var sender = new StandbyMirror(sample.host, 1 << 20, 2 << 20, id -> fail(), id -> true, () -> null);
             var receiver = new StandbyMirror(backup, 1 << 20, 2 << 20, id -> target, id -> true, () -> null)) {
            sender.plan(sample.host, false, consent);
            receiver.plan(sample.host, true, consent);
            JsonObject header = JsonUtil.parseObject(TcpTunnel.readHeader(source, 5));
            assertTrue(sender.accept(backup, header, source, slot::countDown));
            var first = sample.sample(1, true, 0);
            var rejected = TickRelayTest.part(first, 0);
            assertFalse(sender.confirmed(rejected, TickRelayTest.ack(rejected, false)));
            assertEquals(0, receiver.size());
            var late = TickRelayTest.part(sample.sample(2, false, 0), 0);
            assertTrue(sender.confirmed(late, TickRelayTest.ack(late, true)), "迟加入请求新的完整基线");
            var full = sample.sample(3, true, 600_000);
            var head = TickRelayTest.part(full, 0);
            assertFalse(sender.confirmed(head, TickRelayTest.ack(head, false)));
            assertEquals(0, receiver.size());
            var tail = TickRelayTest.part(full, 1);
            sender.confirmed(tail, TickRelayTest.ack(tail, true));
            var delta = TickRelayTest.part(sample.sample(4, false, 600_000), 0);
            sender.confirmed(delta, TickRelayTest.ack(delta, true));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (receiver.shadowSequence() < 4 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(4, receiver.shadowSequence());
            var point = receiver.reportFor(sample.host);
            assertNotNull(point);
            assertFalse(point.worker());
            assertEquals(4, point.sequence());
            assertEquals(full.frame().instance(), point.instance());
            assertEquals(consent.get("lease").getAsString(), point.lease().toString());
            assertEquals(1, receiver.replicaFor(sample.host).chunks());
            assertTrue(receiver.bytes() > 600_000);
            assertNotNull(receiver.localShadow());
            receiver.plan(backup, false, null);
            assertEquals(0, receiver.replicaFor(backup).chunks());
            assertTrue(receiver.localShadow().contains(sample.key));
            assertNull(receiver.reportFor(sample.host), "转为主端时旧候选仍可核验，但不能再上报为活动副本");
            receiver.close();
            assertNull(receiver.localShadow());
            assertEquals(0, receiver.size());
        } finally {
            source.abort();
            target.abort();
            a.executor.shutdownNow();
            b.executor.shutdownNow();
        }
    }

    private static final class Wire implements P2PTransport {
        final java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor();
        volatile Consumer<byte[]> receiver;
        volatile boolean open = true;
        Wire peer;
        public void send(byte[] data) {
            if (open && peer.open) peer.executor.execute(() -> {
                Consumer<byte[]> target = peer.receiver;
                if (target != null && peer.open) target.accept(data);
            });
        }
        public void setReceiver(Consumer<byte[]> receiver) { this.receiver = receiver; }
        public boolean isOpen() { return open; }
        public void close() { open = false; }
    }
}
