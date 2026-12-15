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

/** 仅在本机回答 Binding 请求，测试不需要外部 STUN 服务。 */
class StunClientTest {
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
