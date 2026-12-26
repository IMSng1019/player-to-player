package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ShadowPipeTest {
    @Test void parkedReplicaRequiresActivationAndReusesOnlyTheContentsConfirmedByTheCenter() throws Exception {
        var sample = new TickRelayTest();
        var first = sample.sample(4, true, 512);
        var next = sample.sample(5, false, 512);
        UUID lease = UUID.randomUUID();
        var signal = new java.io.PipedOutputStream();
        try (var input = new java.io.PipedInputStream(signal); signal; var parent = new ShadowPipe()) {
            parent.start(signal, 1 << 20);
            var child = CompletableFuture.supplyAsync(() -> {
                try { return ShadowPipe.park(input); }
                catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (!parent.ready() && System.nanoTime() < deadline) Thread.sleep(5);
            assertTrue(parent.ready());
            assertEquals(1, parent.publish(lease, sample.host, first.wire()).sequence());
            var receipt = parent.publish(lease, sample.host, next.wire());
            assertEquals(2, receipt.sequence());
            assertEquals(next.frame().instance(), receipt.instance());
            assertEquals(1, receipt.chunks());
            assertTrue(receipt.bytes() > 0);
            assertFalse(child.isDone(), "收到快照不是晋升");
            parent.close();
            assertFalse(child.isDone(), "备用流断开不授予任何写权");
            signal.write(WorkerWarmup.ACTIVATE);
            signal.flush();
            var saved = child.get(4, TimeUnit.SECONDS);
            assertEquals(sample.host, saved.owner());
            assertArrayEquals(next.frame().players().get(sample.host), saved.player(sample.host));
            var proposal = new JsonObject();
            proposal.addProperty("dimension", sample.key.dimension());
            proposal.addProperty("x", sample.key.x());
            proposal.addProperty("z", sample.key.z());
            var request = ControlMessage.of(MessageType.CHUNK_DATA_REQUEST, proposal);
            var offer = ShadowPipe.offer(saved, request);
            assertNotNull(offer);
            var reply = proposal.deepCopy();
            reply.addProperty("exists", true);
            reply.addProperty("reuseSha256", "0".repeat(64));
            assertThrows(IllegalArgumentException.class, () -> offer.restore(ControlMessage.of(MessageType.CHUNK_DATA, reply)));
            byte[] chunk = saved.chunk(sample.key);
            reply.addProperty("reuseSha256", Sha256.hex(chunk));
            assertArrayEquals(chunk, offer.restore(ControlMessage.of(MessageType.CHUNK_DATA, reply)).binary());
            reply.remove("reuseSha256");
            var changed = ControlMessage.of(MessageType.CHUNK_DATA, reply, new byte[]{99});
            assertSame(changed, offer.restore(changed), "中心已经更新时始终使用新内容");
        }
    }

    @Test void onlyACompleteBaselineCanChangeLeaseAndAClosedPipeNeverGrantsOwnership() throws Exception {
        var sample = new TickRelayTest();
        var first = sample.sample(1, true, 512);
        var next = sample.sample(2, false, 512);
        var ready = new ShadowPipe.Store(65536);
        UUID lease = UUID.randomUUID();
        assertNull(ready.apply(lease, UUID.randomUUID(), first.wire()));
        assertNotNull(ready.apply(lease, sample.host, first.wire()));
        assertNull(ready.apply(UUID.randomUUID(), sample.host, next.wire()));
        var active = ready.freeze();
        assertEquals(1, active.sequence());
        assertNull(ready.apply(lease, sample.host, next.wire()), "晋升后不能再被旧流覆盖");
        var data = new ByteArrayOutputStream();
        try (var pipe = new ShadowPipe()) {
            pipe.start(data, 65536);
        }
        assertThrows(IOException.class, () -> ShadowPipe.park(new ByteArrayInputStream(data.toByteArray())));
        assertThrows(IOException.class, () -> ShadowPipe.park(new ByteArrayInputStream(new byte[]{97})));
        assertNull(ShadowPipe.park(new ByteArrayInputStream(new byte[]{WorkerWarmup.ACTIVATE})));
    }
}
