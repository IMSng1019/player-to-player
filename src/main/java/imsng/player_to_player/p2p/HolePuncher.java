package imsng.player_to_player.p2p;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * UDP 打洞执行器（DESIGN.md 第 7 节"打洞流程"）。
 * <p>
 * 双方从服务端/中转端收到 {@code P2P_ENDPOINT_EXCHANGE}（内含对方公网
 * endpoint 与 sessionId）后各自调用 {@link #punch}，同时向对方 endpoint
 * 发送明文探测包，在双方 NAT 上打出映射：
 * <pre>
 * 探测阶段（指数退避 200ms→400→800→1600ms 封顶，总超时 5 秒）：
 *   A ──"P2P1|PUNCH|sid"──→ B      收到 PUNCH 回 "P2P1|ACK|sid"
 *   发起方以首个往返成功的 ACK 选路。单向 PUNCH 只表明有入站包，不能确定回程可达
 * 密钥交换阶段（由 initiator=true 的一方发起）：
 *   I ──"P2P1|KEY|sid|"+X.509公钥──→ R    R 校验指纹通过后立即回自己的 KEY 包
 *   双方拿到对方公钥（且指纹校验通过）后各自 SessionCrypto.establish，进入加密通道
 * 丢包补偿：I 的 KEY 按退避重发直到收到 R 的 KEY；R 进入通道后由
 *   {@link P2PChannel} 对迟到的 KEY 重发包再次回应自己的 KEY（见 handshakeReply）
 * </pre>
 * <b>对端地址锁定</b>：以服务端下发的 endpoint 为初始目标，但以实际收到
 * 有效包的来源地址为准更新（NAT 可能改写源端口，对称 NAT 下尤甚），
 * 通道最终锁定该观测地址。
 * <p>
 * <b>公钥认证（Phase 2 已收口）</b>：对端公钥指纹经服务端控制信道（TCP，身份由
 * HELLO 握手锚定）随 {@code P2P_ENDPOINT_EXCHANGE.peerKeyFingerprint} 下发，
 * 本类收到<b>首个</b> KEY 包后立即用 {@link KeyFingerprint} 比对 SHA-256：
 * 不匹配即抛 {@link IOException}（握手失败 → 上层走既有中转降级），
 * UDP 路径上的中间人无法再靠"替换双方公钥"窃听或篡改。
 * 期望指纹缺失或非法时（旧服务端 / 服务端撮合超时降级）按向后兼容继续握手并记 warn。
 * <p>
 * <b>残留信任模型</b>：信任锚是游戏服控制信道本身（客户端↔游戏服的明文 TCP + HELLO
 * 身份）。控制信道被攻陷、或玩家连到的本来就是冒充游戏服的服务器时，中间人依旧成立 ——
 * 这是"服务器处于信任边界内"的固有前提，不属于 UDP 打洞能防护的范围。
 * 指纹绑定的价值是把攻击面从"打洞路径上任意旁路者可 MITM"收窄到"游戏服自身"。
 * <p>
 * <b>线程模型</b>：{@link #punch} 全程阻塞收发（最长 5 秒），必须在
 * {@code ThreadPools.io()} 上调用（P2PSessions 负责调度）。
 */
public final class HolePuncher {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/punch");

    /** 打洞 + 密钥交换总超时（毫秒）。 */
    private static final long TOTAL_TIMEOUT_MILLIS = 5_000;
    /** 探测重发初始间隔（毫秒），指数退避。 */
    private static final long INITIAL_BACKOFF_MILLIS = 200;
    /** 探测重发间隔上限（毫秒）。 */
    private static final long MAX_BACKOFF_MILLIS = 1_600;
    /** 握手包长度上限（X25519 公钥 X.509 编码仅 44 字节，1KB 足够且防滥用）。 */
    private static final int MAX_HANDSHAKE_PACKET = 1_024;
    /** 公钥字段长度上限（防畸形包让 KeyFactory 解析大块垃圾）。 */
    private static final int MAX_KEY_BYTES = 256;

    /** 握手协议魔数前缀（明文 ASCII，版本 1）。 */
    static final byte[] MAGIC = "P2P1|".getBytes(StandardCharsets.US_ASCII);

    private HolePuncher() {
    }

    /**
     * 执行打洞 + 密钥交换，成功返回已启动的加密通道（通道接管 socket 所有权）。
     *
     * @param socket       本地 UDP socket（优先复用 NAT 探测时的 socket 以命中
     *                     已有映射）；成功后归通道管理，失败由调用方关闭
     * @param peerEndpoint 服务端下发的对方公网 endpoint。仅带指纹的重载可传 null 等待对方主动探测
     * @param sessionId    服务端分配的会话 ID（写入所有握手包，防串session）
     * @param initiator    是否由本方发起密钥交换（服务端指定，双方必须相反）
     * @return 加密 P2P 通道
     * @throws IOException 超时 / socket 错误 / 密钥协商失败
     */
    public static P2PChannel punch(DatagramSocket socket, InetSocketAddress peerEndpoint,
                                   String sessionId, boolean initiator) throws IOException {
        // 兼容入口：不指定密钥对与期望指纹（等效于旧行为：自建密钥对 + 无认证握手）
        return punch(socket, peerEndpoint, sessionId, initiator, null, null);
    }

    /**
     * 带控制信道指纹绑定的打洞（Phase 2 收口；{@link #punch} 的完整形态）。
     *
     * @param keyPair                 本方会话密钥对：必须是"已上报给服务端指纹"的那一把
     *                                （P2PSessions 持有），否则对端会校验失败；
     *                                传 null 表示由本方法自行生成（仅用于无控制信道的旧场景）
     * @param expectedPeerFingerprint 服务端下发的对端公钥指纹（64 位 hex，大小写不限）；
     *                                null/空白/非法 = 无指纹降级：不认证但记 warn
     */
    public static P2PChannel punch(DatagramSocket socket, InetSocketAddress peerEndpoint,
                                   String sessionId, boolean initiator,
                                   KeyPair keyPair, String expectedPeerFingerprint)
            throws IOException {
        return punch(socket, peerEndpoint, sessionId, initiator, keyPair, expectedPeerFingerprint, () -> { });
    }

    /** 收到第一份符合本会话的探测包后停止提前回退，仍须按正常规则完成密钥校验。 */
    static P2PChannel punch(DatagramSocket socket, InetSocketAddress peerEndpoint,
                            String sessionId, boolean initiator, KeyPair keyPair,
                            String expectedPeerFingerprint, Runnable onPeerSeen) throws IOException {
        return punchCandidates(socket, peerEndpoint == null ? List.of() : List.of(peerEndpoint),
                NatDetector.ipv6Enabled(), sessionId, initiator, keyPair, expectedPeerFingerprint, onPeerSeen);
    }

    /**
     * 多条路径共用一个 socket、一个接收循环和一份总时限。发起方只向一条确认过回程的路径
     * 发送 KEY。接待方在实际收到并验证 KEY 的路径上应答，避免两端各自选择不同地址族。
     */
    static P2PChannel punchCandidates(DatagramSocket socket, List<InetSocketAddress> candidates,
                                       boolean ipv6, String sessionId, boolean initiator, KeyPair keyPair,
                                       String expectedPeerFingerprint, Runnable onPeerSeen) throws IOException {
        // 期望指纹先归一化：null = 未提供或非法 → 降级为"不认证"（向后兼容旧服务端）
        final String expectedFingerprint = KeyFingerprint.normalize(expectedPeerFingerprint);
        // 只有控制通道已经给出对方指纹时才允许被动接收，不能凭第一个陌生来源建立无认证通道。
        if (candidates.size() != 1 && expectedFingerprint == null) {
            throw new IOException("被动或多地址打洞缺少对端公钥指纹");
        }
        long started = System.nanoTime();
        // 密钥对优先用调用方传入的（与上报给服务端的指纹同源），缺省时才自建
        KeyPair ownKeyPair = keyPair;
        byte[] ownKeyPacket;
        try {
            if (ownKeyPair == null) {
                ownKeyPair = SessionCrypto.generateKeyPair();
            }
            ownKeyPacket = keyPacket(sessionId, SessionCrypto.encodePublicKey(ownKeyPair));
        } catch (GeneralSecurityException e) {
            throw new IOException("生成 X25519 密钥对失败", e);
        }
        byte[] punchPacket = textPacket("PUNCH", sessionId);
        byte[] ackPacket = textPacket("ACK", sessionId);

        // 使用单调时钟，避免系统校时延长打洞或让刚建立的会话立刻超时。
        // 只有本端有可用映射时，对方先发 PUNCH，本端收到后再按实际来源回包。
        var targets = new LinkedHashSet<>(candidates);
        if (!ipv6) targets.removeIf(target -> target.getAddress() instanceof Inet6Address);
        int maxTargets = targets.size() + 2;
        long nextSendAt = targets.isEmpty() ? TOTAL_TIMEOUT_MILLIS : 0;
        long interval = INITIAL_BACKOFF_MILLIS;
        boolean peerSeen = false;     // 有入站包时暂缓中转，仍需检查回程
        byte[] peerKeyDer = null;     // 对方公钥（拿到即握手完成）
        InetSocketAddress actualPeer = null;

        int originalTimeout = socket.getSoTimeout();
        try {
            DatagramPacket recv = new DatagramPacket(new byte[MAX_HANDSHAKE_PACKET], MAX_HANDSHAKE_PACKET);
            while (peerKeyDer == null) {
                long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                if (now >= TOTAL_TIMEOUT_MILLIS) {
                    break; // 总超时
                }
                // 一路只能单向到达时仍要重试其他线路。接待方等发起方选定 KEY 的路径。
                if (now >= nextSendAt) {
                    if (actualPeer == null) {
                        for (var target : targets) sendTo(socket, punchPacket, target);
                    } else {
                        sendTo(socket, ownKeyPacket, actualPeer);
                    }
                    nextSendAt = now + interval;
                    interval = Math.min(interval * 2, MAX_BACKOFF_MILLIS);
                }
                // 在"下次发送"与"总期限"之间的窗口内等待入站包
                int wait = (int) Math.max(1, Math.min(nextSendAt, TOTAL_TIMEOUT_MILLIS) - now);
                socket.setSoTimeout(wait);
                try {
                    // 复用 DatagramPacket 前必须重置 length，否则 receive 只填充
                    // 上一个包的长度，后续更长的包会被截断
                    recv.setLength(MAX_HANDSHAKE_PACKET);
                    socket.receive(recv);
                } catch (SocketTimeoutException e) {
                    continue; // 窗口耗尽，回到发送判断
                }
                // 双栈 socket 即便只发 IPv4 也能接收 IPv6；未协商时不能被来包引导到另一地址族。
                if (!ipv6 && recv.getAddress() instanceof Inet6Address) continue;
                Packet packet = parse(recv.getData(), recv.getLength());
                if (packet == null || !sessionId.equals(packet.sessionId())) {
                    continue; // 畸形包/其他会话的包：按不可信数据静默丢弃
                }
                // 未知命令、空 KEY 不能改变目标端口、触发首包回调或取消中转预备。
                if ("KEY".equals(packet.cmd())) {
                    if (packet.payload().length == 0 || packet.payload().length > MAX_KEY_BYTES) continue;
                } else if (!"PUNCH".equals(packet.cmd()) && !"ACK".equals(packet.cmd())) {
                    continue;
                }
                var source = (InetSocketAddress) recv.getSocketAddress();
                if ("ACK".equals(packet.cmd()) && !targets.contains(source)) continue;
                if (!peerSeen) {
                    peerSeen = true;
                    onPeerSeen.run();
                }
                switch (packet.cmd()) {
                    case "PUNCH" -> {
                        sendTo(socket, ackPacket, source);
                        // 对方 NAT 可能改写源端口，也可能本端只有被动地址。补探实际来源，
                        // 在下发路径之外最多再补两条观测路径，迟到的包不能覆盖已选线路。
                        if (initiator && actualPeer == null && targets.size() < maxTargets && targets.add(source)) {
                            sendTo(socket, punchPacket, source);
                            nextSendAt = Math.min(nextSendAt, now + INITIAL_BACKOFF_MILLIS);
                        }
                    }
                    case "ACK" -> {
                        if (initiator && actualPeer == null) {
                            actualPeer = source;
                            nextSendAt = 0;
                            interval = INITIAL_BACKOFF_MILLIS;
                        }
                    }
                    case "KEY" -> {
                        // 已选路后仅接受该路径的 KEY。兼容单地址旧端直接以 KEY 应答 PUNCH。
                        if (initiator && actualPeer != null && !actualPeer.equals(source)) continue;
                        if (initiator && actualPeer == null
                                && (candidates.size() != 1 || !targets.contains(source))) continue;
                        byte[] der = packet.payload();
                        // ---- 控制信道指纹绑定校验 ----
                        // 只在"首次拿到对端公钥"时校验一次：对端密钥在本次会话内是固定的一把，
                        // 后续重发（丢包补偿）无需重复比对；P2PChannel.handshakeReply 的补偿
                        // 回包路径只重发本方公钥、不消费对端公钥，同样不受此处影响。
                        // 校验失败 = 明确拒绝把通道交给未经服务端锚定的公钥（fail-closed），
                        // 可用性由既有中转降级兜底。
                        if (expectedFingerprint != null) {
                            if (!KeyFingerprint.matches(expectedFingerprint, der)) {
                                LOGGER.warn("[P2P-DIAG] event=punch_rejected session={} reason=fingerprint_mismatch",
                                        P2PSessions.parseUuid(sessionId));
                                throw new IOException("对端公钥指纹不匹配（疑似 UDP 中间人）: 会话 "
                                        + sessionId);
                            }
                        } else {
                            // 旧服务端/降级：保持旧行为（明文公钥、无认证），但明确留下告警痕迹
                            LOGGER.warn("[P2P-DIAG] event=punch_unverified session={} reason=no_fingerprint",
                                    P2PSessions.parseUuid(sessionId));
                        }
                        actualPeer = source;
                        peerKeyDer = der;
                        if (!initiator) {
                            // responder 收到 initiator 公钥后立即回自己的公钥
                            sendTo(socket, ownKeyPacket, actualPeer);
                        }
                    }
                    default -> {
                        // 未知命令：容忍（未来版本扩展），丢弃
                    }
                }
            }
        } finally {
            // 恢复超时设置（成功路径上 P2PChannel.start 会再设为阻塞）
            try {
                socket.setSoTimeout(originalTimeout);
            } catch (IOException ignored) {
            }
        }

        if (peerKeyDer == null) {
            // 探测不通和已收到探测但未收到密钥需要分开排查，不能仅凭超时判断 NAT。
            LOGGER.info("[P2P-DIAG] event=punch_timeout session={} phase={} timeout_ms={}",
                    P2PSessions.parseUuid(sessionId), peerSeen ? "key_exchange" : "probe", TOTAL_TIMEOUT_MILLIS);
            throw new IOException("打洞超时（" + TOTAL_TIMEOUT_MILLIS + "ms）: 会话 " + sessionId);
        }

        // 双方公钥齐备：协商会话密钥并启动加密通道
        SessionCrypto crypto;
        try {
            crypto = SessionCrypto.establish(ownKeyPair, peerKeyDer, sessionId, initiator);
        } catch (GeneralSecurityException e) {
            throw new IOException("会话密钥协商失败: " + sessionId, e);
        }
        // responder 把自己的 KEY 包交给通道作 handshakeReply：对 initiator 迟到的
        // KEY 重发再次应答，补偿"responder 的 KEY 回包丢失"的情况；
        // initiator 侧无需应答（responder 不会主动重发 KEY）。
        P2PChannel channel = new P2PChannel(socket, actualPeer, crypto, sessionId,
                initiator ? null : ownKeyPacket);
        channel.start();
        LOGGER.info("[P2P-DIAG] event=punch_ready session={} initiator={} verified={} endpoint_changed={} family={} elapsed_ms={}",
                channel.diagnosticSession(), initiator, expectedFingerprint != null, !candidates.contains(actualPeer),
                actualPeer.getAddress() instanceof Inet6Address ? "IPv6" : "IPv4",
                (System.nanoTime() - started) / 1_000_000);
        return channel;
    }

    // ------------------------------------------------------------ 包构造与解析

    /** 构造纯文本握手包 "P2P1|<cmd>|<sessionId>"。 */
    static byte[] textPacket(String cmd, String sessionId) {
        return ("P2P1|" + cmd + "|" + sessionId).getBytes(StandardCharsets.UTF_8);
    }

    /** 构造公钥交换包 "P2P1|KEY|<sessionId>|" + X.509 公钥字节。 */
    static byte[] keyPacket(String sessionId, byte[] publicKeyDer) {
        byte[] head = ("P2P1|KEY|" + sessionId + "|").getBytes(StandardCharsets.UTF_8);
        byte[] out = Arrays.copyOf(head, head.length + publicKeyDer.length);
        System.arraycopy(publicKeyDer, 0, out, head.length, publicKeyDer.length);
        return out;
    }

    /** 已解析的握手包（payload 仅 KEY 命令携带）。 */
    record Packet(String cmd, String sessionId, byte[] payload) {
    }

    /**
     * 解析握手包；任何畸形（缺魔数/缺分隔符/超长）返回 null 而不抛异常
     * （入站 UDP 一律按不可信处理）。
     */
    static Packet parse(byte[] data, int length) {
        if (length < MAGIC.length + 2 || length > MAX_HANDSHAKE_PACKET) {
            return null;
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[i] != MAGIC[i]) {
                return null;
            }
        }
        // cmd 段：魔数后到下一个 '|'
        int cmdEnd = indexOf(data, MAGIC.length, length, (byte) '|');
        if (cmdEnd < 0) {
            return null;
        }
        String cmd = new String(data, MAGIC.length, cmdEnd - MAGIC.length, StandardCharsets.UTF_8);
        int sidStart = cmdEnd + 1;
        if ("KEY".equals(cmd)) {
            // KEY 包：sessionId 后还有一个 '|' 与二进制公钥
            int sidEnd = indexOf(data, sidStart, length, (byte) '|');
            if (sidEnd < 0) {
                return null;
            }
            String sid = new String(data, sidStart, sidEnd - sidStart, StandardCharsets.UTF_8);
            byte[] payload = Arrays.copyOfRange(data, sidEnd + 1, length);
            return new Packet(cmd, sid, payload);
        }
        String sid = new String(data, sidStart, length - sidStart, StandardCharsets.UTF_8);
        return new Packet(cmd, sid, null);
    }

    /** 在 data[from, to) 中查找字节 target，返回下标或 -1。 */
    private static int indexOf(byte[] data, int from, int to, byte target) {
        for (int i = from; i < to; i++) {
            if (data[i] == target) {
                return i;
            }
        }
        return -1;
    }

    /** 发送一个数据报（IOException 降为日志：打洞期间对端不可达属常态）。 */
    private static void sendTo(DatagramSocket socket, byte[] data, InetSocketAddress target) {
        try {
            socket.send(new DatagramPacket(data, data.length, target));
        } catch (IOException | IllegalArgumentException e) {
            // Windows 上对不可达地址发包可能立刻抛 ICMP 相关异常，打洞中属正常现象
            LOGGER.debug("打洞探测包发送失败 -> {}: {}", target, e.toString());
        }
    }
}
