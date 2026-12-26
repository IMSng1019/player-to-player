package imsng.player_to_player.p2p;

import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 先打洞成功、后丢失 UDP 映射时的备用路径。只挂在首条已由中心双向确认的直连上。
 * 两条路径仍属于同一个 ReliableChannel，只有一个游戏登录和一套顺序、重传、流量窗口。
 * 中转连接登记在后台完成；正常直连不复制游戏流量。中转端只能看到原会话封装的密文。
 */
final class DirectFallback implements P2PTransport {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/direct-fallback");
    private static final long REPLY_WINDOW = TimeUnit.SECONDS.toNanos(5);
    private final P2PChannel direct;
    private final Supplier<CompletableFuture<P2PTransport>> connect;
    private volatile P2PTransport relay;
    private volatile boolean open = true;
    private volatile boolean relayed;
    private final Consumer<byte[]> relayReply = this::acknowledge;
    private volatile FrameReceiver receiver;
    private ScheduledFuture<?> checks;
    private boolean dialing;
    private long nextDial;
    private long lastRequest;
    private long challenge;
    private int replies;

    DirectFallback(P2PChannel direct, Supplier<CompletableFuture<P2PTransport>> connect) {
        this.direct = direct;
        this.connect = connect;
    }

    /** 要先把本会话交给生命周期管理器，才允许建立备用通道。 */
    void start() {
        synchronized (this) {
            if (!open || checks != null) return;
            direct.onPathReply(this::reply);
            checks = ThreadPools.scheduler().scheduleWithFixedDelay(this::check, 500, 500, TimeUnit.MILLISECONDS);
        }
        check();
    }

    @Override public UUID diagnosticSession() { return direct.diagnosticSession(); }

    @Override public void setReceiver(Consumer<byte[]> listener) {
        setFrameReceiver(listener == null ? null : (data, ignored) -> listener.accept(data));
    }

    @Override public synchronized void setFrameReceiver(FrameReceiver listener) {
        if (!open) return;
        receiver = listener;
        if (listener == null) direct.setReceiver(null);
        else direct.setFrameReceiver(listener);
    }

    private P2PTransport readyRelay() {
        var current = relay;
        return current != null && current.isOpen() ? current : null;
    }

    @Override public boolean isOpen() { return open && (direct.isOpen() || readyRelay() != null); }

    boolean usingRelay() { return open && (relayed || !direct.isOpen()) && readyRelay() != null; }

    @Override public void send(byte[] data) {
        if (!open) return;
        var ready = readyRelay();
        if (ready != null && (relayed || !direct.isOpen())) {
            ready.send(direct.relayFrames().seal(data, !relayed));
        } else {
            direct.send(data);
        }
    }

    /** 仅超时重传会探测备用路径。对端尚未登记时也要照常重发 UDP，不能让空的中转吞掉数据。 */
    @Override public void resendAfterTimeout(byte[] data) {
        if (!open) return;
        var ready = readyRelay();
        if (ready != null) {
            synchronized (this) {
                if (!open) return;
                lastRequest = System.nanoTime();
            }
            ready.send(direct.relayFrames().seal(data, true));
        }
        if (direct.isOpen()) direct.send(data);
    }

    /**
     * 备用路径先补一个缺口，确认直接沿本次入站通道返回。丢一帧或一个 ACK 并不代表映射消失。
     * 若完整尺寸的 UDP 往返还能及时完成，其余业务继续直连；否则整条流转到已认证的备用通道。
     */
    private void receive(P2PTransport current, byte[] envelope) {
        if (!open || current != relay) return;
        var packet = direct.relayFrames().open(envelope);
        if (packet == null) return;
        long verify = 0;
        synchronized (this) {
            if (!open || current != relay) return;
            long now = System.nanoTime();
            if (packet.request() || (lastRequest != 0 && now - lastRequest < REPLY_WINDOW)) {
                lastRequest = 0;
                if (!relayed && challenge == 0) {
                    verify = challenge = now;
                }
            }
        }
        if (verify != 0) checkLoss(current, verify);
        var listener = receiver;
        if (open && listener != null) listener.receive(packet.data(), relayReply);
    }

    /** 只由收到备用帧的可靠层同步回调。读者释放流控时发出的 ACK 仍选择当前主路径。 */
    private void acknowledge(byte[] data) {
        if (!open) return;
        var current = readyRelay();
        if (current != null) current.send(direct.relayFrames().seal(data, false));
        else direct.send(data);
    }

    private void checkLoss(P2PTransport current, long token) {
        // Netty 收包线程只提交任务。重传窗口内的多帧共用一次探测，过期任务不能切换新连接。
        ThreadPools.scheduler().execute(() -> {
            synchronized (this) {
                if (!open || relayed || current != relay || token != challenge) return;
            }
            direct.checkPath(token, true);
            ThreadPools.scheduler().schedule(() -> {
                synchronized (this) {
                    if (!open || relayed || current != readyRelay() || token != challenge) return;
                    challenge = lastRequest = 0;
                    replies = 0;
                    relayed = true;
                    LOGGER.info("[P2P-DIAG] event=direct_fallback session={} reason=udp_timeout", diagnosticSession());
                }
            }, 350, TimeUnit.MILLISECONDS);
        });
    }

    /** 仍走 UDP 探活，不能把中转返回的心跳计入直连恢复。连续两次完整尺寸往返才恢复。 */
    private void check() {
        long token = 0;
        boolean dial = false;
        synchronized (this) {
            if (!open) return;
            long now = System.nanoTime();
            if (readyRelay() == null) {
                relayed = false;
                lastRequest = challenge = 0;
                replies = 0;
                if (!dialing && (nextDial == 0 || now - nextDial >= 0)) {
                    dial = dialing = true;
                    nextDial = now + TimeUnit.SECONDS.toNanos(10);
                }
            } else if (relayed && direct.isOpen()) {
                if (challenge != 0) replies = 0;
                token = challenge = now;
            }
        }
        if (token != 0) direct.checkPath(token, true);
        if (dial) {
            try {
                connect.get().whenComplete(this::registered);
            } catch (RuntimeException failure) {
                registered(null, failure);
            }
        }
    }

    private void registered(P2PTransport candidate, Throwable error) {
        synchronized (this) {
            dialing = false;
            if (open && error == null && candidate != null && candidate.isOpen()) {
                var old = relay;
                candidate.setReceiver(data -> receive(candidate, data));
                relay = candidate;
                if (old != null && old != candidate) old.close();
                LOGGER.info("[P2P-DIAG] event=direct_backup_ready session={}", diagnosticSession());
                return;
            }
        }
        if (candidate != null) candidate.close();
        if (open && error != null) LOGGER.debug("本轮备用路径未就绪: {}", diagnosticSession(), error);
    }

    private synchronized void reply(long token) {
        if (!open || token == 0 || challenge != token) return;
        challenge = 0;
        // 已经确认中断的路径必须连续通过两次检查，单次补发期间只需要排除瞬时丢包。
        if (!relayed || ++replies < 2) return;
        relayed = false;
        lastRequest = 0;
        LOGGER.info("[P2P-DIAG] event=direct_restored session={}", diagnosticSession());
    }

    @Override public void close() {
        P2PTransport old;
        synchronized (this) {
            if (!open) return;
            open = false;
            if (checks != null) checks.cancel(false);
            old = relay;
            relay = null;
            receiver = null;
        }
        direct.onPathReply(null);
        direct.setReceiver(null);
        direct.close();
        if (old != null) old.close();
    }
}
