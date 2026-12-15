package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;
import io.netty.util.NetUtil;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

/**
 * 一个撮合 socket 的两个独立候选。IPv4 沿用 v12 的 nat 字段，IPv6 单独携带端口，
 * 避免把不同地址族的映射差异误判成对称 NAT。IPv6 地址仅在本次撮合有效。
 */
public record PunchEndpoints(NatInfo ipv4, InetSocketAddress ipv6) {
    public static final PunchEndpoints EMPTY = new PunchEndpoints(NatInfo.UNKNOWN, null);

    public PunchEndpoints {
        if (ipv6 != null && (!(ipv6.getAddress() instanceof Inet6Address address)
                || ipv6.getPort() == 0 || (address.getAddress()[0] & 0xe0) != 0x20)) {
            // 仅交换 2000::/3 全局单播候选。不得把链路本地、唯一本地、回环或组播地址发给玩家。
            ipv6 = null;
        }
    }

    public boolean available() {
        return ipv4.hasEndpoint() || ipv6 != null;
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
