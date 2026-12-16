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
    private final UUID session;
    private final Consumer<byte[]> inbound;
    private DatagramSocket pending;
    private String firstAttempt;
    private boolean exhausted;
    private boolean closed;
    private P2PChannel candidate;
    private volatile P2PChannel direct;
    private ScheduledFuture<?> checks;
    private long lastReply;
    private long outstanding;
    private int replies;

    RelayUpgrade(UUID session, Consumer<byte[]> inbound) {
        this.session = session;
        this.inbound = inbound;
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
        lastReply = System.nanoTime();
        checks = ThreadPools.scheduler().scheduleWithFixedDelay(this::check, 0, 500, TimeUnit.MILLISECONDS);
    }

    P2PChannel direct() {
        var path = direct;
        return path != null && path.isOpen() ? path : null;
    }

    /** 可靠流停止推进时立即走中转。即使小心跳能通过，也要重新验证完整数据帧的双向可达性。 */
    synchronized boolean recheck() {
        if (direct == null) return false;
        direct = null;
        replies = 0;
        outstanding = 0;
        lastReply = System.nanoTime();
        LOGGER.info("[P2P-DIAG] event=upgrade_fallback session={} probe={} reason=ack_timeout",
                session, candidate.diagnosticSession());
        return true;
    }

    private void check() {
        P2PChannel path;
        long token;
        boolean full;
        synchronized (this) {
            if (closed) return;
            long now = System.nanoTime();
            path = candidate;
            if (!path.isOpen() || now - lastReply >= TIMEOUT_NANOS) {
                LOGGER.info("[P2P-DIAG] event={} session={} probe={} reason=udp_unavailable",
                        direct == null ? "upgrade_unconfirmed" : "upgrade_fallback", session, path.diagnosticSession());
                close();
                return;
            }
            // 只接受本轮新鲜的加密应答。两次满载验证后改用小心跳，不让空闲游戏持续发送大包。
            token = outstanding = now;
            full = direct == null;
        }
        path.checkPath(token, full);
    }

    private synchronized void onReply(long token) {
        if (closed || outstanding == 0 || token != outstanding) return;
        outstanding = 0;
        lastReply = System.nanoTime();
        if (direct == null && ++replies >= 2) {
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
