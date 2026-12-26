package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.p2p.ReliableChannel;
import imsng.player_to_player.p2p.TcpTunnel;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * 单条控制会话的一主一备预取。副端主动拨号，沿用已选路的 P2P 可靠流。
 * 不参与 Tick、退出提交或写权裁决。拥塞时可以跳过旧预取数据，不允许阻塞权威上传。
 */
public final class StandbyMirror implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/standby");
    private static final int MAX_QUEUE_BYTES = 8 << 20;
    private static final int MAX_QUEUED = 64;
    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(20);

    @FunctionalInterface
    interface Dialer { ReliableChannel connect(UUID target) throws Exception; }
    private record Route(UUID source, UUID backup, UUID lease) { }

    private final UUID self;
    private final long capacity;
    private volatile ReplicaCache cache;
    private Route cacheOrigin;
    private final long bytesPerSecond;
    private final Dialer dialer;
    private final Predicate<UUID> authorized;
    private volatile Route route;
    private volatile Link current;
    private volatile long renewed;
    private volatile boolean closed;

    StandbyMirror(UUID self, long capacity, long bytesPerSecond, Dialer dialer, Predicate<UUID> authorized) {
        this.self = self;
        this.capacity = capacity;
        this.cache = new ReplicaCache(capacity);
        this.bytesPerSecond = Math.max(64 * 1024, bytesPerSecond);
        this.dialer = dialer;
        this.authorized = authorized;
    }

    ReplicaCache cache() { return cache; }
    public int size() { return cache.size(); }
    public long bytes() { return cache.bytes(); }

    public record ReplicaStats(int chunks, long bytes) { }

    /**
     * 晋升后旧组副本仍可逐列核对，但不能把它计入下一组的备用进度。
     * 临时断线时保留同一任期的快照，以免主端刚离开就丢失已准备好的候选信息。
     */
    public synchronized ReplicaStats replicaFor(UUID group) {
        if (cacheOrigin == null || !cacheOrigin.source().equals(group)) return new ReplicaStats(0, 0);
        return cache.stats();
    }

    boolean sending() {
        Link link = current;
        return link != null && link.sender && link.active();
    }

    /** 新任期必须换会话。旧缓存可以留给同一控制会话晋升后比对，但未完成的旧流必须立刻断开。 */
    public synchronized void plan(UUID group, boolean secondary, JsonObject json) {
        if (closed) return;
        Route next = null;
        if (json != null && group != null) {
            try {
                UUID source = UUID.fromString(JsonUtil.getString(json, "source", ""));
                UUID backup = UUID.fromString(JsonUtil.getString(json, "backup", ""));
                UUID lease = UUID.fromString(JsonUtil.getString(json, "lease", ""));
                if (group.equals(source) && !source.equals(backup) && self.equals(secondary ? backup : source))
                    next = new Route(source, backup, lease);
            } catch (IllegalArgumentException ignored) { }
        }
        if (!java.util.Objects.equals(next, route)) {
            detach();
            route = next;
            if (secondary && next != null && !next.equals(cacheOrigin)) {
                // 换任后另建缓存，让旧通道读到一半的帧仍只可能触及旧对象。
                cacheOrigin = next;
                cache = new ReplicaCache(capacity);
            }
        }
        renewed = System.nanoTime();
        if (current == null && route != null && secondary) {
            Link link = current = new Link(route, false, null);
            ThreadPools.startBlocking("standby-receive", () -> link.run(() -> { }));
        }
    }

    /** 主端只认传输绑定的对端、中心许可和本组当前权限表，不使用对端自报的成员身份。 */
    public synchronized boolean accept(UUID peer, JsonObject header, ReliableChannel channel, Runnable release) {
        if (closed || route == null || current != null || !route.source().equals(self)
                || !route.backup().equals(peer) || !authorized.test(peer)
                || !route.lease().toString().equals(JsonUtil.getString(header, "lease", ""))
                || System.nanoTime() - renewed > TIMEOUT) return false;
        Link link = current = new Link(route, true, channel);
        ThreadPools.startBlocking("standby-send", () -> link.run(release));
        return true;
    }

    /** 来自父进程的权威应答回调。仅转交无需修改的区块载荷，解批、发送都不在 Netty 线程执行。 */
    void confirmed(ControlMessage request, ControlMessage reply) {
        Link link = current;
        if (link == null || !link.sender) return;
        if (request.type() == MessageType.CHUNK_DATA_REQUEST && reply.type() == MessageType.CHUNK_DATA
                && JsonUtil.getBoolean(reply.json(), "exists", false)) {
            link.offer(reply);
        } else if ((request.type() == MessageType.CHUNK_DATA_UPLOAD || request.type() == MessageType.CHUNK_DATA_BATCH)
                && reply.type() == request.type() && JsonUtil.getBoolean(reply.json(), "written", false)) {
            link.offer(request);
        }
    }

    private void detach() {
        Link old = current;
        current = null;
        if (old != null) old.stop();
    }

    @Override public synchronized void close() {
        closed = true;
        route = null;
        cacheOrigin = null;
        detach();
        cache.clear();
    }

    private final class Link {
        final Route assignment;
        final boolean sender;
        final ReplicaCache destination;
        volatile ReliableChannel channel;
        volatile long lastRead = System.nanoTime();
        final ArrayDeque<ControlMessage> queue = new ArrayDeque<>();
        int queued;
        long nextWrite;
        volatile boolean stopped;

        Link(Route assignment, boolean sender, ReliableChannel channel) {
            this.assignment = assignment;
            this.destination = cache;
            this.sender = sender;
            this.channel = channel;
        }

        boolean active() {
            return !closed && !stopped && current == this && System.nanoTime() - renewed <= TIMEOUT
                    && authorized.test(sender ? assignment.backup() : assignment.source());
        }

        void stop() {
            stopped = true;
            ReliableChannel connection = channel;
            if (connection != null) connection.abort();
            synchronized (queue) { queue.notifyAll(); }
        }

        void offer(ControlMessage message) {
            int bytes = message.binary().length;
            if (bytes == 0 || bytes > MAX_QUEUE_BYTES || stopped) return;
            synchronized (queue) {
                while (!queue.isEmpty() && (queue.size() >= MAX_QUEUED || queued + bytes > MAX_QUEUE_BYTES))
                    queued -= queue.removeFirst().binary().length;
                queue.addLast(message);
                queued += bytes;
                queue.notifyAll();
            }
        }

        void run(Runnable release) {
            try {
                if (!active()) return;
                if (!sender) channel = dialer.connect(assignment.source());
                if (!active()) return;
                lastRead = System.nanoTime();
                var watcher = ThreadPools.scheduler().scheduleWithFixedDelay(() -> {
                    if (!active() || !channel.isOpen() || (!sender && System.nanoTime() - lastRead > TIMEOUT)) stop();
                }, 1, 1, TimeUnit.SECONDS);
                try {
                    if (sender) sendLoop();
                    else receiveLoop();
                } finally {
                    watcher.cancel(false);
                }
            } catch (Exception error) {
                if (active()) LOGGER.debug("备用副本通道已中断，等待下一次中心确认", error);
            } finally {
                stop();
                synchronized (StandbyMirror.this) {
                    if (current == this) current = null;
                }
                release.run();
            }
        }

        private void receiveLoop() throws IOException {
            JsonObject header = new JsonObject();
            header.addProperty("op", "standby");
            header.addProperty("lease", assignment.lease().toString());
            TcpTunnel.writeHeader(channel, header.toString());
            DataInputStream in = new DataInputStream(channel.inputStream());
            while (active()) {
                int size = in.readInt();
                if (size < 0 || size > ReplicaCache.MAX_ENTRY) throw new IOException("备用区块超出上限");
                lastRead = System.nanoTime();
                if (size == 0) continue;
                String key = in.readUTF();
                if (key.length() > 512) throw new IOException("备用区块键过长");
                byte[] payload = new byte[size];
                in.readFully(payload);
                if (active()) destination.put(ChunkKey.parse(key), payload);
                // 处理读满最后一帧和退服同时发生的情况。旧缓存对象不会跨控制连接复用。
                if (closed) destination.clear();
            }
        }

        private void sendLoop() throws IOException, InterruptedException {
            DataOutputStream out = new DataOutputStream(channel.outputStream());
            while (active() && channel.isOpen()) {
                ControlMessage message;
                synchronized (queue) {
                    if (queue.isEmpty() && !stopped) queue.wait(2000);
                    message = queue.pollFirst();
                    if (message != null) queued -= message.binary().length;
                }
                if (message == null) {
                    if (!active()) return;
                    out.writeInt(0);
                    out.flush();
                } else if (message.type() == MessageType.CHUNK_DATA_BATCH) {
                    for (var delta : ChunkDeltaBatch.decode(message.binary()).deltas())
                        send(out, delta.key(), delta.payload());
                } else send(out, ReplicaCache.keyOf(message.json()), message.binary());
            }
        }

        private void send(DataOutputStream out, ChunkKey key, byte[] bytes) throws IOException, InterruptedException {
            if (bytes.length == 0 || bytes.length > ReplicaCache.MAX_ENTRY || !active()) return;
            out.writeInt(bytes.length);
            out.writeUTF(key.asString());
            // 以 8 KiB 为单位平滑限速。只阻塞本条预取流，保留游戏和交接链路的发送机会。
            for (int offset = 0; offset < bytes.length;) {
                int n = Math.min(8192, bytes.length - offset);
                long delay = nextWrite - System.nanoTime();
                if (nextWrite != 0 && delay > 0) TimeUnit.NANOSECONDS.sleep(delay);
                if (!active()) throw new IOException("预取许可已过期");
                nextWrite = System.nanoTime() + n * 1_000_000_000L / bytesPerSecond;
                out.write(bytes, offset, n);
                offset += n;
            }
            out.flush();
        }
    }
}
