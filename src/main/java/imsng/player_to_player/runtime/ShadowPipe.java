package imsng.player_to_player.runtime;

import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * 副端预热阶段的单向状态复制通道。权限和游戏 RPC 仍不可用，除容量、来源和租约外，
 * 只能交付已确认的二进制时间帧。单独使用回环流，避免大快照塞住唯一的进程激活管道。
 * 双向校验用的一次性随机数只经子进程继承的匿名管道分发，不进入参数、磁盘和日志。
 */
final class ShadowPipe implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/shadow");
    private static final int PREPARE = 2;
    private static final int TOKEN_BYTES = 32;
    private volatile ServerSocket listener;
    private volatile Socket channel;
    private DataOutputStream output;
    private DataInputStream input;
    private volatile boolean open, closed;

    record Progress(long sequence, int chunks, long bytes, UUID instance) { }

    /** 本对象只给一个预热进程使用。父进程从不在激活路径等待网络确认。 */
    void start(OutputStream child, long capacity) throws IOException {
        if (capacity <= 0 || capacity > 256L << 20) throw new IOException("备用副本容量无效");
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        listener.setSoTimeout(120_000);
        byte[] fromParent = new byte[TOKEN_BYTES], fromWorker = new byte[TOKEN_BYTES];
        var random = new SecureRandom();
        random.nextBytes(fromParent);
        random.nextBytes(fromWorker);
        var control = new DataOutputStream(child);
        control.writeByte(PREPARE);
        control.writeInt(listener.getLocalPort());
        control.writeLong(capacity);
        control.write(fromParent);
        control.write(fromWorker);
        control.flush();
        ThreadPools.startBlocking("shadow-bind", () -> {
            try (var server = listener) {
                Socket accepted = server.accept();
                channel = accepted;
                if (closed || !accepted.getInetAddress().isLoopbackAddress()) {
                    close();
                    return;
                }
                accepted.setSoTimeout(8000);
                accepted.setTcpNoDelay(true);
                input = new DataInputStream(accepted.getInputStream());
                output = new DataOutputStream(new BufferedOutputStream(accepted.getOutputStream()));
                output.write(fromParent);
                output.flush();
                if (!MessageDigest.isEqual(fromWorker, input.readNBytes(TOKEN_BYTES)))
                    throw new IOException("预热进程未通过身份验证");
                open = true;
            } catch (IOException failure) {
                if (!closed) LOGGER.debug("预热进程未连接，使用本地副本或中心回源", failure);
                close();
            }
        });
    }

    boolean ready() { return open && !closed; }

    /** 只从备用接收线程调用，始终至多一帧在途。关闭不能等待这把锁。 */
    synchronized Progress publish(UUID lease, UUID owner, byte[] wire) throws IOException {
        if (!ready() || wire.length <= 0 || wire.length > TickRelay.LIMIT)
            throw new IOException("副本通道已停止或载荷过长");
        try {
            output.writeLong(lease.getMostSignificantBits());
            output.writeLong(lease.getLeastSignificantBits());
            output.writeLong(owner.getMostSignificantBits());
            output.writeLong(owner.getLeastSignificantBits());
            output.writeInt(wire.length);
            output.write(wire);
            output.flush();
            long seq = input.readLong();
            return seq == 0 ? null : new Progress(seq, input.readInt(), input.readLong(),
                    new UUID(input.readLong(), input.readLong()));
        } catch (IOException lost) {
            close();
            throw lost;
        }
    }

    @Override public void close() {
        closed = true;
        try { if (listener != null) listener.close(); } catch (IOException ignored) { }
        try { if (channel != null) channel.close(); } catch (IOException ignored) { }
    }

    /** 新租约必须从完整基线开始，验证失败不能清掉先前可用的版本。 */
    static final class Store {
        private final long capacity;
        private UUID lease;
        private TickFrame.Mirror mirror;
        private boolean frozen;

        Store(long capacity) { this.capacity = capacity; }

        Progress apply(UUID grant, UUID source, byte[] wire) throws IOException {
            if (frozen) return null;
            var next = grant.equals(lease) ? mirror : new TickFrame.Mirror(capacity);
            if (!next.apply(source, wire)) return null;
            if (next != mirror || next.sequence() % 200 == 0)
                LOGGER.info("[P2P-DIAG] event=shadow_applied group={} sequence={} chunks={} bytes={}",
                        source, next.sequence(), next.size(), next.bytes());
            lease = grant;
            mirror = next;
            return new Progress(next.sequence(), next.size(), next.bytes(), next.instance());
        }

        TickFrame.Mirror freeze() {
            frozen = true;
            return mirror;
        }
    }

    /**
     * 子进程此时仍停在 Fabric 初始化入口。无论数据流是正常关闭、超时还是意外截断，
     * 唯一允许打开正式世界的信号仍是父进程的 ACTIVATE，且后面仍要核验正式会话与环境。
     */
    static TickFrame.Mirror park(InputStream signal) throws IOException {
        var control = new DataInputStream(signal);
        int command = control.read();
        Store saved = null;
        if (command == PREPARE) {
            int port = control.readInt();
            long capacity = control.readLong();
            byte[] fromParent = new byte[TOKEN_BYTES], fromWorker = new byte[TOKEN_BYTES];
            control.readFully(fromParent);
            control.readFully(fromWorker);
            if (port < 1 || port > 65535 || capacity <= 0 || capacity > 256L << 20)
                throw new IOException("预热通道参数无效");
            saved = new Store(capacity);
            try (var channel = new Socket(InetAddress.getLoopbackAddress(), port)) {
                channel.setSoTimeout(8000);
                channel.setTcpNoDelay(true);
                var input = new DataInputStream(channel.getInputStream());
                var output = new DataOutputStream(new BufferedOutputStream(channel.getOutputStream()));
                if (!MessageDigest.isEqual(fromParent, input.readNBytes(TOKEN_BYTES)))
                    throw new IOException("预热通道父进程身份不符");
                output.write(fromWorker);
                output.flush();
                channel.setSoTimeout(0);
                while (true) {
                    var lease = new UUID(input.readLong(), input.readLong());
                    var owner = new UUID(input.readLong(), input.readLong());
                    int size = input.readInt();
                    if (size <= 0 || size > TickRelay.LIMIT) throw new IOException("预热副本长度无效");
                    byte[] wire = new byte[size];
                    input.readFully(wire);
                    var result = saved.apply(lease, owner, wire);
                    output.writeLong(result == null ? 0 : result.sequence());
                    if (result != null) {
                        output.writeInt(result.chunks());
                        output.writeLong(result.bytes());
                        output.writeLong(result.instance().getMostSignificantBits());
                        output.writeLong(result.instance().getLeastSignificantBits());
                    }
                    output.flush();
                }
            } catch (java.io.EOFException finished) {
                // 晋升时先收回副本管道，再验证新环境并给匿名管道发送激活信号。
            } catch (IOException | RuntimeException unsupported) {
                LOGGER.debug("预热副本已停止，保留最后完整状态等待权威核验", unsupported);
            }
            command = control.read();
        }
        if (command != WorkerWarmup.ACTIVATE) throw new IOException("预热已取消，拒绝打开存档");
        return saved == null ? null : saved.freeze();
    }

    /**
     * 晋升后仅参与首次读取。命中与否都等待原始授权请求返回，并在计算池重建时钟。
     * 解码受限、内存副本失效时照常完整回源，旧数据绝不能替代失败的中心请求。
     */
    static CompletableFuture<ControlMessage> request(TickFrame.Mirror saved, ControlMessage request,
            ReplicaCache.Usage usage, Function<ControlMessage, CompletableFuture<ControlMessage>> forward) {
        if (saved == null || request.type() != MessageType.CHUNK_DATA_REQUEST
                || request.json().has("cachedSha256") || !saved.contains(ReplicaCache.keyOf(request.json())))
            return forward.apply(request);
        var copy = ControlMessage.of(request.type(), request.json().deepCopy(), request.binary());
        return CompletableFuture.supplyAsync(() -> {
            try { return offer(saved, copy); }
            catch (IOException | RuntimeException ignored) { return null; }
        }, ThreadPools.compute()).thenCompose(offered -> {
            if (offered == null) return forward.apply(request);
            return forward.apply(copy).thenApplyAsync(reply -> {
                var restored = usage.restore(offered, reply);
                if (restored != reply) {
                    var stats = usage.snapshot();
                    if (stats.hits() == 1 || stats.hits() % 50 == 0)
                        LOGGER.info("[P2P-DIAG] event=shadow_restore sequence={} hits={} clock_hits={} bytes={}",
                                saved.sequence(), stats.hits(), stats.clockHits(), stats.bytes());
                }
                return restored;
            }, ThreadPools.compute());
        });
    }

    /** 只提议摘要。归属、授权、时钟和版本仍由中心确认，绝不能仅凭备用数据直接装载。 */
    static ReplicaCache.Offer offer(TickFrame.Mirror saved, ControlMessage request) throws IOException {
        if (saved == null || request.type() != MessageType.CHUNK_DATA_REQUEST) return null;
        var key = ReplicaCache.keyOf(request.json());
        byte[] payload = saved.chunk(key);
        if (payload == null || payload.length > ReplicaCache.MAX_ENTRY) return null;
        var proposal = new ReplicaCache.Offer(key, payload);
        proposal.propose(request.json());
        return proposal;
    }
}
