package imsng.player_to_player.p2p;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** 走真实 UDP、X25519 和 GCM。只在本机 socket 出站处模拟单向丢包和路径尺寸限制。 */
class RelayUpgradeTest {
    private static final class LimitedSocket extends DatagramSocket {
        volatile int maxBytes = 65535;

        LimitedSocket() throws SocketException {
            super(0, InetAddress.getLoopbackAddress());
        }

        @Override
        public void send(DatagramPacket packet) throws IOException {
            if (packet.getLength() <= maxBytes) super.send(packet);
        }
    }

    @Test
    void onlyTwoFreshFullSizedRoundTripsCanPromoteAndOneWayBlackoutFallsBack() throws Exception {
        checkRoute(false);
    }

    @Test
    void tinyControlPacketsAloneCannotPromoteThePath() throws Exception {
        checkRoute(true);
    }

    private static void checkRoute(boolean smallOnly) throws Exception {
        String id = UUID.randomUUID().toString();
        UUID parent = UUID.randomUUID();
        var received = new LinkedBlockingQueue<byte[]>();
        var offset = new java.util.concurrent.atomic.AtomicLong();
        java.util.function.LongSupplier clock = () -> System.nanoTime() + offset.get();
        try (var a = new LimitedSocket(); var b = new LimitedSocket();
             var first = new RelayUpgrade(parent, received::add, clock, () -> { });
             var second = new RelayUpgrade(parent, received::add, clock, () -> { })) {
            var left = SessionCrypto.generateKeyPair();
            var right = SessionCrypto.generateKeyPair();
            var outgoing = new P2PChannel(a, (InetSocketAddress) b.getLocalSocketAddress(),
                    SessionCrypto.establish(left, SessionCrypto.encodePublicKey(right), id, true), id, null);
            var incoming = new P2PChannel(b, (InetSocketAddress) a.getLocalSocketAddress(),
                    SessionCrypto.establish(right, SessionCrypto.encodePublicKey(left), id, false), id, null);
            assertTrue(first.reserve(id, a));
            assertTrue(second.reserve(id, b));
            if (smallOnly) a.maxBytes = 256;
            outgoing.start();
            incoming.start();
            first.attach(a, outgoing);
            second.attach(b, incoming);
            assertNull(first.direct());
            assertNull(second.direct());
            if (!smallOnly) {
                await(() -> first.direct() != null && second.direct() != null);
                assertSame(outgoing, first.direct());
                assertSame(incoming, second.direct());
                first.retrySent();
                first.verifyLoss(false);
                second.verifyLoss(true);
                assertSame(outgoing, first.direct(), "单次补帧不立即切换主路径");
                TimeUnit.MILLISECONDS.sleep(500);
                assertSame(outgoing, first.direct());
                assertSame(incoming, second.direct());
                first.direct().send(new byte[]{3, 2, 1});
                assertArrayEquals(new byte[]{3, 2, 1}, received.poll(2, TimeUnit.SECONDS));
                assertTrue(first.recheck(), "数据超时应立即恢复中转发送");
                assertNull(first.direct());
                assertFalse(first.recheck(), "同一批剩余超时帧无需重置验证进度");
                await(() -> first.direct() != null);
                a.maxBytes = 0; // 仅阻断 A → B，B 的单向心跳不能使任一端继续选用直连。
                await(() -> first.direct() == null && second.direct() == null);
                assertFalse(a.isClosed() || b.isClosed(), "验证过的映射仍应有恢复机会");
                // 模拟长于旧版两秒截止的中断。只能放行小包时不得复用旧握手。
                offset.addAndGet(TimeUnit.SECONDS.toNanos(12));
                a.maxBytes = 256;
                TimeUnit.MILLISECONDS.sleep(1100);
                assertNull(first.direct());
                assertNull(second.direct());
                a.maxBytes = 65535;
                await(() -> first.direct() != null && second.direct() != null);
                assertSame(outgoing, first.direct());
                assertSame(incoming, second.direct());
                first.direct().send(new byte[]{10, 9});
                assertArrayEquals(new byte[]{10, 9}, received.poll(2, TimeUnit.SECONDS));
                // 新一轮中断超过宽限期，两端仍须关闭接收线程和 UDP 端口。
                a.maxBytes = 0;
                assertTrue(first.recheck());
                assertTrue(second.recheck());
                offset.addAndGet(TimeUnit.SECONDS.toNanos(91));
            }
            await(() -> a.isClosed() && b.isClosed());
            assertNull(first.direct());
            assertNull(second.direct());
            assertTrue(received.isEmpty(), "升级探测包不得混进原接收回调");
        }
    }

    @Test
    void noParentSaltReuseParallelProbeOrResurrectionAfterClose() throws Exception {
        UUID session = UUID.randomUUID();
        String attempt = UUID.randomUUID().toString();
        try (var upgrade = new RelayUpgrade(session, data -> fail());
             var a = new LimitedSocket(); var b = new LimitedSocket(); var c = new LimitedSocket()) {
            assertFalse(upgrade.reserve(session.toString(), a));
            assertTrue(upgrade.reserve(attempt, a));
            assertFalse(upgrade.reserve(UUID.randomUUID().toString(), b));
            a.close();
            assertFalse(upgrade.reserve(attempt, b));
            assertTrue(upgrade.reserve(UUID.randomUUID().toString(), b));
            upgrade.close();
            assertTrue(b.isClosed());
            assertFalse(upgrade.reserve(UUID.randomUUID().toString(), c));
        }
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(done.getAsBoolean());
    }
}
