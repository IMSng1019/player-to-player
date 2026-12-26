package imsng.player_to_player.p2p;

import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 归一个中转会话独占的备用 UDP 路径。原会话一直接收中转帧，换路期间的在途帧和乱序
 * 仍由同一个 ReliableChannel 处理。这里既不创建第二条可靠流，也不重复触发业务监听器。
 * <p>
 * 预留端口、接管通道、探活及关闭串行化。发送热路径只读已验证的 volatile 引用。
 * 锁内不回调业务、不等待网络收包，也不反向获取 P2PSessions 的锁。
 */
final class RelayUpgrade implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/relay-upgrade");
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long RECOVERY_NANOS = TimeUnit.SECONDS.toNanos(90);
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(2);
    private final LongSupplier clock;
    private final Runnable maintainRelay;
    private final UUID session;
    private final Consumer<byte[]> inbound;
    private DatagramSocket pending;
    private String firstAttempt;
    private boolean exhausted;
    private boolean closed;
    private P2PChannel candidate;
    private volatile P2PChannel direct;
    private ScheduledFuture<?> checks;
    private long started;
    private long lastReply;
    private long outstanding;
    private int replies;
    private long recoveryStarted;
    private long nextProbe;
    private long lastRetry;
    private boolean verifyingLoss;

    RelayUpgrade(UUID session, Consumer<byte[]> inbound) {
        this(session, inbound, System::nanoTime, () -> { });
    }

    RelayUpgrade(UUID session, Consumer<byte[]> inbound, LongSupplier clock, Runnable maintainRelay) {
        this.session = session;
        this.inbound = inbound;
        this.clock = clock;
        this.maintainRelay = maintainRelay;
    }

    /** 即使中心重复下发，也只允许两次互不重叠的探测。严禁重用父会话的密钥派生盐。 */
    synchronized boolean reserve(String id, DatagramSocket socket) {
        if (closed || exhausted || candidate != null || (pending != null && !pending.isClosed())
                || session == null || session.equals(P2PSessions.parseUuid(id)) || id.equals(firstAttempt)) return false;
        if (firstAttempt == null) firstAttempt = id;
        else exhausted = true;
        pending = socket;
        return true;
    }

    /** 两端握手已获中心确认。先装接收回调，再开始验证，避免对端先完成换路时丢第一批数据。 */
    synchronized void attach(DatagramSocket socket, P2PChannel channel) {
        if (closed || pending != socket || socket.isClosed() || candidate != null) {
            channel.close();
            return;
        }
        pending = null;
        candidate = channel;
        channel.setReceiver(inbound);
        channel.onPathReply(this::onReply);
        started = lastReply = clock.getAsLong();
        checks = ThreadPools.scheduler().scheduleWithFixedDelay(this::check, 0, 500, TimeUnit.MILLISECONDS);
    }

    P2PChannel direct() {
        var path = direct;
        return path != null && path.isOpen() ? path : null;
    }

    /** 已确认不通时立即回到原中转。保留用过的 UDP 端口重新探活，不新建通道或换密钥。 */
    synchronized boolean recheck() {
        if (direct == null) return false;
        direct = null;
        replies = 0;
        outstanding = lastRetry = nextProbe = 0;
        verifyingLoss = false;
        recoveryStarted = clock.getAsLong();
        LOGGER.info("[P2P-DIAG] event=upgrade_fallback session={} probe={} reason=udp_unavailable",
                session, candidate.diagnosticSession());
        return true;
    }

    synchronized void retrySent() {
        if (direct != null) lastRetry = clock.getAsLong();
    }

    /** 由已认证的中转补包或其应答触发。普通乱序和单个 ACK 丢失不应让整条流反复换路。 */
    void verifyLoss(boolean request) {
        long token;
        P2PChannel path;
        synchronized (this) {
            if (closed || direct == null || verifyingLoss) return;
            long now = clock.getAsLong();
            if (!request && (lastRetry == 0 || now - lastRetry >= TimeUnit.SECONDS.toNanos(5))) return;
            lastRetry = 0;
            path = direct;
            verifyingLoss = true;
            token = outstanding = now;
        }
        ThreadPools.scheduler().execute(() -> {
            synchronized (this) {
                if (closed || !verifyingLoss || path != direct || token != outstanding) return;
            }
            path.checkPath(token, true);
            ThreadPools.scheduler().schedule(() -> {
                synchronized (this) {
                    if (verifyingLoss && path == direct && token == outstanding) recheck();
                }
            }, 350, TimeUnit.MILLISECONDS);
        });
    }

    private void check() {
        P2PChannel path;
        long token;
        boolean full;
        synchronized (this) {
            if (closed) return;
            long now = clock.getAsLong();
            path = candidate;
            boolean unverified = direct == null && recoveryStarted == 0;
            if (!path.isOpen() || (unverified && now - started >= TIMEOUT_NANOS)
                    || (recoveryStarted != 0 && now - recoveryStarted >= RECOVERY_NANOS)) {
                LOGGER.info("[P2P-DIAG] event={} session={} probe={} reason=udp_unavailable",
                        unverified ? "upgrade_unconfirmed" : "upgrade_expired", session, path.diagnosticSession());
                close();
                return;
            }
            if (verifyingLoss) return;
            if (direct != null && now - lastReply >= TIMEOUT_NANOS) recheck();
            if (nextProbe != 0 && now - nextProbe < 0) return;
            if (outstanding != 0) replies = 0;
            // 首两秒仍按 500 ms 探活。长时间中断后退避，仅使用已经验证过的原地址。
            if (recoveryStarted != 0 && now - recoveryStarted >= TIMEOUT_NANOS) nextProbe = now + RETRY_NANOS;
            // 只接受本轮新鲜的加密应答。两次满载验证后改用小心跳，不让空闲游戏持续发送大包。
            token = outstanding = now;
            full = direct == null;
        }
        path.checkPath(token, full);
        // 不能在升级锁内触碰全局会话表。只有仍在使用直连的连接才需要修复中转登记。
        if (!full) maintainRelay.run();
    }

    private synchronized void onReply(long token) {
        if (closed || outstanding == 0 || token != outstanding) return;
        outstanding = nextProbe = 0;
        verifyingLoss = false;
        lastReply = clock.getAsLong();
        if (direct == null && ++replies >= 2) {
            recoveryStarted = 0;
            direct = candidate;
            LOGGER.info("[P2P-DIAG] event=upgrade_direct session={} probe={} family={}", session,
                    direct.diagnosticSession(), direct.peer().getAddress() instanceof Inet6Address ? "IPv6" : "IPv4");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        direct = null;
        if (checks != null) checks.cancel(false);
        if (pending != null) pending.close();
        if (candidate != null) candidate.close();
        candidate = null;
        pending = null;
    }
}
