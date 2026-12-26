package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 中转降级传输（DESIGN.md 第 7 节"失败降级"，规范"中转服务端：若打洞不成功
 * 则充当中转"；{@link P2PTransport} 的中转实现）。
 * <p>
 * 打洞失败且服务端允许中转时使用：数据不走 UDP 直连，而是包成
 * {@link MessageType#RELAY_FORWARD} 帧经与中转端的 TCP 控制连接转发。
 * 使用 {@link RelayConnector} 已登记的控制连接。每个会话只在本机设置独立分发器。
 * <ul>
 *   <li>{@link #send}：载荷作二进制附件包成 RELAY_FORWARD
 *       （json: targetClientId, fromClientId, sessionId）发给中转端；</li>
 *   <li>接收：中转端转发来的 RELAY_FORWARD 由静态分发器按 sessionId 路由到
 *       对应实例，验证密文后才交给 receiver。</li>
 * </ul>
 * <b>注册模型</b>：HandlerRegistry 同一消息类型只允许注册一个处理器，而同一
 * 中转连接上可能并存多条中转会话 —— 故 RELAY_FORWARD 处理器只由
 * {@link #registerDispatcher} 注册<b>一次</b>（客户端引导阶段对中转连接调用），
 * 实例在构造时挂入静态会话表、close 时摘除。
 * <p>
 * 初次走中转时在本类用独立的会话上下文保护业务帧。直连的备用路径只传已经封装的
 * 数据报，由 DirectFallback 使用其原会话验证。中转端仍能看到路由和长度。
 * <p>
 * <b>线程模型</b>：send 任意线程可调（Netty 出站自带线程安全）；receiver
 * 回调在 Netty 事件循环线程上执行，禁止阻塞，重活转交 ThreadPools。
 */
public final class RelayClient implements P2PTransport {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/relay-client");

    /**
     * 单帧载荷上限：与 {@link P2PChannel#MAX_PAYLOAD_BYTES} 一致，保证上层
     * 无论拿到直连还是中转传输，行为约束相同（透明降级）。
     */
    public static final int MAX_PAYLOAD_BYTES = P2PChannel.MAX_PAYLOAD_BYTES;

    /** 本连接上的活跃中转会话：sessionId → 实例（静态分发器按此路由）。 */
    private static final Map<String, RelayClient> ACTIVE = new ConcurrentHashMap<>();

    /** 与中转端的控制连接（共享，不归本类关闭）。 */
    private volatile ControlConnection relayConn;
    private final AtomicBoolean renewing = new AtomicBoolean();
    private long nextRenewal;
    /** 本机 clientId（RELAY_FORWARD.fromClientId）。 */
    private final UUID selfClientId;
    /** 对端 clientId（RELAY_FORWARD.targetClientId）。 */
    private final UUID targetClientId;
    /** 会话 ID（与打洞会话同源，服务端分配）。 */
    private final String sessionId;
    private final boolean initiator;
    private final RelayUpgrade upgrade;
    private final int payloadLimit;
    /** 只有 forDatagrams 私有通路已经由直连传输完成加密和认证。 */
    private final RelayFrames protection;

    private final AtomicReference<FrameReceiver> receiver = new AtomicReference<>();
    private final Consumer<byte[]> replyToRelay = bytes -> sendViaRelay(bytes, false);
    private final Consumer<byte[]> replyToCurrent = this::send;
    private final AtomicBoolean open = new AtomicBoolean(true);

    /**
     * 共享控制连接由 RelayConnector 在建连时完成登记，新会话只加入本地分发表。
     * <p>
     * 注意：使用前须确保 {@link #registerDispatcher} 已对该中转连接的
     * 注册表调用过（客户端引导负责），否则收不到入站数据。
     *
     * @param relayConn      已连接中转端的控制连接
     * @param selfClientId   本机 clientId
     * @param targetClientId 对端 clientId
     * @param sessionId      服务端分配的会话 ID
     * @param crypto         本次中转专用的会话，不能与 UDP 升级通道共用
     */
    public RelayClient(ControlConnection relayConn, UUID selfClientId, UUID targetClientId,
                       String sessionId, SessionCrypto crypto) {
        this(relayConn, selfClientId, targetClientId, sessionId, false, false, new RelayFrames(crypto));
    }

    /** 只接收外层已经封装的密文，不接收游戏载荷。业务帧上限保持不变。 */
    static RelayClient forDatagrams(ControlConnection relay, UUID self, UUID peer, String id) {
        return new RelayClient(relay, self, peer, id, false, false, null, RelayFrames.MAX_ENVELOPE);
    }

    RelayClient(ControlConnection relayConn, UUID selfClientId, UUID targetClientId, String sessionId,
                boolean initiator, boolean canUpgrade, RelayFrames protection) {
        this(relayConn, selfClientId, targetClientId, sessionId, initiator, canUpgrade,
                java.util.Objects.requireNonNull(protection), MAX_PAYLOAD_BYTES);
    }

    private RelayClient(ControlConnection relayConn, UUID selfClientId, UUID targetClientId, String sessionId,
                        boolean initiator, boolean canUpgrade, RelayFrames protection, int payloadLimit) {
        this.protection = protection;
        this.payloadLimit = payloadLimit;
        this.relayConn = relayConn;
        this.selfClientId = selfClientId;
        this.targetClientId = targetClientId;
        this.sessionId = sessionId;
        this.initiator = initiator;
        this.upgrade = canUpgrade
                ? new RelayUpgrade(diagnosticSession(), this::receive, System::nanoTime, this::maintainRelay)
                : null;

        RelayClient previous = ACTIVE.put(sessionId, this);
        if (previous != null && previous != this) {
            previous.close(); // 同会话重建：旧实例关闭防悬挂
        }
        LOGGER.debug("中转会话建立: session={}, self={}, target={}", diagnosticSession(), selfClientId, targetClientId);
    }

    /**
     * 在中转连接的处理器注册表上挂 RELAY_FORWARD 分发器（每条连接<b>只调一次</b>，
     * 由客户端引导在建立中转连接后调用；重复注册会被 HandlerRegistry 拒绝）。
     */
    public static void registerDispatcher(HandlerRegistry reg) {
        reg.on(MessageType.RELAY_FORWARD, RelayClient::dispatch);
    }

    /** 同一玩家可能并存预同步、游戏连接。只允许原会话、原角色为该玩家接受升级。 */
    RelayUpgrade upgradeFor(UUID peer, boolean caller) {
        return targetClientId.equals(peer) && initiator == caller && isOpen() ? upgrade : null;
    }

    private P2PChannel direct() {
        return upgrade == null ? null : upgrade.direct();
    }

    public boolean usingDirect() {
        return direct() != null;
    }

    /**
     * 仅在确实有可用的直连时尝试恢复备用中转。定时检查在锁外调用本方法，异步登记时
     * 不阻塞游戏线程。新登记不更换可靠流、序号和加密上下文，也不会重复触发登录。
     */
    private void maintainRelay() {
        if (!open.get() || relayConn.isOpen()) return;
        long now = System.nanoTime();
        if ((nextRenewal != 0 && now - nextRenewal < 0) || !renewing.compareAndSet(false, true)) return;
        nextRenewal = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        try {
            P2PSessions.renewRelay(sessionId, this).whenComplete((connection, failure) -> {
                try {
                    if (failure == null && connection != null && connection.isOpen()
                            && open.get() && ACTIVE.get(sessionId) == this) {
                        relayConn = connection;
                        LOGGER.info("[P2P-DIAG] event=upgrade_relay_ready session={}", diagnosticSession());
                    }
                } finally {
                    renewing.set(false);
                }
            });
        } catch (RuntimeException unavailable) {
            renewing.set(false);
            LOGGER.debug("中转暂不可用，保留现有直连: {}", diagnosticSession(), unavailable);
        }
    }

    // ------------------------------------------------------------ P2PTransport

    @Override
    public UUID diagnosticSession() {
        return P2PSessions.parseUuid(sessionId);
    }

    @Override
    public void send(byte[] data) {
        send(data, false);
    }

    @Override
    public void resendAfterTimeout(byte[] data) {
        send(data, true);
    }

    private void send(byte[] data, boolean timeout) {
        if (data == null) {
            throw new IllegalArgumentException("data 不得为 null");
        }
        if (data.length > payloadLimit) {
            throw new IllegalArgumentException(
                    "中转单帧载荷上限 " + payloadLimit + " 字节，实际 " + data.length);
        }
        if (!open.get()) return;
        P2PChannel path = direct();
        if (path != null) {
            path.send(data);
            // 未确认的旧帧仍可在原路径补发。只在确认超时时向备用中转发一份加密补包。
            if (!timeout || !relayConn.isOpen()) return;
            upgrade.retrySent();
        }
        sendViaRelay(data, timeout);
    }

    private void sendViaRelay(byte[] data, boolean recheck) {
        ControlConnection current = relayConn;
        if (!open.get() || !current.isOpen()) {
            LOGGER.debug("中转会话 {} 已关闭，丢弃出站帧", sessionId);
            return;
        }
        JsonObject json = new JsonObject();
        json.addProperty("targetClientId", targetClientId.toString());
        json.addProperty("fromClientId", selfClientId.toString());
        json.addProperty("sessionId", sessionId);
        // 换路标记置于已认证载荷中，不能根据中转端可改写的路由头决定回退。
        byte[] envelope = protection == null ? data : protection.seal(data, recheck);
        current.send(ControlMessage.of(MessageType.RELAY_FORWARD, json, envelope));
    }

    @Override
    public void setReceiver(Consumer<byte[]> listener) {
        setFrameReceiver(listener == null ? null : (data, ignored) -> listener.accept(data));
    }

    @Override
    public void setFrameReceiver(FrameReceiver listener) {
        receiver.set(listener);
        if (!open.get()) receiver.set(null);
    }

    @Override
    public boolean isOpen() {
        return open.get() && (relayConn.isOpen() || usingDirect());
    }

    /** 关闭中转会话：摘出会话表（不关闭共享的中转控制连接）。幂等。 */
    @Override
    public void close() {
        if (!open.compareAndSet(true, false)) {
            return;
        }
        ACTIVE.remove(sessionId, this);
        if (upgrade != null) upgrade.close();
        receiver.set(null);
        LOGGER.debug("中转会话关闭: session={}", diagnosticSession());
    }

    // ------------------------------------------------------------ 入站分发

    /** RELAY_FORWARD 入站分发（Netty 事件循环线程）：按 sessionId 路由到实例。 */
    private static void dispatch(ControlConnection connection, ControlMessage msg) {
        JsonObject json = msg.json();
        String sessionId = JsonUtil.getString(json, "sessionId", "");
        if (sessionId.isEmpty()) {
            return; // 畸形帧：静默丢弃（入站按不可信处理）
        }
        RelayClient client = ACTIVE.get(sessionId);
        if (client == null || client.relayConn != connection || !client.open.get()) {
            LOGGER.debug("收到无归属中转帧: session={}（会话不存在或已关闭）", sessionId);
            return;
        }
        // 来源校验：fromClientId 必须是本会话的对端（防同中转上其他客户端串数据；
        // 伪造 clientId 的防护依赖中转端 Phase 2 校验注册身份）
        String from = JsonUtil.getString(json, "fromClientId", "");
        if (!client.targetClientId.toString().equals(from)) {
            LOGGER.debug("中转帧来源不符: session={}, from={}", sessionId, from);
            return;
        }
        if (client.protection == null) {
            // 本地直连备用路径。后续 DirectFallback.receive 会用原会话验证同一数据报。
            if (msg.binary().length <= RelayFrames.MAX_ENVELOPE) client.receive(msg.binary());
            return;
        }
        var packet = client.protection.open(msg.binary());
        if (packet == null) return;
        if (client.upgrade != null) client.upgrade.verifyLoss(packet.request());
        client.receive(packet.data(), client.replyToRelay);
    }

    /** 换路前后的两个收包线程可短暂重叠，可靠层按原序号排序、去重并确认。 */
    private void receive(byte[] data) {
        receive(data, replyToCurrent);
    }

    private void receive(byte[] data, Consumer<byte[]> reply) {
        FrameReceiver cb = receiver.get();
        if (cb != null && open.get()) {
            try {
                // 回调在 Netty 事件循环上执行；契约要求回调不阻塞
                cb.receive(data, reply);
            } catch (Exception e) {
                LOGGER.error("中转会话 {} receiver 回调异常", sessionId, e);
            }
        }
    }
}
