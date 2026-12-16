package imsng.player_to_player.p2p;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 仅在本机回答 Binding 请求，测试不需要外部 STUN 服务。 */
class StunClientTest {
    @Test
    void optionalSecondMappingIsCollectedFromTheSameSocketAndKeepsTheFirst() throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        try (var client = new DatagramSocket(0, loopback); var a = new DatagramSocket(0, loopback);
             var b = new DatagramSocket(0, loopback)) {
            var first = (InetSocketAddress) a.getLocalSocketAddress();
            var second = (InetSocketAddress) b.getLocalSocketAddress();
            var query = CompletableFuture.supplyAsync(() -> StunClient.probe(client, List.of(first, second), true, true));
            var firstRequest = receive(a);
            var secondRequest = receive(b);
            assertEquals(firstRequest.getPort(), secondRequest.getPort());
            reply(a, firstRequest, 31001, 12);
            reply(b, secondRequest, 32001, 12);
            var results = query.get(2, TimeUnit.SECONDS);
            assertEquals(31001, results.get(first).getPort());
            assertEquals(32001, results.get(second).getPort());
        }
    }

    @Test
    void oneSocketCollectsBothFamiliesEvenWhenIpv4RepliesFirst() throws Exception {
        var v4 = InetAddress.getByName("127.0.0.1");
        var v6 = InetAddress.getByName("::1");
        assumeTrue(!Boolean.getBoolean("java.net.preferIPv4Stack")
                && java.net.NetworkInterface.getByInetAddress(v6) != null);
        try (var client = new DatagramSocket(0); var a = new DatagramSocket(0, v4);
             var b = new DatagramSocket(0, v6)) {
            var first = (InetSocketAddress) a.getLocalSocketAddress();
            var second = (InetSocketAddress) b.getLocalSocketAddress();
            var query = CompletableFuture.supplyAsync(() -> StunClient.probe(client, List.of(first, second), true));
            var request4 = receive(a);
            var request6 = receive(b);
            assertEquals(client.getLocalPort(), request6.getPort());
            reply(a, request4, 31001, 12);
            var address = InetAddress.getByName("2001:db8:1234:5678:11:2233:4455:6677");
            reply6(b, request6, address, 32853, true);
            var replies = query.get(2, TimeUnit.SECONDS);
            assertEquals(31001, replies.get(first).getPort());
            assertEquals(new InetSocketAddress(address, 32853), replies.get(second),
                    "首个 IPv4 响应不得提前结束 IPv6 查询");
        }
    }

    @Test
    void supportsPlainIpv6AndRejectsResponsesOfTheWrongFamily() throws Exception {
        var v6 = InetAddress.getByName("::1");
        assumeTrue(!Boolean.getBoolean("java.net.preferIPv4Stack")
                && java.net.NetworkInterface.getByInetAddress(v6) != null);
        try (var client = new DatagramSocket(0); var server = new DatagramSocket(0, v6)) {
            var query = CompletableFuture.supplyAsync(() ->
                    StunClient.query(client, (InetSocketAddress) server.getLocalSocketAddress()));
            var request = receive(server);
            reply(server, request, 2345, 12);
            var address = InetAddress.getByName("2001:db8::7");
            reply6(server, request, address, 31002, false);
            assertEquals(new InetSocketAddress(address, 31002), query.get(2, TimeUnit.SECONDS).orElseThrow());
        }
    }

    /** 用 16 字节测试地址编码一份完整的 STUN 响应，掩码由 cookie 和该请求的事务号构成。 */
    private static void reply6(DatagramSocket server, DatagramPacket request, InetAddress address,
                               int port, boolean xor) throws IOException {
        var response = ByteBuffer.allocate(44);
        response.putShort((short) 0x0101).putShort((short) 24).put(request.getData(), 4, 16);
        response.putShort((short) (xor ? 0x20 : 1)).putShort((short) 20).putShort((short) 2);
        response.putShort((short) (xor ? port ^ 0x2112 : port));
        byte[] bytes = address.getAddress();
        for (int i = 0; i < 16; i++) {
            response.put((byte) (xor ? bytes[i] ^ request.getData()[4 + i] : bytes[i]));
        }
        server.send(new DatagramPacket(response.array(), 44, request.getSocketAddress()));
    }

    @Test
    void repliesAreMatchedPerServerEvenWhenTheFirstServerIsSilent() throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        try (var client = new DatagramSocket(0, loopback); var silent = new DatagramSocket(0, loopback);
             var available = new DatagramSocket(0, loopback)) {
            var first = (InetSocketAddress) silent.getLocalSocketAddress();
            var second = (InetSocketAddress) available.getLocalSocketAddress();
            var query = CompletableFuture.supplyAsync(() -> StunClient.probe(client, List.of(first, second), true));
            var a = receive(silent);
            var b = receive(available);
            assertEquals(client.getLocalPort(), a.getPort());
            assertEquals(a.getPort(), b.getPort());
            reply(available, a, 1234, 12);
            reply(available, b, 3456, 12);
            var replies = query.get(2, TimeUnit.SECONDS);
            assertEquals(1, replies.size());
            assertEquals(3456, replies.get(second).getPort());
        }
    }

    @Test
    void onlyAcceptsTheQueriedServerAndACompleteMappedAddress() throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        try (var client = new DatagramSocket(0, loopback); var stun = new DatagramSocket(0, loopback);
             var unrelated = new DatagramSocket(0, loopback)) {
            client.setSoTimeout(1234);
            var query = CompletableFuture.supplyAsync(() ->
                    StunClient.query(client, (InetSocketAddress) stun.getLocalSocketAddress()));
            var request = receive(stun);
            // 即使事务号相同，也不能让另一来源、截断报文或无效端口覆盖真实映射。
            reply(unrelated, request, 1234, 12);
            reply(stun, request, 2345, 16);
            reply(stun, request, 0, 12);
            reply(stun, request, 3456, 12);
            assertEquals(3456, query.get(2, TimeUnit.SECONDS).orElseThrow().getPort());
            assertEquals(1234, client.getSoTimeout());
        }
    }

    static DatagramPacket receive(DatagramSocket server) throws IOException {
        server.setSoTimeout(2000);
        var request = new DatagramPacket(new byte[64], 64);
        server.receive(request);
        assertEquals(20, request.getLength());
        return request;
    }

    static void reply(DatagramSocket server, DatagramPacket request, int port, int declared) throws IOException {
        var response = ByteBuffer.allocate(32);
        response.putShort((short) 0x0101).putShort((short) declared).put(request.getData(), 4, 16);
        response.putShort((short) 0x0020).putShort((short) 8).putShort((short) 1);
        response.putShort((short) (port ^ 0x2112)).putInt(0x7f000001 ^ 0x2112a442);
        server.send(new DatagramPacket(response.array(), 32, request.getSocketAddress()));
    }
}
