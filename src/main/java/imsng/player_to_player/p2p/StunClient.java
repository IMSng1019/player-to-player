package imsng.player_to_player.p2p;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 极简 STUN 客户端（RFC 5389 Binding Request，DESIGN.md 第 7 节"NAT 检测"）。
 * <p>
 * 只实现 NAT 探测所需的最小子集：
 * <ul>
 *   <li>发送 Binding Request（消息类型 0x0001，magic cookie 0x2112A442，
 *       SecureRandom 生成的 12 字节事务 ID）；</li>
 *   <li>解析响应中的 XOR-MAPPED-ADDRESS(0x0020) 属性，缺失时兜底解析
 *       经典 MAPPED-ADDRESS(0x0001)（兼容极旧的 RFC 3489 服务器）；</li>
 *   <li>不做 MESSAGE-INTEGRITY / FINGERPRINT 校验（Binding 探测无凭据，
 *       同时校验响应来源和对应请求的事务 ID）。</li>
 * </ul>
 * IPv4 和 IPv6 独立收集。绑定查询必须返回与发送目的地相同地址族的映射。
 * <p>
 * <b>线程模型</b>：同一个 socket 同时向多台服务器发请求，只有一个阻塞接收者，
 * 必须在 {@code ThreadPools.io()} 上调用，严禁 MC 主线程/Netty 事件循环调用。
 */
public final class StunClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/stun");

    /** STUN Binding Request 消息类型。 */
    private static final int TYPE_BINDING_REQUEST = 0x0001;
    /** STUN Binding Success Response 消息类型。 */
    private static final int TYPE_BINDING_SUCCESS = 0x0101;
    /** RFC 5389 固定 magic cookie。 */
    private static final int MAGIC_COOKIE = 0x2112A442;
    /** 属性：MAPPED-ADDRESS（RFC 3489 经典格式，兜底用）。 */
    private static final int ATTR_MAPPED_ADDRESS = 0x0001;
    /** 属性：XOR-MAPPED-ADDRESS（RFC 5389 推荐，优先用）。 */
    private static final int ATTR_XOR_MAPPED_ADDRESS = 0x0020;
    /** 地址族：IPv4。 */
    private static final int FAMILY_IPV4 = 0x01;
    private static final int FAMILY_IPV6 = 0x02;
    /** 首条映射可用后只给另一地址族一个短窗口，避免一条无响应的线路拖满 700ms。 */
    private static final long OTHER_FAMILY_NANOS = TimeUnit.MILLISECONDS.toNanos(120);

    /** 接收缓冲：STUN 探测响应很小，512 字节绰绰有余。 */
    private static final int RECV_BUF_BYTES = 512;

    private static final SecureRandom RANDOM = new SecureRandom();

    private StunClient() {
    }

    /**
     * 用给定 socket 向指定 STUN 服务器做一次 Binding 查询。
     * <p>
     * 会临时修改 socket 的 soTimeout，返回前恢复原值，随后打洞时还要复用该 socket。
     *
     * @param socket 已绑定的 UDP socket（不关闭，由调用方管理生命周期）
     * @param server STUN 服务器地址（须已解析；未解析地址由调用方过滤）
     * @return 服务器观测到的本机公网映射地址；超时/解析失败返回 empty
     */
    public static Optional<InetSocketAddress> query(DatagramSocket socket, InetSocketAddress server) {
        return probe(socket, List.of(server), true).values().stream().findFirst();
    }

    /**
     * 启动时需要比较不同目的地的映射，撮合时每种地址族只要首个有效结果。
     * 各服务器有独立事务号，同一事务的重发复用该号。只向尚未回复的服务器重发。
     * 同一 socket 不能交给多个接收线程，否则会互相取走响应。
     */
    static Map<InetSocketAddress, InetSocketAddress> probe(DatagramSocket socket,
            List<InetSocketAddress> servers, boolean firstOnly) {
        return probe(socket, servers, firstOnly, false);
    }

    /** 仅在需要备用端口时多收同一轮 IPv4 响应，不增加服务器或重发次数，仍共用 120ms 窗口。 */
    static Map<InetSocketAddress, InetSocketAddress> probe(DatagramSocket socket,
            List<InetSocketAddress> servers, boolean firstOnly, boolean extraMapping) {
        Map<InetSocketAddress, InetSocketAddress> replies = new LinkedHashMap<>();
        Map<InetSocketAddress, byte[]> pending = new LinkedHashMap<>();
        for (var server : servers) {
            if (server.isUnresolved() || server.getPort() == 0) continue;
            byte[] id = new byte[12];
            RANDOM.nextBytes(id);
            pending.put(server, id);
        }
        int originalTimeout;
        try {
            originalTimeout = socket.getSoTimeout();
        } catch (IOException e) {
            return replies;
        }
        // 首轮尽早发出，丢包时仍有一次补发机会。不可达的服务器不会串行拖慢其他探测。
        int attempts = firstOnly ? 2 : 3;
        long window = TimeUnit.MILLISECONDS.toNanos(firstOnly ? 350 : 500);
        long start = System.nanoTime();
        long budget = attempts * window;
        DatagramPacket recv = new DatagramPacket(new byte[RECV_BUF_BYTES], RECV_BUF_BYTES);
        try {
            for (int round = 1; round <= attempts && !pending.isEmpty(); round++) {
                for (var it = pending.entrySet().iterator(); it.hasNext();) {
                    var entry = it.next();
                    byte[] request = buildBindingRequest(entry.getValue());
                    try {
                        socket.send(new DatagramPacket(request, request.length, entry.getKey()));
                    } catch (IOException | IllegalArgumentException e) {
                        if (socket.isClosed()) return replies;
                        // 本机可能只有 IPv4 协议栈。不可发送的地址不占用其他线路的时间。
                        it.remove();
                        LOGGER.debug("STUN 发送失败: {}", e.getClass().getSimpleName());
                    }
                }
                while (!pending.isEmpty()) {
                    long remaining = Math.min(round * window, budget) - (System.nanoTime() - start);
                    if (remaining <= 0) break;
                    socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                    recv.setLength(RECV_BUF_BYTES);
                    try {
                        socket.receive(recv);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    var source = (InetSocketAddress) recv.getSocketAddress();
                    byte[] id = pending.get(source);
                    if (id == null) continue;
                    var mapped = parseResponse(Arrays.copyOf(recv.getData(), recv.getLength()), id);
                    if (mapped.isEmpty() || !sameFamily(source, mapped.get())) continue;
                    replies.put(source, mapped.get());
                    pending.remove(source);
                    if (firstOnly) {
                        if (!extraMapping || source.getAddress() instanceof Inet6Address) {
                            pending.keySet().removeIf(server -> sameFamily(server, source));
                        }
                        budget = Math.min(budget, System.nanoTime() - start + OTHER_FAMILY_NANOS);
                    }
                }
                if (System.nanoTime() - start >= budget || round * window >= budget) break;
            }
        } catch (IOException e) {
            LOGGER.debug("STUN 接收结束: {}", e.getClass().getSimpleName());
        } finally {
            try {
                socket.setSoTimeout(originalTimeout);
            } catch (IOException ignored) {
                // socket 已被并发关闭，无需恢复
            }
        }
        return replies;
    }

    private static boolean sameFamily(InetSocketAddress a, InetSocketAddress b) {
        return (a.getAddress() instanceof Inet6Address) == (b.getAddress() instanceof Inet6Address);
    }

    /** 构造 Binding Request 帧：20 字节头，无属性。 */
    private static byte[] buildBindingRequest(byte[] transactionId) {
        ByteBuffer buf = ByteBuffer.allocate(20);
        buf.putShort((short) TYPE_BINDING_REQUEST);
        buf.putShort((short) 0); // 消息长度：无属性为 0
        buf.putInt(MAGIC_COOKIE);
        buf.put(transactionId);
        return buf.array();
    }

    /**
     * 解析 Binding 响应：校验类型/长度/cookie/事务 ID，遍历属性提取映射地址。
     * XOR-MAPPED-ADDRESS 优先；只在其缺失时接受 MAPPED-ADDRESS。
     * 入站数据按不可信处理：任何越界/畸形都返回 empty 而不抛异常。
     */
    private static Optional<InetSocketAddress> parseResponse(byte[] data, byte[] expectTransactionId) {
        if (data.length < 20) {
            return Optional.empty();
        }
        ByteBuffer buf = ByteBuffer.wrap(data);
        int type = buf.getShort() & 0xFFFF;
        int msgLen = buf.getShort() & 0xFFFF;
        int cookie = buf.getInt();
        byte[] txId = new byte[12];
        buf.get(txId);
        if (type != TYPE_BINDING_SUCCESS || cookie != MAGIC_COOKIE
                || !Arrays.equals(txId, expectTransactionId)) {
            return Optional.empty();
        }
        if (msgLen != data.length - 20 || (msgLen & 3) != 0) return Optional.empty();
        int attrEnd = data.length;

        InetSocketAddress xorMapped = null;
        InetSocketAddress plainMapped = null;
        int pos = 20;
        // 逐属性扫描；属性按 4 字节对齐（RFC 5389 15 节）
        while (pos + 4 <= attrEnd) {
            int attrType = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            int attrLen = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            int valueStart = pos + 4;
            if (valueStart + attrLen > attrEnd) {
                return Optional.empty();
            }
            if (attrType == ATTR_XOR_MAPPED_ADDRESS) {
                xorMapped = parseAddressAttr(data, valueStart, attrLen, true);
            } else if (attrType == ATTR_MAPPED_ADDRESS && plainMapped == null) {
                plainMapped = parseAddressAttr(data, valueStart, attrLen, false);
            }
            pos = valueStart + attrLen;
            if ((attrLen & 3) != 0) {
                pos += 4 - (attrLen & 3); // 补齐到 4 字节边界
            }
        }
        return Optional.ofNullable(xorMapped != null ? xorMapped : plainMapped);
    }

    /**
     * 解析 (XOR-)MAPPED-ADDRESS 属性值：
     * <pre>
     * byte  0      保留
     * byte  1      地址族（0x01=IPv4，0x02=IPv6）
     * uint16 2-3   端口（XOR 版与 cookie 高 16 位异或）
     * byte[] 4-    地址（IPv4 与 cookie 异或，IPv6 与 cookie + 事务号异或）
     * </pre>
     */
    private static InetSocketAddress parseAddressAttr(byte[] data, int start, int len, boolean xor) {
        if (len != 8 && len != 20) return null;
        int family = data[start + 1] & 0xFF;
        if (family != (len == 20 ? FAMILY_IPV6 : FAMILY_IPV4)) return null;
        int port = ((data[start + 2] & 0xFF) << 8) | (data[start + 3] & 0xFF);
        byte[] addr = Arrays.copyOfRange(data, start + 4, start + len);
        if (xor) {
            port ^= MAGIC_COOKIE >>> 16;
            // RFC 8489 §14.2。已校验过的报文头第 4 至 19 字节正好是完整的 128 位掩码。
            for (int i = 0; i < addr.length; i++) addr[i] ^= data[4 + i];
        }
        try {
            InetAddress ip = InetAddress.getByAddress(addr);
            if ((ip instanceof Inet6Address) != (family == FAMILY_IPV6)
                    || port == 0 || ip.isAnyLocalAddress() || ip.isMulticastAddress()) {
                return null;
            }
            return new InetSocketAddress(ip, port);
        } catch (IOException e) {
            return null;
        }
    }
}
