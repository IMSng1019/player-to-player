package imsng.player_to_player.p2p;

import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * NAT 类型探测（规范"玩家加载模组：检查玩家的路由器的nat类型以及是否可以p2p链接"，
 * DESIGN.md 第 7 节）。
 * <p>
 * 从同一个 UDP 端口并行向多个公共 STUN 服务器发 Binding Request，按观测结果分类：
 * <ul>
 *   <li>全部无响应 → {@link NatType#UNKNOWN}（不能据此判定所有 UDP 都被阻断）；</li>
 *   <li>映射地址 == 本机绑定地址（公网 IP 是本机网卡地址且端口一致）
 *       → {@link NatType#OPEN_INTERNET}；</li>
 *   <li>不同服务器观测到不同映射端口 → {@link NatType#SYMMETRIC}
 *       （对不同目的地分配不同映射，打洞需端口预测）；</li>
 *   <li>其余 → 保守判为 {@link NatType#PORT_RESTRICTED_CONE}。</li>
 * </ul>
 * <b>分类为近似值</b>：完整区分 FULL_CONE / RESTRICTED_CONE / PORT_RESTRICTED_CONE
 * 需要 RFC 3489 的 CHANGE-REQUEST（换 IP/端口回包）支持，公共 STUN 服务器普遍
 * 已不提供该能力，故锥形一律按最严格的 PORT_RESTRICTED_CONE 处理 ——
 * 打洞策略上这是安全方向的保守假设（双方都按需要先向对方发包来打开映射来执行）。
 * <p>
 * 探测完成后 socket <b>保持打开</b>并寄存于本类静态槽位，供 {@link P2PSessions}
 * 打洞时复用（复用同一 socket 才能命中探测时建立的 NAT 映射，NatInfo 里的
 * publicPort 才有意义）；不复用则在下次探测时被替换关闭。
 */
public final class NatDetector {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/nat");

    /** 只使用客户端内置的公共 STUN 服务器，控制消息不能指定探测目的地。 */
    private static final String[][] STUN_SERVERS = {
            {"stun.l.google.com", "19302"},
            {"stun.cloudflare.com", "3478"},
            {"stun.miwifi.com", "3478"},
    };

    /** 探测后寄存的 socket（供打洞复用）；探测失败/UDP 阻断时为 null。 */
    private static final AtomicReference<DatagramSocket> PROBE_SOCKET = new AtomicReference<>();

    /** 撮合不等 DNS。每个域名最多取一个 IPv4 和一个 IPv6 地址，限制探测流量。 */
    private static final Set<InetSocketAddress> RESOLVED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private NatDetector() {
    }

    static boolean ipv6Enabled() {
        var config = NodeContext.get().config();
        return (config == null || config.p2pIpv6) && !Boolean.getBoolean("java.net.preferIPv4Stack");
    }

    /**
     * 异步探测 NAT 类型。并行解析域名，UDP 观测窗口总计约 1.5 秒。
     *
     * @param preferredLocalUdpPort 期望绑定的本地 UDP 端口（config.p2pUdpPort）；
     *                              被占用或非法时退回 0 由系统随机分配
     * @return 探测结果（永不异常完成；内部错误一律折算为 UNKNOWN/UDP_BLOCKED）
     */
    public static CompletableFuture<NatInfo> detect(int preferredLocalUdpPort) {
        List<CompletableFuture<Void>> resolving = new ArrayList<>();
        for (String[] entry : STUN_SERVERS) {
            resolving.add(CompletableFuture.runAsync(() -> {
                try {
                    boolean need4 = true, need6 = ipv6Enabled();
                    for (var ip : InetAddress.getAllByName(entry[0])) {
                        if (ip instanceof Inet4Address && need4) need4 = false;
                        else if (ip instanceof Inet6Address && need6) need6 = false;
                        else continue;
                        RESOLVED.add(new InetSocketAddress(ip, Integer.parseInt(entry[1])));
                        if (!need4 && !need6) break;
                    }
                } catch (UnknownHostException e) {
                    LOGGER.debug("STUN 服务器 DNS 解析失败，跳过: {}", entry[0]);
                }
            }, ThreadPools.io()));
        }
        return CompletableFuture.allOf(resolving.toArray(CompletableFuture[]::new))
                .thenApplyAsync(ignored -> detectBlocking(preferredLocalUdpPort), ThreadPools.io());
    }

    /**
     * 必须在稍后执行握手的同一个 socket 上查询。多路连接并存时，首个连接通常
     * 已经独占启动端口，新端口绝不能沿用它的映射。仅同端口查询超时保留旧候选。
     */
    static PunchEndpoints sessionEndpoints(DatagramSocket socket, NatInfo previous, boolean ipv6,
                                            boolean extraMapping, InetSocketAddress lan) {
        int port = socket.getLocalPort();
        NatInfo v4 = null;
        int alternate = 0;
        InetSocketAddress v6 = null;
        for (var address : StunClient.probe(socket, servers(ipv6), true, extraMapping).values()) {
            if (address.getAddress() instanceof Inet6Address) {
                v6 = address;
            } else if (v4 == null) {
                var type = previous != null && previous.type() == NatType.SYMMETRIC
                        ? NatType.SYMMETRIC : classify(List.of(address), port);
                v4 = new NatInfo(type, address.getAddress().getHostAddress(), address.getPort(), port);
            } else if (extraMapping && alternate == 0 && v4.publicPort() != address.getPort()
                    && v4.publicIp().equals(address.getAddress().getHostAddress()) && address.getPort() >= 1024) {
                // 保留最先到达的有效主映射，附带另一个真实观测端口，禁止猜测或遍历端口。
                alternate = address.getPort();
            }
        }
        if (v4 == null) {
            v4 = previous != null && previous.localPort() == port && previous.hasEndpoint()
                    ? previous : new NatInfo(NatType.UNKNOWN, "", 0, port);
        }
        return new PunchEndpoints(v4, v6, alternate, lan);
    }

    private static List<InetSocketAddress> servers(boolean ipv6) {
        return RESOLVED.stream().filter(server -> ipv6 || server.getAddress() instanceof Inet4Address).toList();
    }

    /**
     * 领取探测时的 socket（所有权转移给调用方，槽位清空）。
     * P2PSessions 打洞时优先用它 —— NAT 上已有该端口的映射记录。
     *
     * @return 探测 socket；未探测/已被领取/已关闭返回 empty
     */
    public static Optional<DatagramSocket> takeProbeSocket() {
        DatagramSocket socket = PROBE_SOCKET.getAndSet(null);
        if (socket != null && !socket.isClosed()) {
            return Optional.of(socket);
        }
        return Optional.empty();
    }

    /** 同步探测主体（IO 线程上执行）。 */
    private static NatInfo detectBlocking(int preferredLocalUdpPort) {
        DatagramSocket socket = bindSocket(preferredLocalUdpPort);
        if (socket == null) {
            // 连本地 socket 都建不了（极端环境），视为 UDP 不可用
            return new NatInfo(NatType.UDP_BLOCKED, "", 0, 0);
        }
        int localPort = socket.getLocalPort();

        // HELLO 里的 NAT 分类只描述 IPv4。IPv6 仅在本次撮合获准后探测和交换。
        var observations = List.copyOf(StunClient.probe(socket, servers(false), false).values());

        if (observations.isEmpty()) {
            socket.close();
            LOGGER.info("[P2P-DIAG] event=nat_probe type=UNKNOWN replies=0");
            return new NatInfo(NatType.UNKNOWN, "", 0, localPort);
        }

        NatType type = classify(observations, localPort);
        InetSocketAddress first = observations.get(0);
        NatInfo info = new NatInfo(type, first.getAddress().getHostAddress(), first.getPort(), localPort);
        LOGGER.info("[P2P-DIAG] event=nat_probe type={} replies={} port_preserved={}",
                type, observations.size(), info.publicPort() == localPort);

        // 寄存 socket 供打洞复用；替换掉上一次探测遗留的 socket（若有）
        DatagramSocket previous = PROBE_SOCKET.getAndSet(socket);
        if (previous != null) {
            previous.close();
        }
        return info;
    }

    /** 绑定本地 UDP socket：首选端口失败（占用/无权限）退 0 随机端口。 */
    private static DatagramSocket bindSocket(int preferredPort) {
        if (preferredPort > 0 && preferredPort <= 0xFFFF) {
            try {
                return new DatagramSocket(preferredPort);
            } catch (SocketException e) {
                LOGGER.warn("P2P UDP 端口 {} 绑定失败({})，改用随机端口", preferredPort, e.getMessage());
            }
        }
        try {
            return new DatagramSocket(0);
        } catch (SocketException e) {
            LOGGER.error("无法创建 UDP socket", e);
            return null;
        }
    }

    /** 按观测集合分类 NAT 类型（近似分类，见类 Javadoc）。 */
    private static NatType classify(List<InetSocketAddress> observations, int localPort) {
        // 不同服务器看到不同映射端口 → 对称型
        Set<Integer> ports = new HashSet<>();
        Set<String> ips = new HashSet<>();
        for (InetSocketAddress obs : observations) {
            ports.add(obs.getPort());
            ips.add(obs.getAddress().getHostAddress());
        }
        if (ports.size() > 1 || ips.size() > 1) {
            return NatType.SYMMETRIC;
        }
        // 映射地址与本机地址一致（映射 IP 是本机网卡地址且端口未变）→ 公网直连
        InetSocketAddress mapped = observations.get(0);
        if (mapped.getPort() == localPort && isLocalAddress(mapped.getAddress())) {
            return NatType.OPEN_INTERNET;
        }
        // 锥形细分需要 CHANGE-REQUEST，保守按端口受限锥形
        return NatType.PORT_RESTRICTED_CONE;
    }

    /** 判断给定 IP 是否为本机某网卡地址（OPEN_INTERNET 判据之一）。 */
    private static boolean isLocalAddress(InetAddress address) {
        try {
            return NetworkInterface.getByInetAddress(address) != null;
        } catch (SocketException e) {
            return false;
        }
    }
}
