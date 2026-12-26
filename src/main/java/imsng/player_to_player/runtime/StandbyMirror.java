package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.compute.RuntimeLoad;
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
import java.util.function.Supplier;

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
    // null 表示没有协商严格模式。仅有主端和被选中的本组副端能打开这条只读流。
    private final Supplier<ShadowPipe> parked;
    private volatile ShadowSlot slot = new ShadowSlot();

    /** 每份租约独占一个槽。预热进程可以接收后，父进程即释放本地副本，避免双份常驻。 */
    private static final class ShadowSlot {
        volatile TickFrame.Mirror local;
        volatile ShadowPipe.Progress progress;
        volatile long received;
    }
    private Route cacheOrigin;
    private final long bytesPerSecond;
    private final Dialer dialer;
    private final Predicate<UUID> authorized;
    private volatile Route route;
    private volatile Link current;
    private volatile long renewed;
    private volatile boolean closed;

    StandbyMirror(UUID self, long capacity, long bytesPerSecond, Dialer dialer, Predicate<UUID> authorized) {
        this(self, capacity, bytesPerSecond, dialer, authorized, null);
    }

    StandbyMirror(UUID self, long capacity, long bytesPerSecond, Dialer dialer, Predicate<UUID> authorized,
                  Supplier<ShadowPipe> parked) {
        this.parked = parked;
        this.self = self;
        this.capacity = capacity;
        this.cache = new ReplicaCache(capacity);
        this.bytesPerSecond = Math.max(64 * 1024, bytesPerSecond);
        this.dialer = dialer;
        this.authorized = authorized;
    }

    ReplicaCache cache() { return cache; }
    public int size() { return stats().chunks(); }
    public long bytes() { return stats().bytes(); }
    TickFrame.Mirror localShadow() { return slot.local; }
    public long shadowSequence() {
        var progress = slot.progress;
        return progress == null ? 0 : progress.sequence();
    }

    /** 缓存可保留到晋升后，但只有活跃、同任期且确实有新进度的链路才上报备用帧号。 */
    public synchronized RuntimeLoad.ReplicaPoint reportFor(UUID group) {
        var link = current;
        if (link == null || link.sender || !link.active() || !link.assignment.equals(cacheOrigin)
                || !link.assignment.source().equals(group)) return null;
        var point = slot.progress;
        if (point == null || System.nanoTime() - slot.received > TIMEOUT) return null;
        return new RuntimeLoad.ReplicaPoint(link.assignment.lease(), point.instance(), point.sequence(),
                slot.local == null);
    }

    private ReplicaStats stats() {
        var latest = slot.progress;
        return latest == null ? cache.stats() : new ReplicaStats(latest.chunks(), latest.bytes());
    }

    public record ReplicaStats(int chunks, long bytes) { }

    /**
     * 晋升后旧组副本仍可逐列核对，但不能把它计入下一组的备用进度。
     * 临时断线时保留同一任期的快照，以免主端刚离开就丢失已准备好的候选信息。
     */
    public synchronized ReplicaStats replicaFor(UUID group) {
        if (cacheOrigin == null || !cacheOrigin.source().equals(group)) return new ReplicaStats(0, 0);
        return stats();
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
                slot = new ShadowSlot();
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
    boolean confirmed(ControlMessage request, ControlMessage reply) {
        Link link = current;
        if (link == null || !link.sender || !link.active()) return false;
        if (parked != null) {
            if (TickRelay.acknowledged(request, reply)) {
                link.offer(request);
                return JsonUtil.getBoolean(reply.json(), "committed", false) && link.relay.requestDue();
            }
            return false;
        }
        if (request.type() == MessageType.CHUNK_DATA_REQUEST && reply.type() == MessageType.CHUNK_DATA
                && JsonUtil.getBoolean(reply.json(), "exists", false)) {
            link.offer(reply);
        } else if ((request.type() == MessageType.CHUNK_DATA_UPLOAD || request.type() == MessageType.CHUNK_DATA_BATCH)
                && reply.type() == request.type() && JsonUtil.getBoolean(reply.json(), "written", false)) {
            link.offer(request);
        }
        return false;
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
        slot = new ShadowSlot();
        detach();
        cache.clear();
    }

    private final class Link {
        final Route assignment;
        final boolean sender;
        final ReplicaCache destination;
        final ShadowSlot shadow;
        final TickRelay relay;
        long nextBaseline;
        volatile ReliableChannel channel;
        volatile long lastRead = System.nanoTime();
        final ArrayDeque<ControlMessage> queue = new ArrayDeque<>();
        int queued;
        long nextWrite;
        volatile boolean stopped;

        Link(Route assignment, boolean sender, ReliableChannel channel) {
            this.assignment = assignment;
            this.destination = cache;
            this.shadow = slot;
            this.relay = new TickRelay(assignment.source());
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
                    if (sender) {
                        if (parked != null) ThreadPools.startBlocking("standby-feedback", this::feedback);
                        sendLoop();
                    } else receiveLoop();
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
                lastRead = System.nanoTime();
                if (size == 0) continue;
                if (size < 0 && size >= -TickRelay.PACKED_LIMIT && parked != null) {
                    receiveTick(in, -size);
                    continue;
                }
                if (parked != null || size < 0 || size > ReplicaCache.MAX_ENTRY)
                    throw new IOException("备用区块超出上限或格式不匹配");
                String key = in.readUTF();
                if (key.length() > 512) throw new IOException("备用区块键过长");
                byte[] payload = new byte[size];
                in.readFully(payload);
                if (active()) destination.put(ChunkKey.parse(key), payload);
                // 处理读满最后一帧和退服同时发生的情况。旧缓存对象不会跨控制连接复用。
                if (closed) destination.clear();
            }
        }

        /** 反馈流只接受“请重发基线”。主端继续独立限频，不能通过反馈增加缓存预算或取得写权。 */
        private void feedback() {
            try {
                var input = channel.inputStream();
                while (active() && input.read() == 1) relay.requireBaseline();
            } catch (IOException disconnected) {
                // 管道随租约或握手失效。新一轮控制心跳可重新选取候选。
            } finally {
                stop();
            }
        }

        private void receiveTick(DataInputStream in, int size) throws IOException {
            int original = in.readInt();
            if (original < 1 || original > TickRelay.LIMIT) throw new IOException("备用时间帧声明长度异常");
            byte[] packed = new byte[size];
            // 低速率下一个大基线可能超过保活间隔，每次有实际进展即刷新看门狗。
            for (int offset = 0; offset < size;) {
                int n = Math.min(8192, size - offset);
                in.readFully(packed, offset, n);
                offset += n;
                lastRead = System.nanoTime();
                if (!active()) return;
            }
            byte[] wire = new TickRelay.Packet(original, packed).restore();
            if (!active()) return;
            var pipe = parked.get();
            ShadowPipe.Progress applied = null;
            if (pipe != null && pipe.ready()) {
                // 进程刚开始预热或组刚换任时不会接受无基线的差量。
                synchronized (pipe) {
                    if (!active()) return;
                    applied = pipe.publish(assignment.lease(), assignment.source(), wire);
                }
                if (applied != null) shadow.local = null;
            } else {
                var local = shadow.local;
                if (local == null) local = new TickFrame.Mirror(capacity);
                if (local.apply(assignment.source(), wire)) {
                    shadow.local = local;
                    applied = new ShadowPipe.Progress(local.sequence(), local.size(), local.bytes(), local.instance());
                }
            }
            if (!active()) return;
            if (applied != null) {
                if (shadow.progress == null || applied.sequence() % 200 == 0)
                    LOGGER.info("[P2P-DIAG] event=standby_tick group={} sequence={} chunks={} bytes={} parked={}",
                            assignment.source(), applied.sequence(), applied.chunks(), applied.bytes(), shadow.local == null);
                shadow.received = System.nanoTime();
                shadow.progress = applied;
            } else {
                long now = System.nanoTime();
                if (nextBaseline != 0 && now - nextBaseline < 0) return;
                nextBaseline = now + TimeUnit.SECONDS.toNanos(5);
                var feedback = channel.outputStream();
                feedback.write(1);
                feedback.flush();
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
                } else if (message.type() == MessageType.TICK_COMMIT) {
                    var packet = relay.append(message);
                    if (packet != null && active()) {
                        // 负值区分时间帧与普通区块。先校验长度再分配缓冲。
                        out.writeInt(-packet.bytes().length);
                        out.writeInt(packet.length());
                        sendBytes(out, packet.bytes());
                    }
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
            sendBytes(out, bytes);
        }

        private void sendBytes(DataOutputStream out, byte[] bytes) throws IOException, InterruptedException {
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
