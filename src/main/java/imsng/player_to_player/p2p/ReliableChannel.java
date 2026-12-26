package imsng.player_to_player.p2p;

import imsng.player_to_player.util.DiagnosticThrottle;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 可靠有序字节流（ARQ），运行在 {@link P2PTransport} 之上（Phase 2，DESIGN.md 第 7 节）。
 * <p>
 * 背景：副客户端经 P2P 隧道加入主客户端时，隧道里跑的是 MC 原版游戏协议 ——
 * 它假定 TCP 的字节流语义（可靠、有序、无重复）。而 {@link P2PChannel} 是加密 UDP
 * 数据报（可能丢包/乱序/重复），{@link RelayClient} 虽然底层 TCP 可靠，但为了让上层
 * 对"直连/中转"完全透明，两种传输统一套本层（TCP 路径上本层零重传，只多一份 ACK 开销）。
 *
 * <h2>线上帧格式（P2PTransport 载荷内）</h2>
 * <pre>
 *   byte  type   1=DATA 2=ACK 3=FIN
 *   DATA: int32 seq, byte[] payload（≤ {@value #CHUNK_BYTES} 字节）
 *   FIN : int32 seq（参与排序的流结束标记，无载荷）
 *   ACK : int32 cumAck（接收方下一个期望的 seq，累计确认）
 * </pre>
 * 帧尺寸取 {@value #CHUNK_BYTES}：低于常见路径 MTU（约 1500 减去 IP/UDP/加密开销），
 * 避免 IP 分片放大丢包率。
 *
 * <h2>协议要点</h2>
 * <ul>
 *   <li><b>发送窗口</b> {@value #SEND_WINDOW} 帧：窗口满时 {@link #outputStream()}
 *       的 write 阻塞（对隧道 pump 线程形成天然反压）；</li>
 *   <li><b>重传</b>：连续三个重复 ACK 主动补发一次缺帧，超 RTO 则从最旧缺口分批补发（接收方缓存乱序帧，
 *       累计 ACK 会在补洞后一次性前跳），RTO 指数退避、有进展即复位；</li>
 *   <li><b>接收侧流控</b>：已交付未被读走的字节超过 {@value #MAX_BUFFERED_BYTES}
 *       时暂停交付（也就不推进累计 ACK），发送方自然被窗口限速 ——
 *       消费慢不会导致内存无界增长；</li>
 *   <li><b>结束</b>：FIN 作为带序号的帧可靠传递，对端读尽数据后 read() 返回 -1；</li>
 *   <li><b>所有权</b>：本类接管 transport（设置 receiver、close 时关闭底层）。</li>
 * </ul>
 *
 * <h2>线程模型</h2>
 * OutputStream 假定<b>单写者</b>（隧道 pump 线程）；InputStream 假定单读者。
 * 入站处理在 transport 的接收线程上（契约：不阻塞 —— 本层入站只做 map 操作与
 * 一次 ACK 发送）。重传定时器在 {@link ThreadPools#scheduler()} 上。
 */
public final class ReliableChannel implements AutoCloseable, imsng.player_to_player.group.PresyncChannel {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/reliable");

    /** 单帧载荷上限（避免 UDP 路径 IP 分片；亦远低于 RelayClient 的 60000 上限）。 */
    public static final int CHUNK_BYTES = 1200;
    /** 发送窗口（帧数）：256 × 1.2KB ≈ 300KB 在途，家用 RTT 下带宽足够 MC 协议。 */
    private static final int SEND_WINDOW = 256;
    /** 接收乱序缓存上限（帧数）：大于发送窗口，容忍重传与乱序交织。 */
    private static final int RECV_WINDOW = 512;
    /** 已交付未读走字节的上限（接收侧流控阈值）。 */
    private static final int MAX_BUFFERED_BYTES = 4 * 1024 * 1024;
    /** 重传检查周期（毫秒）。 */
    private static final long RTO_CHECK_MILLIS = 50;
    /** 初始 RTO（毫秒）与上限。 */
    private static final long RTO_INITIAL_MILLIS = 400;
    private static final long RTO_MAX_MILLIS = 4_000;
    /** 即使整窗丢失，一次调度也只补发约 19 KiB，避免瞬间重复发送全部 300 KiB。 */
    private static final int RETRANSMIT_BATCH = 16;
    /** close() 等待对端确认尾部数据（含 FIN）的最长时间（毫秒）。 */
    private static final long CLOSE_LINGER_MILLIS = 3_000;

    private static final byte TYPE_DATA = 1;
    private static final byte TYPE_ACK = 2;
    private static final byte TYPE_FIN = 3;

    private final P2PTransport transport;
    private final String label;
    /** 只在发生重传时累计帧数，不在正常数据/ACK 热路径取时间或逐包写日志。 */
    private final long started = System.nanoTime();
    private final DiagnosticThrottle stalls = new DiagnosticThrottle(30);
    private final AtomicLong fastRetries = new AtomicLong();
    private final AtomicLong timeoutRetries = new AtomicLong();
    private final UUID session;

    // ------------------------------------------------------------ 发送侧状态
    /** 发送侧锁：窗口推进用 wait/notify。 */
    private final Object sendLock = new Object();
    /** 未确认帧：seq → 完整线上帧（重传直接重发）。并发跳表便于取最旧。 */
    private final ConcurrentSkipListMap<Integer, byte[]> unacked = new ConcurrentSkipListMap<>();
    /** 下一个待分配的发送序号（sendLock 内更新）。 */
    private int nextSeq;
    /** 已全部确认的最小未确认序号（= 对端 cumAck 的最大观测值）。 */
    private volatile int sendBase;
    /** 同一个缺口只触发一次快速重传，避免高度乱序或接收端流控时连续放大发包量。 */
    private int duplicateAcks;
    /** 只修复超时时已在途的窗口。上批末尾获累计确认后，下一轮调度才继续。 */
    private int recoveryEnd;
    private int batchEnd;
    /** 最近一次窗口推进/发送时刻与当前 RTO（重传判据）。 */
    private volatile long lastProgressAt = System.currentTimeMillis();
    private volatile long rtoMillis = RTO_INITIAL_MILLIS;
    /** 本端是否已发出 FIN（其后不允许再写）。 */
    private boolean finSent;

    // ------------------------------------------------------------ 接收侧状态
    /** 接收侧锁：保护 expected/乱序缓存/交付队列。 */
    private final Object recvLock = new Object();
    /** 下一个期望的入站序号（= 我方累计 ACK 值）。 */
    private int expectedSeq;
    /** 乱序缓存：seq → 载荷（FIN 以 null 载荷表示）。 */
    private final TreeMap<Integer, byte[]> outOfOrder = new TreeMap<>();
    /** 已按序交付、等待 InputStream 读走的数据段。 */
    private final ArrayDeque<byte[]> delivered = new ArrayDeque<>();
    /** delivered 中的总字节数（流控判据）。 */
    private int deliveredBytes;
    /** 当前读段内的偏移（InputStream 局部游标）。 */
    private int readOffset;
    /** 对端 FIN 已按序到达（读尽 delivered 后 read() 返回 -1）。 */
    private boolean eofReached;

    private final AtomicBoolean open = new AtomicBoolean(true);
    /** 传输层异常死亡时的原因（读写方以 IOException 感知）。 */
    private volatile IOException deathCause;

    private final ScheduledFuture<?> retransmitTask;
    private final ChannelInput input = new ChannelInput();
    private final ChannelOutput output = new ChannelOutput();

    /**
     * @param transport 底层传输（本类接管所有权：设置 receiver、close 时关闭）
     * @param label     日志标签（会话 ID 等）
     */
    public ReliableChannel(P2PTransport transport, String label) {
        this.transport = transport;
        this.label = label;
        this.session = transport.diagnosticSession();
        transport.setFrameReceiver(this::onFrame);
        // 每次调度只处理一小批，不等待确认或休眠。
        this.retransmitTask = ThreadPools.scheduler().scheduleWithFixedDelay(
                this::checkRetransmit, RTO_CHECK_MILLIS, RTO_CHECK_MILLIS, TimeUnit.MILLISECONDS);
        // 只有发起端在建立通道时就已知道事务号，接待端会在隧道头验证后记录该号。
        UUID tx = label != null && (label.startsWith("join:") || label.startsWith("merge:"))
                ? P2PSessions.parseUuid(label.substring(label.indexOf(':') + 1)) : null;
        LOGGER.info("[P2P-DIAG] event=channel_open session={} tx={} transport={}",
                session, tx, transport.getClass().getSimpleName());
    }

    UUID diagnosticSession() { return session; }

    /** 有序可靠输入流（单读者；对端 FIN 且读尽后返回 -1）。 */
    public InputStream inputStream() {
        return input;
    }

    /** 有序可靠输出流（单写者；窗口满时 write 阻塞形成反压）。 */
    public OutputStream outputStream() {
        return output;
    }

    /** 通道是否仍可用（底层死亡或本端 close 后为 false）。 */
    public boolean isOpen() {
        return open.get() && transport.isOpen();
    }

    /** 取消准备/超时用的立即关闭，不在渲染线程或调度线程等待 FIN 确认。 */
    public void abort() {
        abort("abort");
    }

    /** 区分握手超时和正常撤销，原因只能由包内调用点给出固定短码。 */
    void abort(String reason) {
        closeOnError(new IOException("会话已取消或超过准备期限"), reason);
    }

    /**
     * 优雅关闭：发送 FIN 并等待尾部数据确认（至多 {@value #CLOSE_LINGER_MILLIS} ms），
     * 之后关闭底层传输。幂等；任何线程可调。
     */
    @Override
    public void close() {
        if (!open.compareAndSet(true, false)) {
            return;
        }
        int tailRetries = 0;
        try {
            synchronized (sendLock) {
                if (!finSent && transport.isOpen()) {
                    finSent = true;
                    sendFrameLocked(TYPE_FIN, nextSeq++, null, 0, 0);
                }
            }
            // linger：等对端把尾部（含 FIN）全部确认，尽量不丢关闭前的最后数据
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLOSE_LINGER_MILLIS);
            long retransmitAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RTO_INITIAL_MILLIS);
            synchronized (sendLock) {
                while (!unacked.isEmpty() && transport.isOpen()
                        && System.nanoTime() < deadline) {
                    // open 已关闭，普通重传任务不会再工作；在有界 linger 中继续重传
                    // 未确认尾帧/FIN，避免丢一个 FIN 就让远端准备会话等待整个租期。
                    long now = System.nanoTime();
                    if (now >= retransmitAt) {
                        var oldest = unacked.firstEntry();
                        if (oldest != null) {
                            tailRetries++;
                            transport.resendAfterTimeout(oldest.getValue());
                        }
                        retransmitAt = now + TimeUnit.MILLISECONDS.toNanos(RTO_INITIAL_MILLIS);
                    }
                    sendLock.wait(Math.max(1, Math.min(RTO_CHECK_MILLIS,
                            TimeUnit.NANOSECONDS.toMillis(deadline - now))));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            retransmitTask.cancel(false);
            transport.close();
            wakeAll();
            logClosed(unacked.isEmpty() ? "drained" : "unconfirmed", tailRetries);
        }
    }

    /** 底层死亡/致命错误时的关闭：读写方以 IOException 感知。 */
    private void closeOnError(IOException cause, String result) {
        deathCause = cause;
        if (open.compareAndSet(true, false)) {
            retransmitTask.cancel(false);
            transport.close();
            logClosed(result, 0);
        }
        wakeAll();
    }

    /** 只在关闭或测试取样时读取计数，窗口与重传线程继续独立运行。 */
    record RetrySnapshot(long fast, long timeout, int pending) { }

    RetrySnapshot retrySnapshot() {
        return new RetrySnapshot(fastRetries.get(), timeoutRetries.get(), unacked.size());
    }

    private void logClosed(String result, int tailRetries) {
        // 关闭前的 FIN 也占一帧。pending 仅表示未获确认，不能据此断定业务数据丢失。
        RetrySnapshot snapshot = retrySnapshot();
        LOGGER.info("[P2P-DIAG] event=channel_close session={} result={} elapsed_ms={} fast_retries={} "
                        + "timeout_retries={} tail_retries={} pending={}",
                session, result, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                snapshot.fast(), snapshot.timeout(), tailRetries, snapshot.pending());
    }

    /** 唤醒所有等待中的读/写线程。 */
    private void wakeAll() {
        synchronized (sendLock) {
            sendLock.notifyAll();
        }
        synchronized (recvLock) {
            recvLock.notifyAll();
        }
    }

    // ---------------------------------------------------------------- 发送侧

    /**
     * 发送一段数据（sendLock 内调用）：组帧、登记未确认表、发出。
     * type=FIN 时 payload 为 null。
     */
    private void sendFrameLocked(byte type, int seq, byte[] payload, int off, int len) {
        ByteBuffer buf = ByteBuffer.allocate(1 + 4 + (payload != null ? len : 0));
        buf.put(type).putInt(seq);
        if (payload != null) {
            buf.put(payload, off, len);
        }
        byte[] frame = buf.array();
        if (unacked.isEmpty()) lastProgressAt = System.currentTimeMillis();
        unacked.put(seq, frame);
        transport.send(frame);
    }

    /** 写入器：把字节流切成 ≤CHUNK_BYTES 的 DATA 帧，窗口满则阻塞。 */
    private void writeChunk(byte[] data, int off, int len) throws IOException {
        synchronized (sendLock) {
            if (finSent) {
                throw new IOException("通道已发送 FIN，禁止再写: " + label);
            }
            while (open.get() && nextSeq - sendBase >= SEND_WINDOW) {
                try {
                    sendLock.wait(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("写入等待窗口时被中断", e);
                }
            }
            ensureUsable();
            sendFrameLocked(TYPE_DATA, nextSeq++, data, off, len);
        }
    }

    /** 重传检查（scheduler 线程）：无进展时按指数退避试探，恢复后逐批追赶积压。 */
    private void checkRetransmit() {
        // 中转 TCP 被关闭时可能没有任何待确认帧。单靠下一次写入检测断线，
        // 会使只等会话头或游戏下行的线程永久等下去。先在锁外唤醒所有阻塞读写。
        if (open.get() && !transport.isOpen()) {
            closeOnError(new IOException("底层传输已关闭"), "transport_closed");
            return;
        }
        int first, end;
        long timeout = 0;
        synchronized (sendLock) {
            if (!open.get() || unacked.isEmpty()) return;
            long now = System.currentTimeMillis();
            // 后续写入可能不断填满发送窗口。只追到本轮超时前的上界，不把刚发送的
            // 新数据当作积压。确认可能跨过整批（对端已有缓存），从最新缺口继续。
            boolean resume = sendBase >= batchEnd && sendBase < recoveryEnd;
            if (!resume) {
                if (now - lastProgressAt < rtoMillis) return;
                recoveryEnd = nextSeq;
                timeout = rtoMillis;
                rtoMillis = Math.min(rtoMillis * 2, RTO_MAX_MILLIS);
            }
            first = sendBase;
            end = batchEnd = first + Math.min(RETRANSMIT_BATCH, recoveryEnd - first);
            // 先更新计时再交给传输层，避免快速回来的 ACK 被旧的退避值覆盖。
            lastProgressAt = now;
        }
        for (int seq = first; seq < end && open.get(); seq++) {
            byte[] frame = unacked.get(seq);
            if (frame != null) {
                timeoutRetries.incrementAndGet();
                transport.resendAfterTimeout(frame);
            }
        }
        // 单次超时通常只需补包；连续超时才提示。先完成重传并释放窗口锁，再做限频与日志输出。
        if (timeout > RTO_INITIAL_MILLIS) {
            long skipped = stalls.sample();
            if (skipped >= 0) {
                LOGGER.warn("[P2P-DIAG] event=channel_stall session={} first_unacked={} timeout_ms={} transport_open={} suppressed={}",
                        session, first, timeout, transport.isOpen(), skipped);
            }
        }
        LOGGER.debug("通道 {} 补发区间 [{}, {})", label, first, end);
    }

    /** 处理入站 ACK：丢弃已确认帧、推进窗口、唤醒写者。 */
    private void onAck(int cumAck) {
        byte[] retry;
        synchronized (sendLock) {
            // 只能确认本端已经发出的连续前缀，不能让越界 ACK 删除尚未交付的数据。
            if (cumAck < sendBase || cumAck > nextSeq) return;
            if (cumAck > sendBase) {
                unacked.headMap(cumAck).clear();
                sendBase = cumAck;
                duplicateAcks = 0;
                lastProgressAt = System.currentTimeMillis();
                rtoMillis = RTO_INITIAL_MILLIS; // 有进展即复位退避
                sendLock.notifyAll();
                return;
            }
            // 接收端每缓存一帧都会回报当前缺口；不等 400 ms 定时器就能补发。
            // ACK 本身也可能乱序，因此不能每次重复都发；快速重传再丢仍有 RTO 兜底。
            if (sendBase == nextSeq || duplicateAcks >= 3 || ++duplicateAcks < 3) return;
            retry = unacked.get(sendBase);
            lastProgressAt = System.currentTimeMillis();
        }
        if (retry != null) {
            fastRetries.incrementAndGet();
            transport.send(retry);
        }
    }

    // ---------------------------------------------------------------- 接收侧

    /** 入站帧分发（transport 接收线程；契约：不阻塞）。 */
    private void onFrame(byte[] frame, Consumer<byte[]> reply) {
        if (frame.length < 5) {
            return; // 畸形帧（入站不可信）：静默丢弃
        }
        ByteBuffer buf = ByteBuffer.wrap(frame);
        byte type = buf.get();
        int number = buf.getInt();
        switch (type) {
            case TYPE_ACK -> onAck(number);
            case TYPE_DATA -> {
                byte[] payload = new byte[buf.remaining()];
                buf.get(payload);
                onData(number, payload, reply);
            }
            case TYPE_FIN -> onData(number, null, reply);
            default -> {
                // 未知帧类型：容忍（未来扩展）
            }
        }
    }

    /** 处理 DATA/FIN（payload=null 表示 FIN）：入乱序缓存、按序交付、回 ACK。 */
    private void onData(int seq, byte[] payload, Consumer<byte[]> reply) {
        synchronized (recvLock) {
            if (seq >= expectedSeq && seq < expectedSeq + RECV_WINDOW
                    && !outOfOrder.containsKey(seq)) {
                outOfOrder.put(seq, payload);
            }
            drainInOrderLocked();
            // 无论新旧帧都回当前累计 ACK：迟到帧的 ACK 告知对端窗口已前移
            sendAck(expectedSeq, reply);
            recvLock.notifyAll();
        }
    }

    /**
     * 按序交付（recvLock 内）：把 expectedSeq 起连续的帧移入交付队列。
     * 流控：交付将超出 {@value #MAX_BUFFERED_BYTES} 时停手 —— 不交付即不推进
     * 累计 ACK，发送方被窗口自然限速；读者读走数据后会再次调用本方法。
     */
    private void drainInOrderLocked() {
        while (true) {
            if (!outOfOrder.containsKey(expectedSeq)) {
                return;
            }
            byte[] payload = outOfOrder.get(expectedSeq);
            if (payload == null) {
                // FIN 按序到达：流正常结束
                outOfOrder.remove(expectedSeq);
                expectedSeq++;
                eofReached = true;
                continue;
            }
            if (deliveredBytes + payload.length > MAX_BUFFERED_BYTES) {
                return; // 流控：读者太慢，暂停交付（帧留在乱序缓存里）
            }
            outOfOrder.remove(expectedSeq);
            expectedSeq++;
            if (payload.length > 0) {
                delivered.addLast(payload);
                deliveredBytes += payload.length;
            }
        }
    }

    /** 发送累计 ACK（接收线程/读者线程均可）。 */
    private void sendAck(int cumAck, Consumer<byte[]> reply) {
        if (!transport.isOpen()) {
            return;
        }
        try {
            reply.accept(ByteBuffer.allocate(5).put(TYPE_ACK).putInt(cumAck).array());
        } catch (Exception e) {
            LOGGER.debug("通道 {} ACK 发送失败: {}", label, e.toString());
        }
    }

    /** 读写公共前置：通道死亡时抛出根因。 */
    private void ensureUsable() throws IOException {
        if (!open.get()) {
            IOException cause = deathCause;
            throw cause != null
                    ? new IOException("可靠通道已关闭: " + label, cause)
                    : new IOException("可靠通道已关闭: " + label);
        }
        if (!transport.isOpen()) {
            closeOnError(new IOException("底层传输已关闭"), "transport_closed");
            throw new IOException("底层传输已关闭: " + label);
        }
    }

    // ------------------------------------------------------------ 流实现

    /** 输入流：从交付队列取数据；空则阻塞；EOF/死亡分别返回 -1/抛异常。 */
    private final class ChannelInput extends InputStream {

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] out, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            synchronized (recvLock) {
                while (delivered.isEmpty()) {
                    if (eofReached && outOfOrder.isEmpty()) {
                        return -1; // 数据读尽且对端已 FIN
                    }
                    if (!open.get()) {
                        IOException cause = deathCause;
                        if (cause != null) {
                            throw new IOException("可靠通道已关闭", cause);
                        }
                        return -1; // 本端主动关闭：按流结束处理
                    }
                    try {
                        recvLock.wait(1_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("读取被中断", e);
                    }
                }
                byte[] head = delivered.peekFirst();
                int available = head.length - readOffset;
                int n = Math.min(available, len);
                System.arraycopy(head, readOffset, out, off, n);
                readOffset += n;
                if (readOffset == head.length) {
                    delivered.pollFirst();
                    readOffset = 0;
                }
                deliveredBytes -= n;
                // 读者腾出了空间：继续交付被流控挡住的帧，并把最新累计 ACK 告知对端
                int before = expectedSeq;
                drainInOrderLocked();
                if (expectedSeq != before) {
                    sendAck(expectedSeq, transport::send);
                }
                return n;
            }
        }

        @Override
        public int available() {
            synchronized (recvLock) {
                return deliveredBytes;
            }
        }

        @Override
        public void close() {
            ReliableChannel.this.close();
        }
    }

    /** 输出流：切帧发送（单写者）。 */
    private final class ChannelOutput extends OutputStream {

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] data, int off, int len) throws IOException {
            ensureUsable();
            int cursor = off;
            int remaining = len;
            while (remaining > 0) {
                int n = Math.min(remaining, CHUNK_BYTES);
                writeChunk(data, cursor, n);
                cursor += n;
                remaining -= n;
            }
        }

        @Override
        public void close() {
            ReliableChannel.this.close();
        }
    }
}
