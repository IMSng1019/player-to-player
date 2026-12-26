package imsng.player_to_player.p2p;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** 两个真实回环 UDP 端点，共用一对可断开的内存转发口。转发口只持有完整密文。 */
@Timeout(20)
class DirectFallbackTest {
    private static final class Socket extends DatagramSocket {
        volatile int limit = 65535;
        volatile boolean dropOne;

        Socket() throws SocketException { super(0, InetAddress.getLoopbackAddress()); }

        @Override public void send(DatagramPacket packet) throws IOException {
            if (dropOne) { dropOne = false; return; }
            if (packet.getLength() <= limit) super.send(packet);
        }
    }

    private static final class Pipe implements P2PTransport {
        Pipe peer;
        volatile boolean open = true;
        volatile boolean forward = true;
        volatile Consumer<byte[]> receiver;
        final AtomicInteger writes = new AtomicInteger();
        volatile byte[] last;

        @Override public void send(byte[] bytes) {
            last = bytes;
            writes.incrementAndGet();
            if (forward && open && peer.open && peer.receiver != null) peer.receiver.accept(bytes);
        }
        @Override public void setReceiver(Consumer<byte[]> receiver) { this.receiver = receiver; }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }
    }

    private static final class Pair implements AutoCloseable {
        final Socket a = new Socket();
        final Socket b = new Socket();
        final Pipe left = new Pipe(), right = new Pipe();
        final DirectFallback source, target;
        final CompletableFuture<P2PTransport> pending = new CompletableFuture<>();

        Pair(boolean ready) throws Exception {
            String id = UUID.randomUUID().toString();
            var x = SessionCrypto.generateKeyPair();
            var y = SessionCrypto.generateKeyPair();
            var outgoing = new P2PChannel(a, (InetSocketAddress) b.getLocalSocketAddress(),
                    SessionCrypto.establish(x, SessionCrypto.encodePublicKey(y), id, true), id, null);
            var incoming = new P2PChannel(b, (InetSocketAddress) a.getLocalSocketAddress(),
                    SessionCrypto.establish(y, SessionCrypto.encodePublicKey(x), id, false), id, null);
            left.peer = right;
            right.peer = left;
            if (ready) pending.complete(left);
            source = new DirectFallback(outgoing, () -> pending);
            target = new DirectFallback(incoming, () -> CompletableFuture.completedFuture(right));
            outgoing.start();
            incoming.start();
            source.start();
            target.start();
        }

        @Override public void close() {
            source.close();
            target.close();
        }
    }

    @Test
    void oneLostPacketIsRepairedWithoutSwitchingAHealthyDataPath() throws Exception {
        try (var pair = new Pair(true)) {
            var a = new ReliableChannel(pair.source, "stable-sender");
            var b = new ReliableChannel(pair.target, "stable-receiver");
            try {
                pair.a.dropOne = true;
                a.outputStream().write(72);
                assertEquals(72, b.inputStream().read());
                await(() -> a.retrySnapshot().pending() == 0);
                assertTrue(pair.left.writes.get() > 0);
                assertTrue(pair.right.writes.get() > 0, "补包 ACK 应通过同一备用路径返回");
                assertFalse(pair.source.usingRelay() || pair.target.usingRelay());
                TimeUnit.MILLISECONDS.sleep(550);
                assertFalse(pair.source.usingRelay() || pair.target.usingRelay());
                int sent = pair.left.writes.get();
                a.outputStream().write(73);
                assertEquals(73, b.inputStream().read());
                assertEquals(sent, pair.left.writes.get());
            } finally {
                a.abort();
                b.abort();
            }
        }
    }

    @Test
    void directLossKeepsTheSameStreamAndReturnsOnlyAfterFullSizeRoundTrips() throws Exception {
        try (var pair = new Pair(true)) {
            var first = new ReliableChannel(pair.source, "source");
            var second = new ReliableChannel(pair.target, "target");
            try {
                first.outputStream().write(7);
                assertEquals(7, second.inputStream().read());
                assertEquals(0, pair.left.writes.get());
                assertEquals(0, pair.right.writes.get());

                // 仅断开一个方向。可靠流超时后，DATA 和反向 ACK 都要走已认证的备用通道。
                pair.a.limit = 0;
                byte[] data = new byte[32 * 1024];
                new java.util.Random(1234).nextBytes(data);
                first.outputStream().write(data);
                assertArrayEquals(data, second.inputStream().readNBytes(data.length));
                await(() -> pair.source.usingRelay() && pair.target.usingRelay());
                assertTrue(pair.left.writes.get() > 0);
                assertTrue(pair.right.writes.get() > 0);
                pair.a.limit = 256;
                TimeUnit.MILLISECONDS.sleep(1400);
                assertTrue(pair.source.usingRelay() && pair.target.usingRelay(), "只能过小包时不许升回直连");
                second.outputStream().write(19);
                assertEquals(19, first.inputStream().read());

                pair.a.limit = 65535;
                await(() -> !pair.source.usingRelay() && !pair.target.usingRelay());
                int sent = pair.left.writes.get();
                first.outputStream().write(42);
                assertEquals(42, second.inputStream().read());
                assertEquals(sent, pair.left.writes.get());
                assertEquals(pair.source.diagnosticSession(), pair.target.diagnosticSession());
                assertEquals(0, second.inputStream().available(), "乱序或重传不能重复交付");
            } finally {
                first.abort();
                second.abort();
            }
        }
    }

    @Test
    void relaySeesOnlyTheSealedEnvelopeAndClosedUdpCanStillUseTheSession() throws Exception {
        try (var pair = new Pair(true)) {
            var received = new LinkedBlockingQueue<byte[]>();
            pair.target.setReceiver(received::add);
            pair.right.receiver.accept(new byte[]{1, 2, 3});
            assertFalse(pair.target.usingRelay());
            assertTrue(received.isEmpty());
            pair.a.close();
            byte[] max = new byte[P2PChannel.MAX_PAYLOAD_BYTES];
            new java.util.Random(71).nextBytes(max);
            pair.source.send(max);
            assertTrue(pair.source.isOpen());
            assertArrayEquals(max, received.poll(3, TimeUnit.SECONDS));
            assertTrue(pair.left.last.length > max.length);
            assertFalse(Arrays.equals(pair.left.last, max));
            // 接收端在本地完整探测未得到回包后才转移后续业务。
            await(pair.target::usingRelay);
        }
    }

    @Test
    void unavailableReceiverCannotStealAWorkingDirectStream() throws Exception {
        try (var pair = new Pair(true)) {
            pair.left.forward = false;
            var received = new LinkedBlockingQueue<byte[]>();
            pair.target.setReceiver(received::add);
            pair.source.resendAfterTimeout(new byte[]{1, 2});
            assertArrayEquals(new byte[]{1, 2}, received.poll(2, TimeUnit.SECONDS));
            assertFalse(pair.source.usingRelay());
            pair.left.close();
            pair.source.send(new byte[]{3});
            assertArrayEquals(new byte[]{3}, received.poll(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void lateRelayRegistrationCannotResurrectAClosedSession() throws Exception {
        try (var pair = new Pair(false)) {
            var received = new LinkedBlockingQueue<byte[]>();
            pair.target.setReceiver(received::add);
            pair.source.send(new byte[]{8});
            assertArrayEquals(new byte[]{8}, received.poll(2, TimeUnit.SECONDS));
            pair.source.close();
            pair.pending.complete(pair.left);
            assertFalse(pair.left.isOpen());
            assertFalse(pair.source.isOpen());
            assertNull(pair.left.receiver);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) TimeUnit.MILLISECONDS.sleep(10);
        assertTrue(condition.getAsBoolean());
    }
}
