package imsng.player_to_player.p2p;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** 直接控制到达顺序和缺口，不依赖真实时钟或随机丢包概率。 */
class WeakNetworkTest {
    @Test
    void droppedSharedTransportWakesBlockedReaderEvenWithoutNewWrites() throws Exception {
        var open = new java.util.concurrent.atomic.AtomicBoolean(true);
        var wire = new Wire() {
            @Override public boolean isOpen() { return open.get(); }
        };
        var channel = new ReliableChannel(wire, "transport-lost");
        try {
            var reader = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return channel.inputStream().read();
                } catch (java.io.IOException closed) {
                    return -2;
                }
            });
            open.set(false);
            assertEquals(-2, reader.get(3, TimeUnit.SECONDS));
        } finally {
            channel.abort();
        }
    }

    private record Keys(SessionCrypto send, SessionCrypto receive) {
        static Keys create() throws GeneralSecurityException {
            var a = SessionCrypto.generateKeyPair();
            var b = SessionCrypto.generateKeyPair();
            return new Keys(SessionCrypto.establish(a, SessionCrypto.encodePublicKey(b), "weak", true),
                    SessionCrypto.establish(b, SessionCrypto.encodePublicKey(a), "weak", false));
        }
    }

    @Test
    void aLateAuthenticatedPacketIsAcceptedExactlyOnce() throws Exception {
        Keys pair = Keys.create();
        byte[] delayed = pair.send.encrypt(new byte[]{1});
        byte[] ahead = pair.send.encrypt(new byte[]{2});
        assertArrayEquals(new byte[]{2}, pair.receive.decrypt(ahead));
        assertArrayEquals(new byte[]{1}, pair.receive.decrypt(delayed));
        assertThrows(GeneralSecurityException.class, () -> pair.receive.decrypt(delayed));
        assertThrows(GeneralSecurityException.class, () -> pair.receive.decrypt(ahead));
    }

    @Test
    void unauthenticatedHeaderCannotDisplaceLivePackets() throws Exception {
        Keys pair = Keys.create();
        byte[] real = pair.send.encrypt(new byte[]{1});
        byte[] corrupt = real.clone();
        ByteBuffer.wrap(corrupt).putLong(Long.MAX_VALUE);
        assertThrows(GeneralSecurityException.class, () -> pair.receive.decrypt(corrupt));
        assertArrayEquals(new byte[]{1}, pair.receive.decrypt(real));
    }

    @Test
    void packetsOutsideReplayWindowStayRejectedEvenAfterSlotReuse() throws Exception {
        Keys pair = Keys.create();
        byte[] expired = pair.send.encrypt(new byte[]{1});
        byte[] late = pair.send.encrypt(new byte[]{2});
        for (int seq = 3; seq <= 1025; seq++) {
            pair.receive.decrypt(pair.send.encrypt(new byte[]{3}));
        }
        assertThrows(GeneralSecurityException.class, () -> pair.receive.decrypt(expired));
        assertArrayEquals(new byte[]{2}, pair.receive.decrypt(late));
        assertThrows(GeneralSecurityException.class, () -> pair.receive.decrypt(late));
    }

    /** 模拟接收端仍在等待缺口，后续帧抵达时持续回相同的累计 ACK。 */
    @Test
    void duplicateAcksRepairOneGapOnceAndInvalidAcksCannotErasePendingData() throws Exception {
        Wire wire = new Wire();
        ReliableChannel channel = new ReliableChannel(wire, "gap");
        try {
            channel.outputStream().write(new byte[ReliableChannel.CHUNK_BYTES * 6]);
            wire.ack(7); // 超出已发送范围的 ACK 不能清掉可靠重传表。
            for (int i = 0; i < 10; i++) wire.ack(0);
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 0), wire.sequences);
            wire.ack(2);
            for (int i = 0; i < 3; i++) wire.ack(2);
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 0, 2), wire.sequences);
            // 诊断计数按实际补发帧数统计，同一缺口的重复 ACK 不应放大该数字。
            assertEquals(new ReliableChannel.RetrySnapshot(2, 0, 4), channel.retrySnapshot());
            wire.ack(6);
            assertEquals(new ReliableChannel.RetrySnapshot(2, 0, 0), channel.retrySnapshot());
        } finally {
            channel.abort();
        }
    }

    /**
     * 原包整窗消失，首次补发也全部丢失，第二次重试才恢复链路。旧逻辑每 400ms
     * 只补一个缺口，256 帧要等一百多秒，原版游戏连接会先超时。这里直接在内存中
     * 把两条真实可靠通道对接，故意让 ACK 在发送返回前到达，检验退避不会覆盖新进展。
     */
    @Test
    void burstLossBacksOffThenRecoversTheWholeWindow() throws Exception {
        byte[] payload = new byte[256 * ReliableChannel.CHUNK_BYTES];
        new Random(42).nextBytes(payload);
        Wire backward = new Wire();
        CountDownLatch recovered = new CountDownLatch(1);
        class Outage extends Wire {
            int rounds;
            int droppedRetries;
            long firstRetry;
            long delay;

            @Override public void send(byte[] frame) {
                int seq = ByteBuffer.wrap(frame).getInt(1);
                if (seq == 0) {
                    rounds++;
                    if (rounds == 2) firstRetry = System.nanoTime();
                    if (rounds == 3) delay = System.nanoTime() - firstRetry;
                }
                if (rounds == 2) droppedRetries++;
                if (rounds < 3) return;
                backward.receiver.accept(frame);
                if (seq == 255) recovered.countDown();
            }
        }
        Outage forward = new Outage();
        backward.outbound = forward;
        ReliableChannel receiver = new ReliableChannel(backward, "burst-recv");
        ReliableChannel sender = new ReliableChannel(forward, "burst-send");
        try {
            sender.outputStream().write(payload);
            assertTrue(recovered.await(5, TimeUnit.SECONDS),
                    "整窗断流恢复超时，只交付了 " + receiver.inputStream().available() + " 字节");
            assertTrue(forward.droppedRetries > 0 && forward.droppedRetries <= 16);
            assertEquals(new ReliableChannel.RetrySnapshot(0, 256 + forward.droppedRetries, 0),
                    sender.retrySnapshot(), "整窗恢复及首次被丢弃的一批均应计入超时补发");
            assertTrue(forward.delay >= TimeUnit.MILLISECONDS.toNanos(700), "未确认期间必须保持退避");
            assertEquals(payload.length, receiver.inputStream().available());
            assertArrayEquals(payload, receiver.inputStream().readNBytes(payload.length));
        } finally {
            sender.abort();
            receiver.abort();
        }
    }

    private static class Wire implements P2PTransport {
        final List<Integer> sequences = new ArrayList<>();
        Consumer<byte[]> receiver;
        Wire outbound;
        public void send(byte[] frame) {
            if (outbound != null) outbound.receiver.accept(frame);
            else sequences.add(ByteBuffer.wrap(frame).getInt(1));
        }
        public void setReceiver(Consumer<byte[]> receiver) { this.receiver = receiver; }
        public boolean isOpen() { return true; }
        public void close() { }
        void ack(int next) { receiver.accept(ByteBuffer.allocate(5).put((byte) 2).putInt(next).array()); }
    }
}
