package imsng.player_to_player.netproto;

import com.google.gson.JsonObject;
import imsng.player_to_player.util.DiagnosticThrottle;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * {@link ControlConnection} 的 Netty 实现（一条 TCP 控制连接）。
 * <p>
 * 本类同时充当管线末端的入站处理器（{@link SimpleChannelInboundHandler}）：
 * 每条连接一个实例，由 {@link ControlServer}（将来也可由客户端侧连接器）在
 * initChannel 时挂到管线尾部。职责：
 * <ul>
 *   <li>心跳：写空闲 {@link Protocol#HEARTBEAT_INTERVAL_SECONDS} 秒发 PING，
 *       读空闲时主动探测，连续多个周期无响应才断开；
 *       收到 PING 自动应答 PONG（携带 _rid 原样回带）；</li>
 *   <li>请求-响应：{@link #request} 自动填写自增 {@code _rid} 并登记 pending 表，
 *       入站帧若命中 pending 表则完成对应 future（不再走处理器分发）；
 *       超时由 {@link ThreadPools#scheduler()} 兜底以 TimeoutException 完成；</li>
 *   <li>分发：其余帧按 {@link MessageType} 查处理器表路由；无处理器且带 _rid 时
 *       应答 ERROR（让对端 request() 快速失败而非傻等超时）。</li>
 * </ul>
 * 线程模型：入站回调全部在本连接的 Netty 事件循环上执行；send/request 任意线程可调
 * （Netty 出站自带线程安全）。
 */
final class NettyControlConnection extends SimpleChannelInboundHandler<ControlMessage>
        implements ControlConnection {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/netproto");

    // rid 只在一条连接内唯一。进程内另编号，重连时仍可分辨新旧通路，不依赖 IP 地址。
    private static final AtomicLong NEXT_CONNECTION = new AtomicLong();
    private final long connectionId = NEXT_CONNECTION.incrementAndGet();
    private final long started = System.nanoTime();
    private final DiagnosticThrottle timeoutLog = new DiagnosticThrottle(10);
    private final DiagnosticThrottle errorLog = new DiagnosticThrottle(10);
    private final DiagnosticThrottle writeLog = new DiagnosticThrottle(10);
    private final DiagnosticThrottle slowLog = new DiagnosticThrottle(30);
    private volatile String closeReason = "channel_inactive";
    private MessageType lastReceived;

    /**
     * 握手前（{@link #peerId()} 尚未设置）允许进入处理器分发的消息类型白名单：
     * HELLO 是握手本身；RELAY_REGISTER 是中转端设置 peerId 的入口，必须放行；
     * PING/PONG/ERROR 属连接管理帧不携带业务语义。其余类型（区块申请、环境
     * 下载等）一律拒绝，防止未认证连接伪造 groupId 申请区块或下载环境文件。
     */
    private static final Set<MessageType> PRE_AUTH_TYPES = EnumSet.of(
            MessageType.HELLO, MessageType.PING, MessageType.PONG,
            MessageType.ERROR, MessageType.RELAY_REGISTER, MessageType.ENV_PREFLIGHT);

    /** 环境预检不建立玩家身份，且只能访问这一组只读操作。 */
    private static final Set<MessageType> ENVIRONMENT_READ_TYPES = EnumSet.of(
            MessageType.ENV_PREFLIGHT, MessageType.ENV_MANIFEST_REQUEST,
            MessageType.ENV_FILE_REQUEST, MessageType.MOD_LIST_REQUEST,
            MessageType.PING, MessageType.PONG, MessageType.ERROR);
    private volatile boolean environmentOnly;
    /** 关闭前不可撤销，不能把退出重连用作在线控制入口。 */
    private volatile boolean exitOnly;

    /** 与 WorkerProcess 的退出桥使用同一组有限能力，禁止以重连凭据取得新角色或加载区块。 */
    private static boolean exitRequest(ControlMessage message) {
        return switch (message.type()) {
            case PING, PONG, ERROR, EXIT_BEGIN, EXIT_PLAYER_DATA, EXIT_CHUNK_DATA, EXIT_CHUNK_BATCH,
                    EXIT_COMMIT, EXIT_STATUS, METADATA_SNAPSHOT_REQUEST -> true;
            case METADATA_CHANGE -> "fields".equals(imsng.player_to_player.util.JsonUtil.getString(
                    message.json(), "action", ""));
            default -> false;
        };
    }

    /** 消息类型 → 处理器（由 ControlServer/客户端连接器共享持有，本类只读）。 */
    private final Map<MessageType, MessageHandler> handlers;
    /** 断连监听（连接关闭时逐个通知；异常互不影响）。 */
    private final Iterable<Consumer<ControlConnection>> disconnectListeners;
    /**
     * 是否启用握手门控：服务端/中转端<b>接受</b>的入站连接为 true（对端身份未知，
     * 须先握手）；客户端<b>主动发起</b>的连接为 false —— 客户端从不给自己的连接
     * setPeerId，且对端是它主动连接的服务端/中转端（身份已知），若也门控则
     * P2P_ENDPOINT_EXCHANGE / RELAY_FORWARD 等服务端推送会被误拒。
     */
    private final boolean requireHandshake;

    /**
     * 请求-响应关联号（{@code _rid}）的起始段。
     * <p>
     * <b>为什么必须按端分段</b>：{@link #channelRead0} 的匹配规则是"命中 pending 表就
     * 完成 future 并不再分发"，而<b>同一条连接上两端都会各自发起 request</b> ——
     * 客户端发 CHUNK_CLAIM_REQUEST / COMMAND_RELAY 上送，服务端发 COMMAND_RELAY
     * 转发执行。两个方向若共用一段自增号（都从 1 开始），先到的那侧会<b>误吞</b>
     * 对端的请求：本端的 pending future 被对端请求完成，对端请求则永远不进处理器，
     * 直到 15 秒超时（表现为"指令在别的组随机不执行"）。
     * <p>
     * 因此：<b>接受端</b>（服务端/中转端接受的连接、{@code requireHandshake=true}）
     * 用低位段，<b>发起端</b>（客户端主动拨出的连接）用高位段，
     * 两段在 {@link Protocol#REQUEST_TIMEOUT_MILLIS} 内不可能重叠。
     */
    private final long ridBase;

    /** 底层通道：handlerAdded 时填充（channelActive 再次赋值兜底）。 */
    private volatile Channel channel;
    /** 对端身份（HELLO/RELAY_REGISTER 处理器设置）。 */
    private volatile UUID peerId;
    /** 事件循环独占写，组调度线程只读。按实际收到的空闲事件计数，避免 JVM 暂停后一次判死。 */
    private volatile int silentIntervals;
    private volatile long lastReadNanos = System.nanoTime();

    @Override
    public boolean isExitOnly() { return exitOnly; }

    @Override
    public void restrictToExit() {
        if (!requireHandshake || environmentOnly || peerId == null) throw new IllegalStateException("退出通路尚未绑定玩家");
        exitOnly = true;
    }

    @Override
    public void restrictToEnvironment() {
        if (peerId != null) throw new IllegalStateException("玩家会话不能改为环境预检会话");
        environmentOnly = true;
    }

    /** request() 的 _rid 发号器（每连接独立；实际编号 = {@link #ridBase} + 本计数器）。 */
    private final AtomicLong ridCounter = new AtomicLong();
    /** 只保留关联信息，不让超时任务在响应完成后继续引用整块 NBT、环境文件或凭据。 */
    private record PendingRequest(MessageType type, long start, CompletableFuture<ControlMessage> future,
                                  ScheduledFuture<?> timeout) { }
    private final Map<Long, PendingRequest> pending = new ConcurrentHashMap<>();
    /** 只在 pending 锁下读写，和新请求登记互斥。关闭回调本身也可能再次调用 request。 */
    private boolean inactive;

    /**
     * @param requireHandshake 是否启用握手门控（服务端/中转端接受的连接传 true，
     *                         客户端主动发起的连接传 false，见字段注释）
     * @param ridBase          {@code _rid} 号段起点（接受端 {@link Protocol#RID_BASE_ACCEPTOR}，
     *                         发起端 {@link Protocol#RID_BASE_DIALER}，见字段注释）
     */
    NettyControlConnection(Map<MessageType, MessageHandler> handlers,
                           Iterable<Consumer<ControlConnection>> disconnectListeners,
                           boolean requireHandshake, long ridBase) {
        this.handlers = handlers;
        this.disconnectListeners = disconnectListeners;
        this.requireHandshake = requireHandshake;
        this.ridBase = ridBase;
    }

    // ------------------------------------------------------- ControlConnection

    @Override
    public void send(ControlMessage message) {
        Channel ch = channel;
        if (ch == null || !ch.isOpen()) {
            LOGGER.debug("连接已关闭，丢弃出站帧: {}", message.type());
            return;
        }
        MessageType type = message.type();
        ch.writeAndFlush(message).addListener(result -> {
            if (result.isSuccess()) return;
            long skipped = writeLog.sample();
            if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=control_write_failed conn={} peer={} type={} cause={} suppressed={}",
                    connectionId, peerId, type, result.cause() == null ? "cancelled" : result.cause().getClass().getSimpleName(), skipped);
        });
    }

    @Override
    public CompletableFuture<ControlMessage> request(ControlMessage message) {
        long rid = ridBase + ridCounter.incrementAndGet();
        message.json().addProperty(Protocol.RID_FIELD, rid);
        CompletableFuture<ControlMessage> future = new CompletableFuture<>();
        synchronized (pending) {
            if (inactive || !isOpen()) {
                return CompletableFuture.failedFuture(new IOException("连接已断开"));
            }
            var timeout = ThreadPools.scheduler().schedule(() -> expire(rid),
                    Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            pending.put(rid, new PendingRequest(message.type(), System.nanoTime(), future, timeout));
        }
        send(message);
        return future;
    }

    private void expire(long rid) {
        PendingRequest timedOut;
        synchronized (pending) {
            timedOut = pending.remove(rid);
        }
        if (timedOut == null) return;
        long skipped = timeoutLog.sample();
        if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=control_timeout conn={} peer={} type={} rid={} elapsed_ms={} pending={} suppressed={}",
                connectionId, peerId, timedOut.type(), rid, elapsedMillis(timedOut.start()), pending.size(), skipped);
        timedOut.future().completeExceptionally(
                new TimeoutException("请求超时: " + timedOut.type() + " _rid=" + rid));
    }

    @Override
    public SocketAddress remoteAddress() {
        Channel ch = channel;
        return ch != null ? ch.remoteAddress() : null;
    }

    @Override
    public SocketAddress localAddress() {
        Channel ch = channel;
        return ch != null ? ch.localAddress() : null;
    }

    @Override
    public UUID peerId() {
        return peerId;
    }

    @Override
    public void setPeerId(UUID peerId) {
        this.peerId = peerId;
        LOGGER.info("[P2P-DIAG] event=control_bound conn={} peer={}", connectionId, peerId);
    }

    @Override
    public boolean isOpen() {
        Channel ch = channel;
        return ch != null && ch.isOpen();
    }

    @Override
    public boolean isResponsive() {
        return !exitOnly && isOpen() && silentIntervals < 2;
    }

    @Override
    public void close() {
        Channel ch = channel;
        if (ch != null) {
            if (ch.isOpen()) closeReason = "local_close";
            ch.close();
        }
    }

    // ------------------------------------------------------------ Netty 回调

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        // 提前到 handlerAdded 赋值：Netty fulfillConnectPromise 先 trySuccess 再
        // fireChannelActive，若只在 channelActive 赋值，调用方从 connect future 唤醒后
        // 立刻 send/request 时 channel 可能还是 null 导致静默丢帧；此时 ctx.channel() 已可用
        channel = ctx.channel();
        super.handlerAdded(ctx);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        channel = ctx.channel();
        if (!requireHandshake) LOGGER.info("[P2P-DIAG] event=control_connected conn={}", connectionId);
        super.channelActive(ctx);
    }

    private static long elapsedMillis(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /** 只允许单行短错误码，绝不把对端的 message、JSON 或附件打印到测试日志。 */
    static String errorCode(JsonObject json) {
        String code = JsonUtil.getString(json, "code", "");
        return code.length() <= 48 && code.matches("[A-Za-z][A-Za-z0-9_]*") ? code : "unknown";
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ControlMessage msg) {
        lastReceived = msg.type();
        lastReadNanos = System.nanoTime();
        silentIntervals = 0;
        // 1. 旧版控制端同样会回显 PING 的关联号。带号 PONG 可用于确认 TCP 前序帧已处理，
        // 但不能冒充任意业务应答，否则迟到或错误的心跳会吞掉区块写入等请求。
        if (msg.type() == MessageType.PING) {
            send(msg.reply(MessageType.PONG, null, null));
            return;
        }
        if (msg.type() == MessageType.PONG) {
            if (msg.hasRid()) {
                PendingRequest probe = pending.get(msg.rid());
                if (probe != null && probe.type() == MessageType.PING && pending.remove(msg.rid(), probe)) {
                    probe.timeout().cancel(false);
                    probe.future().complete(msg);
                }
            }
            return;
        }
        // 2. 请求-响应匹配：命中在途请求则完成 future，不再进处理器分发
        //   （在途请求由本端发起，应答放行不受握手门控约束）
        if (msg.hasRid()) {
            PendingRequest request = pending.remove(msg.rid());
            if (request != null) {
                request.timeout().cancel(false);
                long elapsed = elapsedMillis(request.start());
                if (msg.type() == MessageType.ERROR) {
                    long skipped = errorLog.sample();
                    if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=control_error conn={} peer={} type={} rid={} code={} elapsed_ms={} suppressed={}",
                            connectionId, peerId, request.type(), msg.rid(), errorCode(msg.json()), elapsed, skipped);
                } else if (elapsed >= 2_000) {
                    long skipped = slowLog.sample();
                    if (skipped >= 0) LOGGER.info("[P2P-DIAG] event=control_slow conn={} peer={} type={} rid={} elapsed_ms={} pending={} suppressed={}",
                            connectionId, peerId, request.type(), msg.rid(), elapsed, pending.size(), skipped);
                }
                request.future().complete(msg);
                return;
            }
        }
        // 3. 握手门控（仅服务端/中转端接受的连接）：未认证（peerId 未设置）时只放行
        //    白名单类型，其余一律回 ERROR 不进处理器分发 —— 否则未握手连接可伪造
        //    groupId 申请区块、下载环境文件（各业务处理器天然受保护，无需逐个加守卫）
        if (requireHandshake && (exitOnly ? !exitRequest(msg)
                : environmentOnly ? !ENVIRONMENT_READ_TYPES.contains(msg.type())
                : peerId == null && !PRE_AUTH_TYPES.contains(msg.type()))) {
            LOGGER.warn("[P2P-DIAG] event=control_rejected conn={} type={} environment_only={} exit_only={}",
                    connectionId, msg.type(), environmentOnly, exitOnly);
            JsonObject err = new JsonObject();
            err.addProperty("code", "not_authenticated");
            err.addProperty("message", (exitOnly ? "退出通路不允许该操作: " : "须先完成 HELLO 握手: ") + msg.type());
            // reply 会把 _rid 原样回带，让对端 request() 快速失败而非傻等超时
            send(msg.reply(MessageType.ERROR, err, null));
            return;
        }
        // 4. 按类型分发；处理器异常不得打崩事件循环（记日志继续服务其他帧）
        MessageHandler handler = handlers.get(msg.type());
        if (handler == null) {
            long skipped = errorLog.sample();
            if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=control_unhandled conn={} peer={} type={} rid={} code={} suppressed={}",
                    connectionId, peerId, msg.type(), msg.hasRid() ? msg.rid() : null,
                    msg.type() == MessageType.ERROR ? errorCode(msg.json()) : "no_handler", skipped);
            // 带 _rid 说明对端在 request() 等待：回 ERROR 让它快速失败。
            // 但**绝不对 ERROR 帧回 ERROR**：迟到的应答（对端请求已超时、pending 已移除）
            // 会带着一个本地不认识的 _rid 落进这条分支，若再回一条 ERROR，对端同样
            // 认不出这个 _rid 又回 ERROR —— 两端会以同一个 _rid 无限互回（每帧各打一条
            // 日志，持续到断连）。ERROR 帧到此为止，只记日志。
            if (msg.hasRid() && msg.type() != MessageType.ERROR) {
                JsonObject err = new JsonObject();
                err.addProperty("code", "no_handler");
                err.addProperty("message", "本端未注册该消息类型的处理器: " + msg.type());
                send(msg.reply(MessageType.ERROR, err, null));
            }
            return;
        }
        try {
            handler.handle(this, msg);
        } catch (Exception e) {
            LOGGER.error("[P2P-DIAG] event=control_handler_failed conn={} peer={} type={} rid={}",
                    connectionId, peerId, msg.type(), msg.hasRid() ? msg.rid() : null, e);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (!requireHandshake || peerId != null || environmentOnly || !pending.isEmpty()) {
            LOGGER.info("[P2P-DIAG] event=control_closed conn={} side={} peer={} reason={} last_rx={} pending={} lifetime_ms={}",
                    connectionId, requireHandshake ? "accept" : "dial", peerId, closeReason, lastReceived, pending.size(), elapsedMillis(started));
        }
        // 先封闭登记入口，再一次摘下所有请求。不能边遍历边完成后 clear：
        // 同步回调可能重入并新增请求，清空后超时器也找不到它，导致区块释放永久等待。
        List<PendingRequest> closing;
        synchronized (pending) {
            inactive = true;
            closing = List.copyOf(pending.values());
            pending.clear();
        }
        IOException closed = new IOException("连接已断开: " + remoteAddress());
        for (PendingRequest request : closing) {
            request.timeout().cancel(false);
            request.future().completeExceptionally(closed);
        }
        for (Consumer<ControlConnection> listener : disconnectListeners) {
            try {
                listener.accept(this);
            } catch (Exception e) {
                LOGGER.error("断连监听器异常", e);
            }
        }
        super.channelInactive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent idle) {
            if (idle.state() == IdleState.WRITER_IDLE) {
                // 写空闲达到心跳间隔：主动 PING 保活
                send(ControlMessage.of(MessageType.PING));
            } else if (idle.state() == IdleState.READER_IDLE) {
                int timeout = requireHandshake && peerId == null
                        ? Protocol.HEARTBEAT_TIMEOUT_SECONDS : Protocol.SESSION_TIMEOUT_SECONDS;
                int silent = ++silentIntervals * Protocol.PROBE_INTERVAL_SECONDS;
                if (silent < timeout) {
                    send(ControlMessage.of(MessageType.PING));
                    return;
                }
                closeReason = "heartbeat_timeout";
                LOGGER.warn("[P2P-DIAG] event=control_idle conn={} peer={} timeout_s={} last_rx={} pending={}",
                        connectionId, peerId, timeout, lastReceived, pending.size());
                ctx.close();
            }
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        // 入站数据不可信：解码/处理异常记日志并断开，不向上抛
        closeReason = "exception";
        // 仅记录已知故障分类，避免把异常内的地址和载荷原样带入诊断日志。
        LOGGER.warn("[P2P-DIAG] event=control_exception conn={} peer={} cause={} detail={} last_rx={} silence_ms={} pending={}",
                connectionId, peerId, cause.getClass().getName(), failureKind(cause), lastReceived,
                elapsedMillis(lastReadNanos), pending.size());
        LOGGER.debug("控制连接异常详情 conn={}", connectionId, cause);
        ctx.close();
    }

    static String failureKind(Throwable cause) {
        if (cause instanceof java.net.SocketTimeoutException) return "timeout";
        if (cause instanceof java.nio.channels.ClosedChannelException) return "closed";
        if (cause instanceof IOException) {
            String reason = String.valueOf(cause.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (reason.contains("reset") || reason.contains("重置") || reason.contains("强迫关闭")) return "reset";
            if (reason.contains("abort") || reason.contains("中止")) return "aborted";
            if (reason.contains("timed out") || reason.contains("超时")) return "timeout";
            if (reason.contains("broken pipe")) return "broken_pipe";
        }
        return "unknown";
    }
}
