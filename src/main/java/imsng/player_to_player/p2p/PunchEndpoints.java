package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;
import io.netty.util.NetUtil;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * 一个撮合 socket 最多提供四条路径。IPv4 沿用 v12 的 nat 字段，IPv6 单独携带端口。
 * 公网备用候选只允许同一 IPv4 的另一个观测端口。私网候选单独协商，永不写回 HELLO。
 */
public record PunchEndpoints(NatInfo ipv4, InetSocketAddress ipv6, int extraPort, InetSocketAddress lan) {
    public static final PunchEndpoints EMPTY = new PunchEndpoints(NatInfo.UNKNOWN, null);

    public PunchEndpoints(NatInfo ipv4, InetSocketAddress ipv6) {
        this(ipv4, ipv6, 0, null);
    }

    public PunchEndpoints {
        if (!ipv4.hasEndpoint() || extraPort == ipv4.publicPort() || extraPort < 1024 || extraPort > 65535) {
            extraPort = 0;
        }
        if (lan != null && (!privateHost(lan.getAddress()) || lan.getPort() < 1024
                || lan.getPort() != ipv4.localPort())) lan = null;
        if (ipv6 != null && (!(ipv6.getAddress() instanceof Inet6Address address)
                || ipv6.getPort() == 0 || (address.getAddress()[0] & 0xe0) != 0x20)) {
            // 仅交换 2000::/3 全局单播候选。不得把链路本地、唯一本地、回环或组播地址发给玩家。
            ipv6 = null;
        }
    }

    public boolean available() {
        return ipv4.hasEndpoint() || ipv6 != null || lan != null;
    }

    /** 公网字段不能绕开 LAN 的双端授权。回环仅供同机中心和客户端使用，无需 DNS 解析。 */
    public static InetSocketAddress mappedIpv4(String ip, int port, SocketAddress controlPeer) {
        if (!NatInfo.validIpv4(ip, port)) return null;
        try {
            var address = InetAddress.getByAddress(NetUtil.createByteArrayFromIpAddressString(ip));
            if (address.isSiteLocalAddress() || address.isLinkLocalAddress()) return null;
            if (address.isLoopbackAddress() && (!(controlPeer instanceof InetSocketAddress peer)
                    || peer.isUnresolved() || !peer.getAddress().isLoopbackAddress())) return null;
            return new InetSocketAddress(address, port);
        } catch (UnknownHostException invalid) {
            return null;
        }
    }

    /** 仅交换控制连接实际选用的一个私网地址，无需枚举网卡或发送局域网广播。 */
    static InetSocketAddress localCandidate(SocketAddress local, int udpPort) {
        if (!(local instanceof InetSocketAddress tcp) || !privateHost(tcp.getAddress())
                || udpPort < 1024 || udpPort > 65535) return null;
        return new InetSocketAddress(tcp.getAddress(), udpPort);
    }

    private static boolean privateHost(InetAddress address) {
        if (!(address instanceof Inet4Address) || !address.isSiteLocalAddress()) return false;
        int host = address.getAddress()[3] & 255;
        return host != 0 && host != 255;
    }

    /** 中心先按实际控制连接筛选。共用出口只能提示可能在同一局域网，不能代替显式授权。 */
    public static boolean possibleLan(SocketAddress first, SocketAddress second) {
        if (!(first instanceof InetSocketAddress a) || !(second instanceof InetSocketAddress b)
                || !(a.getAddress() instanceof Inet4Address ip) || !(b.getAddress() instanceof Inet4Address)) return false;
        return (ip.equals(b.getAddress()) && !ip.isLoopbackAddress() && !ip.isAnyLocalAddress())
                || samePrivateNetwork(a, b);
    }

    /** 双端都限制为同一私网 /24 内的另一台机器，拒绝回环、链路本地、组播和常见广播地址。 */
    public static boolean samePrivateNetwork(SocketAddress local, InetSocketAddress peer) {
        if (!(local instanceof InetSocketAddress self) || peer == null
                || !privateHost(self.getAddress()) || !privateHost(peer.getAddress())) return false;
        byte[] a = self.getAddress().getAddress(), b = peer.getAddress().getAddress();
        return a[3] != b[3] && Arrays.equals(a, 0, 3, b, 0, 3);
    }

    public static InetSocketAddress readLan(JsonObject json) {
        String ip = JsonUtil.getString(json, "lanIp", "");
        int port = JsonUtil.getInt(json, "lanPort", 0);
        if (port < 1024 || !NatInfo.validIpv4(ip, port)) return null;
        try {
            var address = InetAddress.getByAddress(NetUtil.createByteArrayFromIpAddressString(ip));
            return privateHost(address) ? new InetSocketAddress(address, port) : null;
        } catch (UnknownHostException invalid) {
            return null;
        }
    }

    public void appendCandidates(JsonObject json, boolean shareLan) {
        appendIpv6(json);
        if (extraPort > 0) json.addProperty("extraPort", extraPort);
        if (shareLan && lan != null) {
            json.addProperty("lanIp", lan.getAddress().getHostAddress());
            json.addProperty("lanPort", lan.getPort());
        }
    }

    public void appendIpv6(JsonObject json) {
        if (ipv6 == null) return;
        json.addProperty("ip6", ipv6.getAddress().getHostAddress());
        json.addProperty("port6", ipv6.getPort());
    }

    /** 两侧共用相同的入站校验。只解析 IPv6 字面量，拒绝带网卡标识、括号或主机名的字段。 */
    public static InetSocketAddress readIpv6(JsonObject json) {
        String ip = JsonUtil.getString(json, "ip6", "");
        int port = JsonUtil.getInt(json, "port6", 0);
        if (port <= 0 || port > 65535 || ip.isEmpty() || ip.length() > 39
                || ip.indexOf('%') >= 0 || ip.indexOf('[') >= 0) return null;
        byte[] bytes = NetUtil.createByteArrayFromIpAddressString(ip);
        if (bytes == null || bytes.length != 16 || (bytes[0] & 0xe0) != 0x20) return null;
        try {
            return new InetSocketAddress(InetAddress.getByAddress(bytes), port);
        } catch (UnknownHostException invalid) {
            return null;
        }
    }
}
