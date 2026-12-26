package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.p2p.NatInfo;
import imsng.player_to_player.p2p.P2PKeyGate;
import imsng.player_to_player.p2p.PunchEndpoints;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * P2P 打洞协助处理器（服务端"信令面"，DESIGN.md 第 7 节打洞流程的服务端部分）。
 * <p>
 * 规范：中转服务端/服务端辅助 p2p 打洞 —— A、B 均与服务端保持控制连接，
 * 服务端向双方交换对方的公网 endpoint（P2P_ENDPOINT_EXCHANGE），
 * 双方随后同时向对方 endpoint 发 UDP 探测完成打洞。
 * <ul>
 *   <li>{@code P2P_CONNECT_REQUEST}（json: targetClientId）：请求方希望与目标客户端
 *       建立 P2P。服务端查 {@link HelloHandler} 的在线映射，目标不在线回 ERROR；
 *       否则生成 sessionId，<b>等双方公钥指纹就绪</b>（必要时先按需索要，见下）
 *       再向<b>双方</b>各发一条 P2P_ENDPOINT_EXCHANGE，内容是<b>对方</b>的 NAT 观测
 *       ip/port/natType 与公钥指纹；请求方 initiator=true
 *       （双方需要知道谁先发探测包，避免探测风暴且便于日志排查）。</li>
 *   <li>{@code P2P_RESULT}（json: sessionId, success）：打洞结果回报。
 *       双方公钥上报均声明 relayPreparation 且启用中转时才开启协商。此时可选
 *       relayPrepared 表示中转已连接但 UDP 仍在探测，中心收齐两份才提前降级。
 *       直连成功的双方等待中心通过同一请求号返回 direct 决定后才使用 UDP。
 *       <b>Phase 2 中转降级</b>（规范"打洞不成功的情况下由中转服务器负责中转"）：
 *       任一方回报失败且中转可用（{@link HelloHandler#appendRelayInfo} 同一套端点
 *       口径）时，向<b>双方</b>下发 {@link MessageType#P2P_USE_RELAY}，双方各自
 *       与中转端建立同 sessionId 的 RELAY_FORWARD 会话。中转不可用时通知支持
 *       拒绝回执的发起方结束等待。</li>
 * </ul>
 * <p>
 * 会话跟踪表按 sessionId 记录撮合双方，供结果回报关联；条目在"双方均成功 /
 * 已指示中转 / 超龄"时移除（超龄由后续请求顺带惰性清理，避免额外定时器）。
 * <p>
 * <b>公钥指纹绑定（Phase 2 收口，消除 UDP 中间人）</b>：
 * <ul>
 *   <li>客户端在控制会话建立后主动上报 {@link MessageType#P2P_KEY_REPORT}
 *       （指纹 = 其 X25519 公钥的 SHA-256 hex，见 {@code p2p.KeyFingerprint}）；
 *       本类按 clientId 登记进 {@link P2PKeyGate#SERVER} —— <b>身份以 HELLO 锚定的
 *       连接身份为准</b>，json 里的 clientId 只作日志对照（否则谁都能替别人登记指纹）；</li>
 *   <li>撮合时双方指纹都已就绪 → 立即下发 endpoint，并在各自的消息里带上
 *       <b>对方</b>的 {@code peerKeyFingerprint}；任一方缺失 → 先发
 *       {@link MessageType#P2P_KEY_REQUEST} 按需索要，等上报到达再下发
 *       （"未就绪 → 索取 → 下发"这段纯逻辑在 {@link P2PKeyGate} 里，可脱离 Netty 单测）；</li>
 *   <li>等待 {@value #KEY_WAIT_TIMEOUT_MILLIS} 毫秒仍缺少指纹，通知请求端本次撮合失败。</li>
 * </ul>
 * <p>
 * 线程模型：全部在 Netty 事件循环上完成（纯内存查表 + 发消息，无阻塞）；
 * 唯一例外是超时兜底，由一个 {@code ThreadPools.scheduler()} 的一次性任务触发
 * （任务体只做"取出超时项并下发"的轻量操作）。
 */
public final class P2PBrokerHandlers {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/p2p-broker");

    /** 打洞会话条目的最长存活（毫秒）：超龄视为流程已死，惰性清理。 */
    private static final long SESSION_MAX_AGE_MILLIS = 120_000;

    /**
     * 撮合时等待双方指纹上报的上限（毫秒）：到点复查，并结束仍缺少指纹的撮合。
     * <p>
     * 取值理由：指纹上报是"控制连接上的一次往返 + 客户端一次密钥对生成"，正常在毫秒级；
     * 3 秒已覆盖极端网络抖动，又不会让打洞失败判定（上层 5 秒打洞超时 + 中转降级）
     * 明显变慢。超时可以重新发起撮合，不能省略身份检查。
     */
    private static final long KEY_WAIT_TIMEOUT_MILLIS = 3_000;

    /** 双端并行探测，各自最多约 700ms，另给排队、控制通道往返留出余量。 */
    private static final long ENDPOINT_WAIT_MILLIS = 2_000;

    /** 服务端侧指纹表 + 待定撮合门控（纯逻辑类）；身份生命周期由 HelloHandler 挂钩清理。 */
    private static final P2PKeyGate KEY_GATE = P2PKeyGate.SERVER;

    /** 一次打洞撮合的跟踪状态。 */
    private static final class PunchSession {
        final UUID requester, target;
        final ControlConnection first, second;
        final long createdAtMillis = System.currentTimeMillis();
        final JsonObject relayInfo = new JsonObject();
        final GlobalConfig config;
        /** 仅后台升级有父会话。业务撮合号保持不变，子轮次独立生成密钥派生用的随机 UUID。 */
        final UUID upgradeOf;
        final int attempt;
        final java.util.Set<UUID> offers = new java.util.HashSet<>();
        final Map<UUID, ControlMessage> successes = new java.util.HashMap<>();
        // 只信双方本次成功请求的能力。不能用一次旧的撮合结果替当前连接决定是否预备中转。
        final java.util.Set<UUID> backups = new java.util.HashSet<>();
        volatile boolean relayPreparation;
        // 固定到本次撮合选出的公钥副本，不能在打洞超时后临时改用重登者的公钥。
        volatile byte[] requesterKey;
        volatile byte[] targetKey;

        PunchSession(ControlConnection first, ControlConnection second, GlobalConfig config) {
            this(first, second, config, null, 0);
        }

        PunchSession(ControlConnection first, ControlConnection second, GlobalConfig config,
                     UUID upgradeOf, int attempt) {
            this.first = first;
            this.second = second;
            requester = first.peerId();
            target = second.peerId();
            this.config = config;
            this.upgradeOf = upgradeOf;
            this.attempt = attempt;
            if (upgradeOf == null) HelloHandler.appendRelayInfo(config, relayInfo);
        }

        boolean canUpgrade() {
            return config.p2pRelayUpgrade && KEY_GATE.supportsUpgrade(requester) && KEY_GATE.supportsUpgrade(target);
        }

        boolean allowLan() {
            return config.p2pLan && KEY_GATE.supportsLan(requester) && KEY_GATE.supportsLan(target)
                    && PunchEndpoints.possibleLan(first.remoteAddress(), second.remoteAddress());
        }

        boolean active() {
            return first == HelloHandler.connectionOf(requester) && second == HelloHandler.connectionOf(target)
                    && first.isOpen() && second.isOpen();
        }
    }

    /** 活跃打洞会话：sessionId → 跟踪状态。 */
    private static final Map<UUID, PunchSession> SESSIONS = new ConcurrentHashMap<>();

    private P2PBrokerHandlers() {
    }

    /** 把打洞协助处理器挂到控制服务器的分发表上。 */
    public static void register(HandlerRegistry reg, GlobalConfig config) {
        reg.on(MessageType.P2P_CONNECT_REQUEST, (conn, msg) -> handleConnectRequest(conn, msg, config));
        reg.on(MessageType.P2P_RESULT, P2PBrokerHandlers::handleResult);
        // 公钥指纹上报（Phase 2 收口）：登记指纹，并把因此齐备的撮合立即下发
        reg.on(MessageType.P2P_KEY_REPORT, P2PBrokerHandlers::handleKeyReport);
    }

    /** P2P_CONNECT_REQUEST：撮合双方，交换公网 endpoint。 */
    private static void handleConnectRequest(ControlConnection connection, ControlMessage message, GlobalConfig config) {
        purgeStaleSessions();

        // 请求方必须已完成 HELLO 握手（peerId 已设置），否则视为非法请求
        UUID requesterId = connection.peerId();
        if (requesterId == null) {
            sendError(connection, message, "尚未完成握手");
            return;
        }

        UUID targetId;
        try {
            targetId = UUID.fromString(JsonUtil.getString(message.json(), "targetClientId", ""));
        } catch (IllegalArgumentException e) {
            sendError(connection, message, "targetClientId 非法");
            return;
        }
        if (targetId.equals(requesterId)) {
            sendError(connection, message, "不能与自己建立 P2P");
            return;
        }

        ControlConnection targetConn = HelloHandler.connectionOf(targetId);
        if (targetConn == null || !targetConn.isResponsive()) {
            sendError(connection, message, "目标客户端不在线: " + targetId);
            return;
        }

        // 会话号标识这一次打洞尝试：双方 P2P_RESULT 回报与中转降级都用它关联
        UUID sessionId = UUID.randomUUID();
        SESSIONS.put(sessionId, new PunchSession(connection, targetConn, config));
        // v6：先回传本次撮合号，再开始下发端点。调用方据此区分同一 peer 的
        // 游戏预连接与预同步，防止两个 ReliableChannel 同时认领同一 transport。
        JsonObject accepted = new JsonObject();
        accepted.addProperty("sessionId", sessionId.toString());
        connection.send(message.reply(MessageType.P2P_CONNECT_REQUEST, accepted, null));

        // ---- 指纹门控：双方指纹齐备才下发；缺失先索要，超时则拒绝（见类 Javadoc）----
        // 先冲刷一次超时项：定时器万一被调度线程挤住，新请求也能把旧撮合推进下去
        long now = System.currentTimeMillis();
        deliverExpired(now);
        P2PKeyGate.Pending pending = new P2PKeyGate.Pending(
                sessionId, requesterId, targetId, now + KEY_WAIT_TIMEOUT_MILLIS);
        List<UUID> missingFingerprints = KEY_GATE.open(pending);
        if (missingFingerprints.isEmpty()) {
            // 双方指纹已就绪：立即下发。complete() 成功才算"认领"本次撮合 ——
            // 并发的指纹上报回调可能已先把它领走（那它就已经下发过了），此处不得重复
            P2PKeyGate.Pending claimed = KEY_GATE.complete(sessionId);
            if (claimed != null) {
                deliverExchange(claimed, false);
            }
        } else {
            for (UUID clientId : missingFingerprints) {
                sendKeyRequest(clientId);
            }
            // 竞态兜底：指纹可能恰好在本线程"读指纹表"与"发出索要"之间到达；
            // 那次上报的回调若跑在待定撮合登记之前就会漏掉本次，这里再领一次补齐。
            // takeReady 是"取出即移除"，与上面的 complete 互斥，不会重复下发。
            for (P2PKeyGate.Pending ready : KEY_GATE.takeReady()) {
                deliverExchange(ready, false);
            }
            // 超时兜底：客户端不支持指纹上报 / 上报帧丢失 / 上报来自已断连连接时，
            // 撮合不能在"等指纹"里永久停住 —— 3 秒后复核并通知结果
            scheduleKeyTimeout(sessionId);
        }

        LOGGER.info("[P2P-DIAG] event=broker_match session={} requester={} target={} missing_fingerprints={}",
                sessionId, requesterId, targetId, missingFingerprints.size());
    }

    /**
     * 组装 P2P_ENDPOINT_EXCHANGE：告诉收信方"对方"是谁、公网 endpoint 在哪、
     * NAT 类型如何（收信方据此判断打洞策略，见 NatType.punchLikely）。
     *
     * @param peerKeyFingerprint 已经确认的<b>对方</b>公钥指纹（64 位 hex）
     */
    private static ControlMessage exchangeMessage(UUID sessionId, UUID peerClientId,
                                                  NatInfo peerNat, boolean initiator,
                                                  String peerKeyFingerprint, boolean relayPreparation) {
        JsonObject json = new JsonObject();
        json.addProperty("sessionId", sessionId.toString());
        json.addProperty("peerClientId", peerClientId.toString());
        json.addProperty("ip", peerNat.publicIp());
        json.addProperty("port", peerNat.publicPort());
        json.addProperty("natType", peerNat.type().name());
        if (relayPreparation) json.addProperty("relayPreparation", true);
        json.addProperty("initiator", initiator);
        json.addProperty("peerKeyFingerprint", peerKeyFingerprint);
        return ControlMessage.of(MessageType.P2P_ENDPOINT_EXCHANGE, json);
    }

    /**
     * 预备通知只表示“本端无 UDP 进展且共享连接可用”。两方均预备才提前转中转。
     * 任一端已成功就等对端正式结果，普通打洞失败仍按既有策略立即降级。
     * 不同玩家在两个 Netty 线程上回报，必须在同一撮合锁内作出唯一决定。
     */
    private static void handleResult(ControlConnection connection, ControlMessage message) {
        UUID sessionId;
        try {
            sessionId = UUID.fromString(JsonUtil.getString(message.json(), "sessionId", ""));
        } catch (IllegalArgumentException invalid) {
            return;
        }
        PunchSession session = SESSIONS.get(sessionId);
        if (session == null || (connection != session.first && connection != session.second)) {
            confirm(connection, message, false);
            return;
        }
        UUID reporter = connection.peerId();
        boolean offer = JsonUtil.getBoolean(message.json(), "relayPrepared", false);
        boolean success = JsonUtil.getBoolean(message.json(), "success", false);
        synchronized (session) {
            if (SESSIONS.get(sessionId) != session || !session.active()) {
                confirm(connection, message, false);
                return;
            }
            if (offer) {
                if (!session.relayPreparation || !session.successes.isEmpty()) return;
                session.offers.add(reporter);
                if (session.offers.size() < 2) return;
            } else {
                LOGGER.info("[P2P-DIAG] event=broker_result session={} client={} success={}",
                        sessionId, reporter, success);
                if (success) {
                    // 只保留关联号，不把入站消息中无关的二进制附件留在待定表中。
                    var first = session.successes.putIfAbsent(reporter, message.reply(MessageType.P2P_RESULT, null, null));
                    if (first == null && message.hasRid() && JsonUtil.getBoolean(message.json(), "directFallback", false)) {
                        session.backups.add(reporter);
                    }
                    if (session.successes.size() < 2) return;
                }
            }
            SESSIONS.remove(sessionId, session);
            boolean direct = !offer && success;
            // 中转升级的子会话已经有父连接，不应再开一条反向备用流。
            boolean backup = direct && session.upgradeOf == null && session.relayPreparation
                    && session.config.p2pDirectFallback && session.backups.size() == 2;
            confirm(session.first, session.successes.get(session.requester), direct, backup);
            confirm(session.second, session.successes.get(session.target), direct, backup);
            if (session.upgradeOf != null) {
                // 仅汇总本次握手。客户端还要验证加密数据能往返，不能把这条记录混入首次直连率。
                LOGGER.info("[P2P-DIAG] event=broker_upgrade session={} probe={} attempt={} handshake={}",
                        session.upgradeOf, sessionId, session.attempt, direct);
                if (!direct) scheduleUpgrade(session.upgradeOf, session);
                return;
            }
            if (direct) {
                // 每个撮合只记录一次，避免把客户端单向握手成功、重复回报当成直连成功。
                LOGGER.info("[P2P-DIAG] event=broker_direct session={}", sessionId);
                return;
            }
        }
        if (JsonUtil.getInt(session.relayInfo, "relayPort", 0) <= 0) {
            LOGGER.warn("[P2P-DIAG] event=broker_failed session={} reason=relay_unavailable", sessionId);
            // 旧客户端不认识 rejected，收到通知会尝试连接不存在的中转，必须按能力下发。
            if (KEY_GATE.supportsRelayBarrier(session.requester)) {
                var rejected = useRelay(session.target, sessionId, session.relayInfo, true);
                rejected.json().addProperty("rejected", true);
                session.first.send(rejected);
            }
            return;
        }
        if (session.requesterKey == null || session.targetKey == null) {
            // 只有指纹无法建立首次中转的加密通道。失败通知不含任何可供业务发送的公钥。
            var rejected = useRelay(session.target, sessionId, session.relayInfo, true);
            rejected.json().addProperty("rejected", true);
            session.first.send(rejected);
            LOGGER.warn("[P2P-DIAG] event=broker_failed session={} reason=relay_key_unavailable", sessionId);
            return;
        }
        UUID context = UUID.randomUUID();
        var host = protectedRelay(session.requester, sessionId, session.relayInfo, false, context, session.requesterKey);
        var dialer = protectedRelay(session.target, sessionId, session.relayInfo, true, context, session.targetKey);
        boolean upgrade = session.canUpgrade();
        if (upgrade) {
            host.json().addProperty("relayUpgrade", true);
            dialer.json().addProperty("relayUpgrade", true);
        }
        if (KEY_GATE.supportsRelayBarrier(session.target)) {
            // 预备连接只说明 TCP 已建立。接待方完成登记并挂好会话后再让发起方写首帧。
            // 只在当前控制连接上确认，重连后到达的旧 ACK 不能为新会话放行。
            session.second.request(host).whenComplete((reply, failure) -> {
                if (HelloHandler.connectionOf(session.requester) != session.first || !session.first.isOpen()) return;
                if (session.active() && failure == null && relayReady(reply, sessionId)) {
                    if (upgrade) {
                        // 发起方照常发布传输并开始游戏。只有收到第二份登记回执才排后台重试。
                        session.first.request(dialer).thenAccept(ack -> {
                            if (relayReady(ack, sessionId)) scheduleUpgrade(sessionId, session);
                        });
                        return;
                    }
                    session.first.send(dialer);
                } else {
                    LOGGER.warn("[P2P-DIAG] event=broker_failed session={} reason=relay_host_unconfirmed", sessionId);
                    if (KEY_GATE.supportsRelayBarrier(session.requester)) {
                        dialer.json().addProperty("rejected", true);
                        session.first.send(dialer);
                    }
                }
            });
        } else {
            // 旧客户端不认识带号登记回执。保持原有双端通知顺序语义。
            session.second.send(host);
            session.first.send(dialer);
        }
        LOGGER.info("[P2P-DIAG] event=broker_relay session={} requester={} target={} early={}",
                sessionId, session.requester, session.target, offer);
    }

    private static boolean relayReady(ControlMessage reply, UUID id) {
        return reply != null && reply.type() == MessageType.P2P_USE_RELAY
                && id.toString().equals(JsonUtil.getString(reply.json(), "sessionId", ""))
                && JsonUtil.getBoolean(reply.json(), "ready", false);
    }

    /**
     * 中转就绪 3 秒后再做一次完整打洞，握手失败则退避 20 秒补最后一次。
     * 不按玩家保留长期定时器。任务只认原来的控制连接，重登、撤回能力或指纹丢失都停止。
     */
    private static void scheduleUpgrade(UUID parent, PunchSession previous) {
        if (previous.attempt >= 2 || !previous.canUpgrade()) return;
        var probe = new PunchSession(previous.first, previous.second, previous.config, parent, previous.attempt + 1);
        ThreadPools.scheduler().schedule(() -> {
            if (!probe.active() || !probe.canUpgrade()) return;
            UUID id = UUID.randomUUID();
            SESSIONS.put(id, probe);
            // 即使一端失联且没有后续新撮合，也要及时否决单端成功并清除关联。
            ThreadPools.scheduler().schedule(() -> {
                synchronized (probe) {
                    if (!SESSIONS.remove(id, probe)) return;
                    confirm(probe.first, probe.successes.get(probe.requester), false);
                    confirm(probe.second, probe.successes.get(probe.target), false);
                }
            }, 10, TimeUnit.SECONDS);
            deliverExchange(new P2PKeyGate.Pending(id, probe.requester, probe.target, 0), false);
        }, probe.attempt == 1 ? 3 : 20, TimeUnit.SECONDS);
    }

    /** 仅新端在协商直连时带请求号。旧版单向回报不需要新的响应处理器。 */
    private static void confirm(ControlConnection connection, ControlMessage message, boolean direct) {
        confirm(connection, message, direct, false);
    }

    private static void confirm(ControlConnection connection, ControlMessage message, boolean direct, boolean backup) {
        if (message == null || !message.hasRid()) return;
        JsonObject json = new JsonObject();
        json.addProperty("direct", direct);
        if (backup) json.addProperty("directFallback", true);
        connection.send(message.reply(MessageType.P2P_RESULT, json, null));
    }

    /** 始终用最初的两条控制连接，玩家重连后不能把旧会话的中转通知送给新实例。 */
    private static ControlMessage useRelay(UUID peer, UUID sessionId,
                                     JsonObject relayInfo, boolean initiator) {
        JsonObject json = new JsonObject();
        json.addProperty("sessionId", sessionId.toString());
        json.addProperty("peerClientId", peer.toString());
        json.addProperty("initiator", initiator);
        json.addProperty("relayAddress", JsonUtil.getString(relayInfo, "relayAddress", ""));
        json.addProperty("relayPort", JsonUtil.getInt(relayInfo, "relayPort", 0));
        return ControlMessage.of(MessageType.P2P_USE_RELAY, json);
    }

    /** 仅转交对端登记的公钥。使用独立于同次 UDP 尝试的新上下文，业务会话号仍用于路由。 */
    private static ControlMessage protectedRelay(UUID peer, UUID sessionId, JsonObject relayInfo,
                                                 boolean initiator, UUID context, byte[] key) {
        JsonObject json = useRelay(peer, sessionId, relayInfo, initiator).json();
        json.addProperty("relayContext", context.toString());
        json.addProperty("peerKeyFingerprint", imsng.player_to_player.p2p.KeyFingerprint.ofEncoded(key));
        return ControlMessage.of(MessageType.P2P_USE_RELAY, json, key);
    }

    // ------------------------------------------------------------ 公钥指纹门控

    /**
     * P2P_KEY_REPORT：登记客户端公钥指纹，并把"因此齐备"的待定撮合立即下发。
     * <p>
     * <b>身份只认 HELLO 锚定的连接身份</b>（{@link ControlConnection#peerId()}）：
     * json 里的 clientId 仅作日志对照，与连接身份不符一律拒绝 —— 否则任何人都能
     * 替别人登记指纹，整个指纹绑定就失去意义。
     */
    private static void handleKeyReport(ControlConnection connection, ControlMessage message) {
        UUID clientId = connection.peerId();
        if (clientId == null) {
            LOGGER.warn("未完成握手的连接上报 P2P 公钥指纹，忽略");
            return;
        }
        String claimed = JsonUtil.getString(message.json(), "clientId", "");
        if (!claimed.isEmpty() && !claimed.equals(clientId.toString())) {
            // 只记长度、不回显客户端可控的长串（防日志注入/刷屏）
            LOGGER.warn("P2P 公钥指纹上报身份不符（连接身份 {}，声称 clientId 长度 {}），拒绝",
                    clientId, claimed.length());
            return;
        }
        if (!HelloHandler.withCurrentSession(connection, () -> KEY_GATE.reportCapabilities(clientId, message.json(), message.binary()))) {
            LOGGER.warn("P2P 公钥或指纹无效（指纹长度 {}），忽略: client={}",
                    JsonUtil.getString(message.json(), "fingerprint", "").length(), clientId);
            return;
        }
        if (message.json().has("nat") && message.json().get("nat").isJsonObject()) {
            HelloHandler.updateNat(connection, NatInfo.fromJson(message.json().getAsJsonObject("nat")));
        }
        LOGGER.debug("客户端 {} 已上报 P2P 公钥指纹", clientId);
        // 指纹齐备的撮合立即下发（takeReady 取出即移除，与超时定时器互斥，不会重复）
        for (P2PKeyGate.Pending ready : KEY_GATE.takeReady()) {
            deliverExchange(ready, false);
        }
    }

    /** 向缺失指纹的一方索要：{@link MessageType#P2P_KEY_REQUEST} 无字段，客户端以 P2P_KEY_REPORT 回应。 */
    private static void sendKeyRequest(UUID clientId) {
        ControlConnection conn = HelloHandler.connectionOf(clientId);
        if (conn == null || !conn.isOpen()) {
            LOGGER.warn("P2P_KEY_REQUEST 无法送达（已离线）: {}", clientId);
            return;
        }
        conn.send(ControlMessage.of(MessageType.P2P_KEY_REQUEST));
        LOGGER.debug("撮合指纹未就绪，已向客户端 {} 索要公钥指纹", clientId);
    }

    /**
     * 一次性超时兜底：{@value #KEY_WAIT_TIMEOUT_MILLIS} 毫秒后冲刷到点仍未齐备的撮合。
     * <p>
     * 不保存 {@code ScheduledFuture} 也不取消：任务体只做一次"领取超时项"的原子操作，
     * 撮合若已正常下发则什么都领不到（幂等），省掉一份需要维护的定时器句柄。
     */
    private static void scheduleKeyTimeout(UUID sessionId) {
        ThreadPools.scheduler().schedule(() -> {
            try {
                deliverExpired(System.currentTimeMillis());
            } catch (Exception e) {
                // 定时任务必须自吞异常：抛出去会让调度线程上的后续任务静默失效
                LOGGER.warn("撮合 {} 的指纹超时兜底异常", sessionId, e);
            }
        }, KEY_WAIT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * 领取所有已过指纹等待截止时刻的待定撮合，交由统一的下发路径复查身份。
     * <p>
     * 触发路径有两条且都是幂等的：本次撮合自己的定时任务，以及任意新的
     * P2P_CONNECT_REQUEST（防止调度线程被挤住时撮合无限期悬挂）。
     */
    private static void deliverExpired(long nowMillis) {
        for (P2PKeyGate.Pending expired : KEY_GATE.takeExpired(nowMillis)) {
            LOGGER.warn("撮合指纹等待超时 {}ms，复查登记: session={} 请求方={} 目标={}",
                    KEY_WAIT_TIMEOUT_MILLIS, expired.sessionId(),
                    expired.requester(), expired.target());
            deliverExchange(expired, true);
        }
    }

    /**
     * 向撮合双方各下发一条 endpoint（各自携带<b>对方</b>的指纹）。
     * <p>
     * 调用前必须已"认领"该撮合（{@link P2PKeyGate#takeReady()} /
     * {@link P2PKeyGate#takeExpired(long)} / {@link P2PKeyGate#complete(UUID)} 之一），
     * 取出即移除的语义保证每个撮合只下发一次。
     *
     * @param degraded 是否由超时检查触发
     */
    private static void deliverExchange(P2PKeyGate.Pending pending, boolean degraded) {
        UUID sessionId = pending.sessionId();
        ControlConnection requesterConn = HelloHandler.connectionOf(pending.requester());
        ControlConnection targetConn = HelloHandler.connectionOf(pending.target());
        boolean requesterOnline = requesterConn != null && requesterConn.isOpen();
        boolean targetOnline = targetConn != null && targetConn.isOpen();
        PunchSession session = SESSIONS.get(sessionId);
        if (session == null || !session.active()) {
            // 等待指纹期间一方掉线：撮合不可能开始，收回结果跟踪条目即可（对端会自行超时）
            LOGGER.warn("撮合 {} 下发取消：一方已离线（请求方在线={} 目标在线={}）",
                    sessionId, requesterOnline, targetOnline);
            SESSIONS.remove(sessionId);
            return;
        }
        String requesterFingerprint = KEY_GATE.fingerprintOf(pending.requester());
        String targetFingerprint = KEY_GATE.fingerprintOf(pending.target());
        if (requesterFingerprint == null || targetFingerprint == null) {
            if (SESSIONS.remove(sessionId, session) && session.upgradeOf == null && session.active()) {
                var refusal = useRelay(session.target, sessionId, session.relayInfo, true);
                refusal.json().addProperty("rejected", true);
                session.first.send(refusal);
                LOGGER.warn("[P2P-DIAG] event=broker_failed session={} reason=missing_identity", sessionId);
            }
            return;
        }
        session.requesterKey = KEY_GATE.relayKeyFor(pending.requester(), requesterFingerprint);
        session.targetKey = KEY_GATE.relayKeyFor(pending.target(), targetFingerprint);
        int port = JsonUtil.getInt(session.relayInfo, "relayPort", 0);
        session.relayPreparation = port > 0 && port <= 65535
                && KEY_GATE.supportsRelayPreparation(pending.requester())
                && KEY_GATE.supportsRelayPreparation(pending.target());
        // 预同步和游戏隧道可以同时建连，两个 socket 即使属于同一玩家也可能有不同映射。
        // 双方都支持时，先取本轮端点再一起放行。混用旧端时保留原来的单次通知。
        if (KEY_GATE.supportsSessionEndpoint(session.requester)
                && KEY_GATE.supportsSessionEndpoint(session.target)) {
            // 中心的控制连接本身可以走 IPv4，双栈探测只在三方都允许的撮合中启用。
            boolean ipv6 = session.config.p2pIpv6 && KEY_GATE.supportsIpv6(session.requester)
                    && KEY_GATE.supportsIpv6(session.target);
            var first = prepareEndpoint(session.first, session, sessionId, ipv6);
            var second = prepareEndpoint(session.second, session, sessionId, ipv6);
            first.thenAcceptBoth(second, (a, b) -> {
                if (SESSIONS.get(sessionId) != session || !session.active()
                        || (session.upgradeOf != null && (a == PunchEndpoints.EMPTY || b == PunchEndpoints.EMPTY
                        || !session.canUpgrade()))) {
                    SESSIONS.remove(sessionId, session);
                    return;
                }
                // 临时地址只给本次撮合使用，绝不写入按玩家索引的 HELLO 表。
                sendExchange(sessionId, session, a, b, requesterFingerprint, targetFingerprint, true);
            });
        } else {
            if (session.upgradeOf != null) {
                SESSIONS.remove(sessionId, session);
                return; // 后台升级绝不降为无指纹的单次通知。
            }
            sendExchange(sessionId, session, new PunchEndpoints(HelloHandler.natOf(session.requester), null),
                    new PunchEndpoints(HelloHandler.natOf(session.target), null),
                    requesterFingerprint, targetFingerprint, false);
        }
        LOGGER.debug("P2P 撮合下发: session={} 请求方={} 目标={} 超时复查={}",
                sessionId, pending.requester(), pending.target(), degraded);
    }

    /**
     * 复用控制通道的请求号，把响应绑定到指定连接和请求。只保留解码后的短字段，
     * 错误、超时或会话号不匹配都视为没有可用映射，不将旧端口冒充新 socket 的地址。
     */
    private static CompletableFuture<PunchEndpoints> prepareEndpoint(ControlConnection connection, PunchSession session,
                                                                     UUID id, boolean ipv6) {
        var json = new JsonObject();
        json.addProperty("sessionId", id.toString());
        json.addProperty("prepareEndpoint", true);
        boolean lan = session.allowLan();
        boolean extra = KEY_GATE.supportsExtraMapping(session.requester) && KEY_GATE.supportsExtraMapping(session.target);
        if (lan) json.addProperty("lan", true);
        if (extra) json.addProperty("extraMapping", true);
        if (session.upgradeOf != null) {
            boolean initiator = connection == session.first;
            json.addProperty("upgradeOf", session.upgradeOf.toString());
            json.addProperty("peerClientId", (initiator ? session.target : session.requester).toString());
            json.addProperty("initiator", initiator);
        }
        if (ipv6) json.addProperty("ipv6", true);
        return connection.request(ControlMessage.of(MessageType.P2P_ENDPOINT_EXCHANGE, json))
                .thenApply(reply -> {
                    var body = reply.json();
                    if (reply.type() != MessageType.P2P_ENDPOINT_EXCHANGE
                            || !id.toString().equals(JsonUtil.getString(body, "sessionId", ""))) return PunchEndpoints.EMPTY;
                    if (session.upgradeOf != null && !session.upgradeOf.toString().equals(
                            JsonUtil.getString(body, "upgradeOf", ""))) return PunchEndpoints.EMPTY;
                    var nat = body.has("nat") && body.get("nat").isJsonObject()
                            ? NatInfo.fromJson(body.getAsJsonObject("nat")) : NatInfo.UNKNOWN;
                    // STUN 失败也要保留当前 socket 的本地端口供局域网校验，不能转发未经校验的公网字段。
                    if (PunchEndpoints.mappedIpv4(nat.publicIp(), nat.publicPort(), connection.remoteAddress()) == null) {
                        nat = new NatInfo(NatInfo.UNKNOWN.type(), "", 0, nat.localPort());
                    }
                    return new PunchEndpoints(nat, ipv6 ? PunchEndpoints.readIpv6(body) : null,
                            extra ? JsonUtil.getInt(body, "extraPort", 0) : 0, lan ? PunchEndpoints.readLan(body) : null);
                })
                .exceptionally(failure -> PunchEndpoints.EMPTY)
                .completeOnTimeout(PunchEndpoints.EMPTY, ENDPOINT_WAIT_MILLIS, TimeUnit.MILLISECONDS);
    }

    private static void sendExchange(UUID id, PunchSession session, PunchEndpoints a, PunchEndpoints b,
                                     String firstKey, String secondKey, boolean prepared) {
        var first = exchangeMessage(id, session.target, b.ipv4(), true, secondKey, session.relayPreparation);
        var second = exchangeMessage(id, session.requester, a.ipv4(), false, firstKey, session.relayPreparation);
        if (prepared) {
            first.json().addProperty("sessionEndpoint", true);
            second.json().addProperty("sessionEndpoint", true);
            if (session.upgradeOf != null) {
                first.json().addProperty("upgradeOf", session.upgradeOf.toString());
                second.json().addProperty("upgradeOf", session.upgradeOf.toString());
            }
            if (a.ipv6() != null || b.ipv6() != null) {
                first.json().addProperty("ipv6", true);
                second.json().addProperty("ipv6", true);
            }
            boolean lan = session.allowLan() && PunchEndpoints.samePrivateNetwork(a.lan(), b.lan());
            b.appendCandidates(first.json(), lan);
            a.appendCandidates(second.json(), lan);
            boolean firstMapped = a.ipv4().hasEndpoint() || a.ipv6() != null || lan;
            boolean secondMapped = b.ipv4().hasEndpoint() || b.ipv6() != null || lan;
            // 一方缺少公网地址时，另一方可能有公网 IP 或允许外部先发包。
            // 双方都无映射则各自快失败，无需在两个被动 socket 上空等。
            if (firstMapped && !secondMapped) first.json().addProperty("passive", true);
            if (secondMapped && !firstMapped) second.json().addProperty("passive", true);
            LOGGER.info("[P2P-DIAG] event=broker_endpoints session={} mapped={} ipv6={} lan={} extra={} upgrade={}", id,
                    (firstMapped ? 1 : 0) + (secondMapped ? 1 : 0),
                    (a.ipv6() != null ? 1 : 0) + (b.ipv6() != null ? 1 : 0), lan,
                    (a.extraPort() != 0 ? 1 : 0) + (b.extraPort() != 0 ? 1 : 0), session.upgradeOf != null);
        }
        session.first.send(first);
        session.second.send(second);
    }

    /** 惰性清理超龄会话（打洞全程秒级，两分钟未完结即视为死会话）。 */
    private static void purgeStaleSessions() {
        long now = System.currentTimeMillis();
        SESSIONS.entrySet().removeIf(e ->
                now - e.getValue().createdAtMillis > SESSION_MAX_AGE_MILLIS);
    }

    /** 统一 ERROR 应答（reply 复制 _rid，让请求方的 request() future 异常完成而非超时）。 */
    private static void sendError(ControlConnection connection, ControlMessage message, String reason) {
        JsonObject json = new JsonObject();
        json.addProperty("code", "P2P_BROKER");
        json.addProperty("message", reason);
        connection.send(message.reply(MessageType.ERROR, json, null));
        LOGGER.warn("P2P 撮合失败({}): {}", connection.peerId(), reason);
    }
}
