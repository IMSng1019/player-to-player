package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 客户端侧 P2P 会话管理（DESIGN.md 第 7 节"打洞流程"，规范"预连接"）。
 * <p>
 * 处理服务端/中转端下发的 {@link MessageType#P2P_ENDPOINT_EXCHANGE}：
 * <ol>
 *   <li>解析对端 endpoint / NAT 类型 / initiator 标记（入站字段按不可信校验）；</li>
 *   <li>新版撮合先在本次 socket 上查询地址，再用同一 socket 打洞。启动时的 NAT 分类
 *       仅供诊断，旧版一次性下发仍按 {@link NatType#punchLikely} 预判；</li>
 *   <li>否则在 {@code ThreadPools.io()} 上执行 {@link HolePuncher#punch}
 *       （优先复用 NAT 探测遗留的 socket 命中已有映射，其次按
 *       {@code NodeContext.natInfo().localPort} 新建）；</li>
 *   <li>结果以 {@link MessageType#P2P_RESULT}（sessionId, success）回报服务端；</li>
 *   <li>成功的通道存入静态会话表，上层（副客户端隧道 / Phase 3 预同步）
 *       经 {@link #addListener 会话监听器} 或 {@link #get} 领取。</li>
 * </ol>
 * <b>中转降级（Phase 2）</b>：打洞失败时服务端撮合器向双方下发
 * {@link MessageType#P2P_USE_RELAY}，本类经 {@link RelayConnector} 建立
 * {@link RelayClient} 中转会话（同 sessionId）——上层拿到的传输对直连/中转透明。
 * <p>
 * <b>公钥指纹登记和核对</b>：
 * <ol>
 *   <li>本类持有<b>本次控制会话唯一的</b> X25519 密钥对（惰性生成，见
 *       {@link #sessionKeyPair()}），世界会话拆除时弃用；</li>
 *   <li>会话建立（{@link #register}）后<b>主动上报</b>公钥及其指纹，收到服务端
 *       {@link MessageType#P2P_KEY_REQUEST} 时再报一次 —— 覆盖"撮合时对端指纹尚未
 *       就绪"的竞态（服务端在 3 秒后结束没有有效指纹的撮合）；</li>
 *   <li>打洞复用<b>同一把</b>密钥对，因此"上报的指纹"与"UDP KEY 包里的公钥"必然同源；
 *       服务端把对端指纹随 {@code P2P_ENDPOINT_EXCHANGE.peerKeyFingerprint} 下发，
 *       {@link HolePuncher} 据此拒绝对端被替换的公钥。</li>
 * </ol>
 * <b>残留信任模型</b>：指纹经服务端控制信道（明文 TCP，身份由 HELLO 锚定）传递，
 * 信任锚是游戏服本身 —— 游戏服被攻陷时中间人依旧可能（服务器在信任边界内的固有前提），
 * 对端身份取决于中心的登记结果。缺失指纹时不交付无认证的业务通道。
 */
public final class P2PSessions {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/p2p-sessions");

    /** sessionId 长度上限（服务端生成的 UUID 级别字符串；防恶意超长串占内存）。 */
    private static final int MAX_SESSION_ID_CHARS = 128;

    /** 活跃会话表：sessionId → 传输（P2PChannel 直连或 RelayClient 中转）。 */
    private static final Map<String, P2PTransport> SESSIONS = new ConcurrentHashMap<>();

    /** sessionId → 对端 clientId（EXCHANGE/USE_RELAY 均携带；监听器回调用）。 */
    private static final Map<String, UUID> SESSION_PEERS = new ConcurrentHashMap<>();
    /** 取消的撮合号短期保留，迟到打洞/中转结果不得复活资源。 */
    private static final Map<String, Long> CANCELLED = new ConcurrentHashMap<>();
    /** 中心已选择中转或会话被取消时，立即唤醒阻塞在 UDP receive 中的打洞任务。 */
    private static final Map<String, Reservation> PUNCHES = new ConcurrentHashMap<>();
    /** 只在类锁下操作。中心合并两端应答之前，端口必须保持占用且不能有第二个接收者。 */
    private static final Map<String, Reservation> RESERVED = new java.util.HashMap<>();
    private static final int MAX_RESERVED = 32;
    /** 后台握手也会阻塞收包，最多占用两个 IO 工作者，优先保障新玩家及合并。 */
    private static final int MAX_BACKGROUND = 2;

    private static final class Reservation {
        final DatagramSocket socket;
        final RelayUpgrade upgrade;
        boolean ready;
        boolean lan;
        boolean extra;

        Reservation(DatagramSocket socket, RelayUpgrade upgrade) {
            this.socket = socket;
            this.upgrade = upgrade;
        }
    }
    /** 已收到中心决定但尚未连通中转时，同一撮合号的排队 UDP 任务不得再启动。 */
    private static final Set<String> RELAY_CONNECTING = new java.util.HashSet<>();
    /** 只在当前世界短期记住使用过中转的对端，不按 NAT 类型对所有玩家降级。 */
    private static final Map<UUID, Long> RECENT_RELAY = new ConcurrentHashMap<>();
    private static final long RECENT_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final java.util.concurrent.atomic.AtomicLong GENERATION =
            new java.util.concurrent.atomic.AtomicLong();

    /** 会话就绪监听器（主客户端组宿主、副客户端加入器挂接）。 */
    private static final List<SessionListener> LISTENERS = new CopyOnWriteArrayList<>();

    /**
     * 本次控制会话的 X25519 密钥对（惰性生成、会话内复用；世界会话拆除时弃用）。
     * <p>
     * 为什么必须由本类持有而不是让 {@link HolePuncher} 每次自建：上报给服务端的
     * 指纹必须与打洞 KEY 包里发出的公钥严格同源，否则对端指纹校验必然失败
     * （安全问题会被伪装成连通性问题）。服务端的指纹表按 clientId 只存一份，
     * 与"一把密钥对 ↔ 一个控制会话"的粒度对齐（见类 Javadoc）。
     */
    private static final AtomicReference<KeyPair> SESSION_KEY_PAIR = new AtomicReference<>();
    /** 后台 NAT 检测可能晚于握手。只允许补报到本次世界登记过的控制连接。 */
    private static volatile ControlConnection broker;

    /**
     * 会话就绪回调：直连打洞成功或中转会话建立时触发（io/Netty 线程，不得阻塞）。
     *
     * @apiNote {@code initiator} = 本端是否是这次撮合的发起方（P2P_CONNECT_REQUEST
     * 的请求方）。Phase 3 起主客户端可能同时"被动接待副客户端"（GroupHost）与
     * "主动向另一主客户端发起预同步"（MergeClient）——两类监听器靠该标记分流，
     * 否则被动接待方会误抢本端主动发起的会话并与发起方争抢通道所有权。
     */
    @FunctionalInterface
    public interface SessionListener {
        void onSessionReady(String sessionId, UUID peerClientId, P2PTransport transport,
                            boolean initiator);

        default void onSessionFailed(String id, UUID peer) { }
    }

    private P2PSessions() {
    }

    /** 仅统计当前连接使用的通道，不收集端点。中转后台升级成功后按实际直连计。 */
    public record PathCounts(int direct, int relayed) { }

    public static PathCounts activePaths(ControlConnection connection) {
        if (broker != connection) return new PathCounts(0, 0);
        int direct = 0, relayed = 0;
        for (var transport : SESSIONS.values()) {
            if (!transport.isOpen()) continue;
            if ((transport instanceof RelayClient relay && !relay.usingDirect())
                    || (transport instanceof DirectFallback path && path.usingRelay())) ++relayed;
            else ++direct;
        }
        return new PathCounts(direct, relayed);
    }

    /**
     * 发起并准确领取一次撮合（专用阻塞线程调用）。监听先于请求；服务端回复
     * sessionId 后只接收该会话。失败时留下取消标记，迟到传输立即关闭。
     */
    public static P2PTransport connect(ControlConnection conn, UUID peer) throws Exception {
        PendingSession pending = new PendingSession(peer);
        SessionListener listener = pending;
        addListener(listener);
        String sessionId = null;
        boolean transferred = false;
        long started = System.nanoTime();
        try {
            JsonObject request = new JsonObject();
            request.addProperty("targetClientId", peer.toString());
            var replyFuture = conn.request(ControlMessage.of(MessageType.P2P_CONNECT_REQUEST, request));
            ControlMessage reply = replyFuture.get(15, java.util.concurrent.TimeUnit.SECONDS);
            if (reply.type() != MessageType.P2P_CONNECT_REQUEST)
                throw new java.io.IOException("撮合请求被拒绝");
            sessionId = UUID.fromString(JsonUtil.getString(reply.json(), "sessionId", "")).toString();
            pending.bind(sessionId);
            pending.future().get(30, java.util.concurrent.TimeUnit.SECONDS);
            if (!conn.isOpen()) throw new java.io.IOException("控制会话已关闭");
            P2PTransport transport = pending.take();
            transferred = true;
            return transport;
        } catch (Exception failure) {
            // 区分中心未分配撮合号和已获分配却未等到可用传输；不记录可能含地址的异常原文。
            LOGGER.warn("[P2P-DIAG] event=connect_failed peer={} session={} phase={} elapsed_ms={} error={}",
                    peer, sessionId, sessionId == null ? "broker" : "transport",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), failure.getClass().getSimpleName());
            throw failure;
        } finally {
            removeListener(listener);
            if (!transferred) {
                if (sessionId != null) {
                    P2PTransport transport;
                    synchronized (P2PSessions.class) {
                        CANCELLED.put(sessionId, System.nanoTime());
                        stopPunch(sessionId);
                        transport = remove(sessionId);
                    }
                    if (transport != null) transport.close();
                }
                pending.cancel();
            }
        }
    }

    /**
     * 注册 P2P 撮合相关处理器（P2P_ENDPOINT_EXCHANGE / P2P_USE_RELAY / P2P_KEY_REQUEST），
     * 并<b>主动上报</b>本方公钥指纹。
     * <p>
     * 主动上报的时机与理由：本方法由 WorldSession 在 HELLO 收到 HELLO_ACK 之后调用，
     * 此刻控制连接的身份已被服务端锚定，指纹上报不会被误挂到别的身份上；
     * 早早上报可让服务端撮合时直接下发 endpoint，省掉一次"索要→等待"往返。
     * 而 {@code P2P_KEY_REQUEST} 处理器用于兜底：撮合时若本端指纹仍未就绪
     * （例如本类刚注册、上报恰在途），服务端会按需索要。
     *
     * @param reg        处理器注册表（ControlClient）
     * @param serverConn 与服务端/中转端的控制连接（P2P_RESULT 与指纹上报从这里发出）
     */
    public static void register(HandlerRegistry reg, ControlConnection serverConn) {
        long generation = GENERATION.get();
        reg.on(MessageType.P2P_ENDPOINT_EXCHANGE, (conn, msg) -> {
            if (generation == GENERATION.get()) handleEndpointExchange(serverConn, msg, generation);
        });
        reg.on(MessageType.P2P_USE_RELAY, (conn, msg) -> {
            if (generation == GENERATION.get()) handleUseRelay(serverConn, msg, generation);
        });
        reg.on(MessageType.P2P_KEY_REQUEST, (conn, msg) -> {
            if (generation == GENERATION.get()) reportOwnFingerprint(serverConn);
        });
        synchronized (P2PSessions.class) {
            if (generation != GENERATION.get()) return;
            broker = serverConn;
        }
        reportOwnFingerprint(serverConn);
    }

    public static void onNatReady() {
        ControlConnection active = broker;
        if (active != null && active.isOpen()) reportOwnFingerprint(active);
    }

    /** 挂接会话就绪监听器（重复挂接自负；回调线程见 {@link SessionListener}）。 */
    public static void addListener(SessionListener listener) {
        LISTENERS.add(listener);
    }

    /** 摘除会话就绪监听器。 */
    public static void removeListener(SessionListener listener) {
        LISTENERS.remove(listener);
    }

    /** 按 sessionId 取活跃传输；不存在或已关闭返回 null（已关闭的顺手清出表）。 */
    public static P2PTransport get(String sessionId) {
        P2PTransport transport = SESSIONS.get(sessionId);
        if (transport != null && !transport.isOpen()) {
            SESSIONS.remove(sessionId, transport);
            return null;
        }
        return transport;
    }

    /** 移除并返回会话（上层接管所有权或会话终结时调用；不自动 close）。 */
    public static P2PTransport remove(String sessionId) {
        return SESSIONS.remove(sessionId);
    }

    /** 存入会话（打洞成功内部调用；中转降级建立后 RelayClient 的持有方也可存入）。 */
    public static void put(String sessionId, P2PTransport transport) {
        long now = System.nanoTime();
        CANCELLED.entrySet().removeIf(e -> now - e.getValue() > 120_000_000_000L);
        if (CANCELLED.containsKey(sessionId)) {
            LOGGER.info("[P2P-DIAG] event=transport_discarded session={} reason=cancelled", parseUuid(sessionId));
            transport.close();
            return;
        }
        P2PTransport previous = SESSIONS.put(sessionId, transport);
        if (previous != null && previous != transport) {
            LOGGER.warn("[P2P-DIAG] event=transport_replaced session={} previous={} current={}",
                    parseUuid(sessionId), previous.getClass().getSimpleName(), transport.getClass().getSimpleName());
            previous.close(); // 同会话被替换：旧传输关闭防泄漏
        }
    }

    /**
     * 关闭全部活跃会话并清空会话表（WorldSession.onLeave 调用）。
     * <p>
     * 为什么需要整体关闭入口：会话表是静态的，离开世界时若只关控制连接，
     * 打洞成功的 UDP socket、阻塞 receive 的 io 线程、keepalive 定时任务
     * 都会残留并继续向旧对端发包，多次进出世界持续累积泄漏。
     * <p>
     * 逐个 close 各自 try/catch —— 单个传输关闭抛异常不能阻断其余会话的回收。
     * P2PChannel.close / RelayClient.close 均以 AtomicBoolean CAS 保证幂等，
     * 与其他路径（get 顺手清理、put 替换旧值、RelayClient 断连自摘）重复关闭安全；
     * ConcurrentHashMap 迭代期间容忍并发移除（RelayClient.close 会自摘出表）。
     */
    public static synchronized void closeAll() {
        GENERATION.incrementAndGet();
        broker = null;
        RESERVED.values().forEach(reservation -> reservation.socket.close());
        RESERVED.clear();
        PUNCHES.keySet().forEach(P2PSessions::stopPunch);
        RELAY_CONNECTING.clear();
        RECENT_RELAY.clear();
        int count = 0;
        for (Map.Entry<String, P2PTransport> entry : SESSIONS.entrySet()) {
            try {
                entry.getValue().close();
            } catch (Exception e) {
                LOGGER.warn("会话 {} 关闭失败（继续关闭其余会话）", entry.getKey(), e);
            }
            count++;
        }
        SESSIONS.clear();
        SESSION_PEERS.clear();
        CANCELLED.clear();
        LISTENERS.clear();
        // 会话密钥对随世界会话弃用：重进世界换新密钥（register 时会重新上报指纹）。
        // 服务端侧的同名指纹也会在新 HELLO 与断连清理路径被移除 —— 两侧生命周期一致，
        // 不会出现"服务端留着旧指纹、客户端已换新密钥"的错配（那会把安全问题
        // 伪装成对端指纹校验失败，白白降级到中转）。
        SESSION_KEY_PAIR.set(null);
        if (count > 0) {
            LOGGER.info("已关闭全部 P2P 会话: {} 个", count);
        }
    }

    /** 查询会话的对端 clientId；未知返回 null。 */
    public static UUID peerOf(String sessionId) {
        return SESSION_PEERS.get(sessionId);
    }

    /** 会话就绪：登记对端并通知全部监听器（监听器异常互不影响）。 */
    private static void fireSessionReady(String sessionId, UUID peerClientId,
                                         P2PTransport transport, boolean initiator) {
        if (!transport.isOpen()) return;
        if (peerClientId != null) {
            SESSION_PEERS.put(sessionId, peerClientId);
        }
        for (SessionListener listener : LISTENERS) {
            try {
                listener.onSessionReady(sessionId, peerClientId, transport, initiator);
            } catch (Exception e) {
                LOGGER.error("会话监听器异常: session={}", sessionId, e);
            }
        }
    }

    // ------------------------------------------------------------ 消息处理

    private static boolean upgradeEnabled() {
        var config = NodeContext.get().config();
        return config == null || config.p2pRelayUpgrade;
    }

    private static boolean lanEnabled() {
        var config = NodeContext.get().config();
        return config != null && config.p2pLan;
    }

    /** 准备与最终交换都必须命中同一个仍活着的中转实例。旧世界、错角色或已关会话不能升级。 */
    private static RelayUpgrade upgradeOf(JsonObject json) {
        if (!upgradeEnabled()) return null;
        String parent = JsonUtil.getString(json, "upgradeOf", "");
        if (!(SESSIONS.get(parent) instanceof RelayClient relay) || !json.has("initiator")) return null;
        return relay.upgradeFor(parseUuid(JsonUtil.getString(json, "peerClientId", "")),
                JsonUtil.getBoolean(json, "initiator", false));
    }

    /** 只在 IO 线程运行。类锁只保护占位、交接和清理，绝不跨 STUN 收包持锁。 */
    private static void prepareEndpoint(ControlConnection server, ControlMessage request, String id, long generation) {
        var reply = new JsonObject();
        reply.addProperty("sessionId", id);
        NatInfo previous = NodeContext.get().natInfo();
        try {
            Reservation reservation;
            synchronized (P2PSessions.class) {
                if (generation != GENERATION.get() || !server.isOpen() || CANCELLED.containsKey(id)
                        || RESERVED.containsKey(id) || RESERVED.size() >= MAX_RESERVED || PUNCHES.containsKey(id)
                        || RELAY_CONNECTING.contains(id) || SESSIONS.containsKey(id)) return;
                RelayUpgrade upgrade = null;
                if (request.json().has("upgradeOf")) {
                    upgrade = upgradeOf(request.json());
                    if (upgrade == null || RESERVED.values().stream().filter(r -> r.upgrade != null).count()
                            + PUNCHES.values().stream().filter(r -> r.upgrade != null).count() >= MAX_BACKGROUND) return;
                }
                // 后台重试要刷新映射，不能抢占尚未供首轮使用的探测 socket。
                reservation = new Reservation(upgrade == null ? obtainSocket(previous) : new DatagramSocket(0), upgrade);
                if (upgrade != null && !upgrade.reserve(id, reservation.socket)) {
                    reservation.socket.close();
                    return;
                }
                RESERVED.put(id, reservation);
            }
            // 对端离线或中心未下发最终地址也能回收。按实例删除，不能关掉已交付的通道。
            ThreadPools.scheduler().schedule(() -> {
                synchronized (P2PSessions.class) {
                    if (RESERVED.remove(id, reservation)) reservation.socket.close();
                }
            }, 5, TimeUnit.SECONDS);
            boolean ipv6 = NatDetector.ipv6Enabled() && JsonUtil.getBoolean(request.json(), "ipv6", false);
            var lan = lanEnabled() && JsonUtil.getBoolean(request.json(), "lan", false)
                    ? PunchEndpoints.localCandidate(server.localAddress(), reservation.socket.getLocalPort()) : null;
            boolean extra = JsonUtil.getBoolean(request.json(), "extraMapping", false);
            // 普通单映射网络保持首包时延。只有启动探测发现多映射或已经走中转才多收同轮响应。
            boolean collect = extra && (reservation.upgrade != null
                    || (previous != null && previous.type() == NatType.SYMMETRIC));
            var endpoints = NatDetector.sessionEndpoints(reservation.socket,
                    reservation.upgrade == null ? previous : null, ipv6, collect, lan);
            synchronized (P2PSessions.class) {
                if (RESERVED.get(id) != reservation || reservation.socket.isClosed()) return;
                reservation.ready = true;
                reservation.lan = lan != null;
                reservation.extra = extra;
                if (reservation.upgrade != null) reply.add("upgradeOf", request.json().get("upgradeOf"));
                reply.add("nat", endpoints.ipv4().toJson());
                endpoints.appendCandidates(reply, reservation.lan);
            }
            LOGGER.info("[P2P-DIAG] event=endpoint_prepared session={} mapped={} port_changed={} ipv6={}",
                    parseUuid(id), endpoints.available(), previous != null && previous.localPort() != endpoints.ipv4().localPort(),
                    endpoints.ipv6() != null);
        } catch (SocketException e) {
            LOGGER.debug("会话 {} 无法预留 UDP 端口", parseUuid(id));
        } finally {
            // 无法创建 socket 时仍回执，让中心无需等到准备超时。
            if (generation == GENERATION.get() && server.isOpen()) {
                server.send(request.reply(MessageType.P2P_ENDPOINT_EXCHANGE, reply, null));
            }
        }
    }

    private static synchronized void releaseReservation(String id) {
        Reservation reservation = RESERVED.remove(id);
        if (reservation != null) reservation.socket.close();
    }

    /**
     * 处理 P2P_ENDPOINT_EXCHANGE（Netty 事件循环线程 —— 只做解析与预判，
     * 打洞阻塞逻辑丢给 IO 线程）。
     */
    private static void handleEndpointExchange(ControlConnection serverConn, ControlMessage msg, long generation) {
        JsonObject json = msg.json();
        String sessionId = JsonUtil.getString(json, "sessionId", "");
        String peerIp = JsonUtil.getString(json, "ip", "");
        int peerPort = JsonUtil.getInt(json, "port", 0);
        boolean initiator = JsonUtil.getBoolean(json, "initiator", false);
        UUID peerClientId = parseUuid(JsonUtil.getString(json, "peerClientId", ""));

        // 入站字段校验（不可信数据）：非法直接回报失败，不让后续逻辑带病跑
        if (sessionId.isEmpty() || sessionId.length() > MAX_SESSION_ID_CHARS) {
            LOGGER.warn("P2P_ENDPOINT_EXCHANGE 缺失/非法 sessionId，忽略");
            return; // 连 sessionId 都没有，无法回报，只能丢弃
        }
        if (msg.hasRid() && JsonUtil.getBoolean(json, "prepareEndpoint", false)) {
            if (parseUuid(sessionId) != null) {
                ThreadPools.io().execute(() -> prepareEndpoint(serverConn, msg, sessionId, generation));
            }
            return;
        }
        boolean prepared = JsonUtil.getBoolean(json, "sessionEndpoint", false);
        if (json.has("upgradeOf") && !prepared) return;
        boolean passive = prepared && JsonUtil.getBoolean(json, "passive", false);
        boolean ipv6 = prepared && NatDetector.ipv6Enabled() && JsonUtil.getBoolean(json, "ipv6", false);
        InetSocketAddress peer6 = ipv6 ? PunchEndpoints.readIpv6(json) : null;
        InetSocketAddress lan = prepared && lanEnabled() ? PunchEndpoints.readLan(json) : null;
        boolean hasLan = lan != null && PunchEndpoints.samePrivateNetwork(serverConn.localAddress(), lan);
        InetSocketAddress peer4 = PunchEndpoints.mappedIpv4(peerIp, peerPort, serverConn.remoteAddress());
        if (!passive && peer4 == null && peer6 == null && !hasLan) {
            releaseReservation(sessionId);
            LOGGER.warn("[P2P-DIAG] event=punch_skipped session={} peer={} reason=invalid_endpoint",
                    parseUuid(sessionId), peerClientId);
            reportResult(serverConn, sessionId, false);
            return;
        }
        NatType peerNat;
        try {
            peerNat = NatType.valueOf(JsonUtil.getString(json, "natType", NatType.UNKNOWN.name()));
        } catch (IllegalArgumentException e) {
            peerNat = NatType.UNKNOWN; // 容忍未知枚举（跨版本兼容）
        }
        // 所有正式打洞都要校验中心登记的指纹，包含未使用独立端口探测的固定端点。
        String peerFingerprint = KeyFingerprint.normalize(JsonUtil.getString(json, "peerKeyFingerprint", ""));
        if (peerFingerprint == null || peerClientId == null) {
            LOGGER.warn("[P2P-DIAG] event=punch_rejected session={} reason=missing_identity", parseUuid(sessionId));
            releaseReservation(sessionId);
            reportResult(serverConn, sessionId, false);
            return;
        }
        // 启动检测只能近似描述当时的映射，不能否决一次已经取得有效候选的新撮合。
        NatInfo localNat = NodeContext.get().natInfo();
        NatType localType = localNat != null ? localNat.type() : NatType.UNKNOWN;
        if (!prepared && !localType.punchLikely(peerNat)) {
            LOGGER.info("[P2P-DIAG] event=punch_skipped session={} peer={} reason=nat local_nat={} peer_nat={}",
                    parseUuid(sessionId), peerClientId, localType, peerNat);
            reportResult(serverConn, sessionId, false);
            return;
        }

        // 打洞是阻塞流程（最长约 5 秒），转入 IO 线程执行
        final NatType peerNatFinal = peerNat;
        boolean coordinated = !json.has("upgradeOf") && peerClientId != null
                && JsonUtil.getBoolean(json, "relayPreparation", false);
        long started = System.nanoTime();
        ThreadPools.io().execute(() -> {
            Reservation active = null;
            try {
                synchronized (P2PSessions.class) {
                    if (generation != GENERATION.get() || CANCELLED.containsKey(sessionId)
                            || PUNCHES.containsKey(sessionId) || SESSIONS.containsKey(sessionId)
                            || RELAY_CONNECTING.contains(sessionId)) return;
                    if (prepared) {
                        Reservation reservation = RESERVED.remove(sessionId);
                        // 新端绝不在最后一刻另开随机端口。超时或仍在探测中的 socket 直接交给中转兜底。
                        if (reservation == null || !reservation.ready || reservation.socket.isClosed()
                                || (reservation.upgrade != null) != json.has("upgradeOf")
                                || (reservation.upgrade != null && reservation.upgrade != upgradeOf(json))) {
                            if (reservation != null) reservation.socket.close();
                            throw new SocketException("本轮 UDP 端口未就绪");
                        }
                        active = reservation;
                    } else {
                        if (RESERVED.containsKey(sessionId)) return;
                        active = new Reservation(obtainSocket(localNat), null);
                    }
                    PUNCHES.put(sessionId, active);
                }
                // 只使用本次准备协商过的地址类型。所有候选共用同一个端口、接收线程和时限。
                List<InetSocketAddress> candidates = new ArrayList<>(4);
                if (!passive) {
                    if (active.lan && hasLan) candidates.add(lan);
                    if (peer6 != null) candidates.add(peer6);
                    if (peer4 != null) {
                        candidates.add(peer4);
                        int extra = JsonUtil.getInt(json, "extraPort", 0);
                        if (active.extra && extra >= 1024 && extra <= 65535 && extra != peerPort) {
                            candidates.add(new InetSocketAddress(peer4.getAddress(), extra));
                        }
                    }
                    if (candidates.isEmpty()) throw new SocketException("无协商过的有效候选");
                }
                AtomicBoolean peerSeen = new AtomicBoolean();
                if (coordinated) prepareRelay(serverConn, sessionId, peerClientId, peerSeen, active);
                // 复用本会话密钥对：保证 KEY 包里发出的公钥与已上报给服务端的指纹同源
                P2PChannel channel = HolePuncher.punchCandidates(active.socket, candidates, ipv6, sessionId, initiator,
                        sessionKeyPair(), peerFingerprint, () -> peerSeen.set(true));
                if (prepared || coordinated) {
                    // 单侧拿到公钥时，对侧可能尚未收到最后一个 KEY。新版即使禁用中转
                    // 也等双端成功才交付，避免半条通道触发登录或合并。
                    var success = result(sessionId, true);
                    var config = NodeContext.get().config();
                    boolean offered = coordinated && (config == null || config.p2pDirectFallback)
                            && RelayConnector.available();
                    if (offered) success.json().addProperty("directFallback", true);
                    serverConn.request(success).whenComplete((reply, failure) -> {
                        boolean direct = failure == null && reply != null && reply.type() == MessageType.P2P_RESULT
                                && JsonUtil.getBoolean(reply.json(), "direct", false);
                        boolean backup = direct && offered && JsonUtil.getBoolean(reply.json(), "directFallback", false);
                        finishPunch(sessionId, peerClientId, channel, initiator, generation, direct, backup);
                    });
                } else {
                    finishPunch(sessionId, peerClientId, channel, initiator, generation, true, false);
                    reportResult(serverConn, sessionId, true);
                }
            } catch (Exception e) {
                if (active != null) {
                    active.socket.close();
                    if (!PUNCHES.remove(sessionId, active)) return;
                }
                if (generation != GENERATION.get() || CANCELLED.containsKey(sessionId)) return;
                // 打洞超时/密钥协商失败等：失败属打洞常态（对端 NAT 严格），info 级即可
                LOGGER.info("[P2P-DIAG] event=punch_failed session={} peer={} local_nat={} peer_nat={} elapsed_ms={} error={}",
                        parseUuid(sessionId), peerClientId, localType, peerNatFinal,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), e.getClass().getSimpleName());
                reportResult(serverConn, sessionId, false);
            }
        });
    }

    private static void stopPunch(String id) {
        releaseReservation(id);
        Reservation punch = PUNCHES.remove(id);
        if (punch != null) punch.socket.close();
    }

    /** 与 closeAll 串行发布，监听器则在锁外通知。 */
    private static void finishPunch(String id, UUID peer, P2PChannel channel,
                                    boolean initiator, long generation, boolean direct, boolean backup) {
        P2PTransport transport;
        synchronized (P2PSessions.class) {
            Reservation punch = generation == GENERATION.get() ? PUNCHES.remove(id) : null;
            if (punch == null || !direct || !channel.isOpen()) {
                channel.close();
                return;
            }
            if (punch.upgrade != null) {
                // 子会话不进 SESSIONS、不触发新登录，直接交还给原本持有可靠流的中转实例。
                punch.upgrade.attach(punch.socket, channel);
                return;
            }
            if (peer != null) RECENT_RELAY.remove(peer);
            transport = backup && peer != null
                    ? new DirectFallback(channel, () -> reserveRelay(id, peer, generation))
                    : channel;
            put(id, transport);
        }
        if (transport instanceof DirectFallback fallback) fallback.start();
        fireSessionReady(id, peer, transport, initiator);
    }

    /** 已从中转升级至直连的会话在中转重启后重新登记。原传输实例必须仍属于当前世界。 */
    static synchronized CompletableFuture<ControlConnection> renewRelay(String id, RelayClient current) {
        if (SESSIONS.get(id) != current || broker == null || !broker.isOpen() || !current.usingDirect()) {
            return CompletableFuture.failedFuture(new IllegalStateException("已升级的中转会话已失效"));
        }
        return RelayConnector.prepare();
    }

    /** 中转预登记不能成为第二条业务会话。换世界、关闭或同号被替换后，迟到的连接不得挂回。 */
    private static CompletableFuture<P2PTransport> reserveRelay(String id, UUID peer, long generation) {
        P2PTransport original;
        CompletableFuture<ControlConnection> ready;
        synchronized (P2PSessions.class) {
            original = SESSIONS.get(id);
            if (generation != GENERATION.get() || !(original instanceof DirectFallback) || !original.isOpen()) {
                return CompletableFuture.failedFuture(new IllegalStateException("直连会话已结束"));
            }
            ready = RelayConnector.prepare();
        }
        return ready.thenApply(connection -> {
            synchronized (P2PSessions.class) {
                if (generation != GENERATION.get() || original != SESSIONS.get(id)
                        || !original.isOpen() || !connection.isOpen()) {
                    throw new IllegalStateException("备用路径登记期间会话已失效");
                }
                return RelayClient.forDatagrams(connection, NodeContext.get().clientId(), peer, id);
            }
        });
    }

    /** 直连先独享一个重发窗口。预备任务不占用打洞 IO 线程，失败仍走完整 5 秒探测。
     * 新对端等四次探测（约 0/200/600/1400ms）；近期转过中转的等三次。 */
    private static void prepareRelay(ControlConnection server, String id, UUID peer,
                                     AtomicBoolean peerSeen, Reservation punch) {
        long now = System.nanoTime();
        RECENT_RELAY.entrySet().removeIf(entry -> now - entry.getValue() > RECENT_NANOS);
        long delay = RECENT_RELAY.containsKey(peer) ? 750 : 1_600;
        ThreadPools.scheduler().schedule(() -> {
            if (PUNCHES.get(id) != punch || peerSeen.get() || !server.isOpen()) return;
            var prepared = RelayConnector.prepare();
            ThreadPools.scheduler().schedule(() -> prepared.thenAccept(connection -> {
                if (!connection.isOpen() || !server.isOpen() || peerSeen.get() || PUNCHES.get(id) != punch) return;
                ControlMessage offer = result(id, false);
                offer.json().addProperty("relayPrepared", true);
                server.send(offer);
                LOGGER.info("[P2P-DIAG] event=relay_prepared session={} probe_ms={}", parseUuid(id), delay);
            }), delay - 250, TimeUnit.MILLISECONDS);
        }, 250, TimeUnit.MILLISECONDS);
    }

    /**
     * 获取打洞 socket：优先复用 NAT 探测遗留的 socket（NAT 上已有该端口的
     * 映射，NatInfo 上报的 publicPort 才对得上）；已被领取/关闭则按探测时
     * 的本地端口重建，端口被占再退随机端口（此时对锥形 NAT 仍可打通，
     * 只是服务端下发给对端的端口预测不准，成功率下降）。
     */
    private static DatagramSocket obtainSocket(NatInfo localNat) throws SocketException {
        DatagramSocket probe = NatDetector.takeProbeSocket().orElse(null);
        if (probe != null) {
            return probe;
        }
        int preferredPort = localNat != null ? localNat.localPort() : 0;
        if (preferredPort > 0 && preferredPort <= 0xFFFF) {
            try {
                return new DatagramSocket(preferredPort);
            } catch (SocketException e) {
                LOGGER.debug("首选打洞端口已被占用，改用随机端口");
            }
        }
        return new DatagramSocket(0);
    }

    /**
     * 处理 P2P_USE_RELAY（Phase 2 中转降级；Netty 事件循环 —— 建连阻塞逻辑转 io 线程）。
     * <p>
     * 服务端在打洞会话至少一方回报失败且中转可用时向<b>双方</b>下发本消息。
     * 双方各自经 {@link RelayConnector} 的共享中转连接建立 {@link RelayClient}
     * 会话（同 sessionId），随后与直连路径一样触发会话就绪通知。
     * relayAddress 空串 = 服务端兼任中转（RelayConnector 已在 WorldSession
     * 握手后按 HELLO_ACK 配置好端点，这里的字段仅作覆盖）。
     */
    private static void handleUseRelay(ControlConnection server, ControlMessage msg, long generation) {
        JsonObject json = msg.json();
        String sessionId = JsonUtil.getString(json, "sessionId", "");
        UUID peerClientId = parseUuid(JsonUtil.getString(json, "peerClientId", ""));
        // initiator 标记随中转指示下发（撮合的请求方 = 发起方），与直连路径口径一致
        boolean initiator = JsonUtil.getBoolean(json, "initiator", false);
        if (sessionId.isEmpty() || sessionId.length() > MAX_SESSION_ID_CHARS || peerClientId == null) {
            LOGGER.warn("P2P_USE_RELAY 字段非法，忽略");
            return;
        }
        if (JsonUtil.getBoolean(json, "rejected", false)) {
            if (initiator) LISTENERS.forEach(listener -> listener.onSessionFailed(sessionId, peerClientId));
            return;
        }
        String relayAddress = JsonUtil.getString(json, "relayAddress", "");
        int relayPort = JsonUtil.getInt(json, "relayPort", 0);
        long started = System.nanoTime();
        CompletableFuture<ControlConnection> ready;
        synchronized (P2PSessions.class) {
            if (generation != GENERATION.get() || CANCELLED.containsKey(sessionId)
                    || SESSIONS.containsKey(sessionId) || !RELAY_CONNECTING.add(sessionId)) return;
            stopPunch(sessionId);
            if (!relayAddress.isEmpty() && relayPort > 0 && relayPort <= 0xFFFF) {
                RelayConnector.configure(relayAddress, relayPort);
            }
            ready = RelayConnector.prepare();
        }
        // 公钥解析与会话初始化不占 Netty 事件循环。只取已经登记的密钥对，禁止换服后补造。
        var keys = SESSION_KEY_PAIR.get();
        ready.thenAcceptAsync(relayConn -> {
            RelayFrames protection;
            try {
                protection = RelayFrames.establish(keys, msg, initiator);
            } catch (GeneralSecurityException invalid) {
                throw new IllegalStateException("无法建立加密中转", invalid);
            }
            RelayClient transport;
            synchronized (P2PSessions.class) {
                if (generation != GENERATION.get()) return;
                RELAY_CONNECTING.remove(sessionId);
                if (keys != SESSION_KEY_PAIR.get() || CANCELLED.containsKey(sessionId)
                        || !server.isOpen() || !relayConn.isOpen()) {
                    throw new IllegalStateException("中转登记期间会话已结束");
                }
                UUID selfId = NodeContext.get().clientId();
                transport = new RelayClient(relayConn, selfId, peerClientId, sessionId, initiator,
                        upgradeEnabled() && JsonUtil.getBoolean(json, "relayUpgrade", false), protection);
                RECENT_RELAY.put(peerClientId, System.nanoTime());
                put(sessionId, transport);
            }
            fireSessionReady(sessionId, peerClientId, transport, initiator);
            // 若中心要求接待回执，必须在接收传输已经发布到当前会话后回复。
            confirmRelay(server, msg, sessionId, transport.isOpen());
            if (transport.isOpen()) {
                LOGGER.info("[P2P-DIAG] event=relay_ready session={} peer={} initiator={} sealed=true elapsed_ms={}",
                        transport.diagnosticSession(), peerClientId, initiator,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            }
        }, ThreadPools.compute()).exceptionally(e -> {
            synchronized (P2PSessions.class) {
                if (generation != GENERATION.get()) return null;
                RELAY_CONNECTING.remove(sessionId);
            }
            confirmRelay(server, msg, sessionId, false);
            if (initiator) LISTENERS.forEach(listener -> listener.onSessionFailed(sessionId, peerClientId));
            LOGGER.warn("[P2P-DIAG] event=relay_failed session={} peer={} elapsed_ms={} error={}",
                    parseUuid(sessionId), peerClientId, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    e.getClass().getSimpleName());
            return null;
        });
    }

    private static void confirmRelay(ControlConnection server, ControlMessage request, String session, boolean ready) {
        if (!request.hasRid() || !server.isOpen()) return;
        JsonObject ack = new JsonObject();
        ack.addProperty("sessionId", session);
        ack.addProperty("ready", ready);
        server.send(request.reply(MessageType.P2P_USE_RELAY, ack, null));
    }

    // ------------------------------------------------------------ 密钥对与指纹上报

    /**
     * 取本次控制会话的 X25519 密钥对（首次调用生成，之后复用同一个实例）。
     * <p>
     * 并发安全：CAS 竞争失败方返回已发布的那一把 —— 保证"上报指纹"与"打洞发包"
     * 观察到的必定是同一份密钥，绝不出现两把密钥各自被当成会话密钥的情况。
     * 包级可见：单测可直接验证"上报指纹与打洞公钥同源"。
     *
     * @throws GeneralSecurityException JDK 不支持 X25519（理论不可达）
     */
    static KeyPair sessionKeyPair() throws GeneralSecurityException {
        KeyPair existing = SESSION_KEY_PAIR.get();
        if (existing != null) {
            return existing;
        }
        KeyPair fresh = SessionCrypto.generateKeyPair();
        if (SESSION_KEY_PAIR.compareAndSet(null, fresh)) {
            return fresh;
        }
        return SESSION_KEY_PAIR.get();
    }

    /**
     * 上报本方公钥指纹（{@link MessageType#P2P_KEY_REPORT}）。幂等：会话建立时主动上报一次，
     * 收到 {@link MessageType#P2P_KEY_REQUEST} 时可重复上报（服务端按 clientId 覆盖登记）。
     * <p>
     * json 里的 clientId 只作服务端日志对照：服务端身份一律以 HELLO 锚定的连接身份为准，
     * 因此即便有人伪造本端的 clientId 上报，也改不了别人名下的指纹。
     */
    private static void reportOwnFingerprint(ControlConnection serverConn) {
        if (serverConn == null) {
            return;
        }
        byte[] publicKey;
        try {
            publicKey = SessionCrypto.encodePublicKey(sessionKeyPair());
        } catch (GeneralSecurityException e) {
            LOGGER.error("生成 P2P 会话密钥对失败，无法登记直连与中转所需的公钥", e);
            return;
        }
        JsonObject json = new JsonObject();
        UUID selfId = NodeContext.get().clientId();
        json.addProperty("clientId", selfId != null ? selfId.toString() : "");
        json.addProperty("fingerprint", KeyFingerprint.ofEncoded(publicKey));
        json.addProperty("relayPreparation", true);
        json.addProperty("relayBarrier", true);
        json.addProperty("sessionEndpoint", true);
        if (upgradeEnabled()) json.addProperty("relayUpgrade", true);
        if (lanEnabled()) json.addProperty("lan", true);
        json.addProperty("extraMapping", true);
        if (NatDetector.ipv6Enabled()) json.addProperty("ipv6", true);
        NatInfo nat = NodeContext.get().natInfo();
        if (nat != null && nat.publicPort() > 0) json.add("nat", nat.toJson());
        try {
            serverConn.send(ControlMessage.of(MessageType.P2P_KEY_REPORT, json, publicKey));
            LOGGER.debug("已上报 P2P 公钥指纹");
        } catch (Exception e) {
            LOGGER.warn("P2P 公钥指纹上报失败（服务端将按需索要）", e);
        }
    }

    /** 防御性 UUID 解析：null / 格式非法返回 null 而非抛异常。 */
    static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ControlMessage result(String sessionId, boolean success) {
        JsonObject json = new JsonObject();
        json.addProperty("sessionId", sessionId);
        json.addProperty("success", success);
        return ControlMessage.of(MessageType.P2P_RESULT, json);
    }

    /** 回报打洞结果（P2P_RESULT），服务端据此决定是否启用中转降级。 */
    private static void reportResult(ControlConnection serverConn, String sessionId, boolean success) {
        try {
            serverConn.send(result(sessionId, success));
        } catch (Exception e) {
            LOGGER.warn("会话 {} P2P_RESULT 回报失败", sessionId, e);
        }
    }
}
