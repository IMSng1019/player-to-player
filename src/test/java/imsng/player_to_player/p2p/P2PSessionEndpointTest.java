package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class P2PSessionEndpointTest {
    @Test
    void occupiedStartupPortCannotLeakIntoConcurrentSessionsAndSymmetricLabelsAllowProbing() throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        var broker = new ControlServer(loopback.getHostAddress(), 0);
        var clients = new LinkedBlockingQueue<ControlConnection>();
        var keys = new LinkedBlockingQueue<JsonObject>();
        var results = new LinkedBlockingQueue<ControlMessage>();
        var ready = new LinkedBlockingQueue<P2PTransport>();
        broker.on(MessageType.HELLO, (c, m) -> {
            c.setPeerId(UUID.randomUUID());
            c.send(m.reply(MessageType.HELLO_ACK, null, null));
        });
        broker.on(MessageType.P2P_KEY_REPORT, (c, m) -> {
            clients.add(c);
            keys.add(m.json());
        });
        broker.on(MessageType.P2P_RESULT, (c, m) -> results.add(m));
        broker.start();
        var ctx = NodeContext.get();
        var previous = ctx.natInfo();
        var client = new ControlClient(loopback.getHostAddress(), broker.boundPort());
        try (var occupied = new DatagramSocket(0); var peer = new DatagramSocket(0, loopback)) {
            // 旧端口仍由游戏通道占用，本次无外部 STUN。两次准备都必须保留独立 socket。
            ctx.setNatInfo(new NatInfo(NatType.SYMMETRIC, loopback.getHostAddress(),
                    occupied.getLocalPort(), occupied.getLocalPort()));
            var connection = client.connect();
            connection.request(ControlMessage.of(MessageType.HELLO)).get(3, TimeUnit.SECONDS);
            P2PSessions.register(client, connection);
            P2PSessions.addListener((id, remote, transport, initiator) -> ready.add(transport));
            var server = clients.poll(3, TimeUnit.SECONDS);
            assertNotNull(server);
            assertEquals(!Boolean.getBoolean("java.net.preferIPv4Stack"),
                    keys.poll(3, TimeUnit.SECONDS).has("ipv6"), "客户端应在本次控制连接上声明 IPv6 能力");
            String first = UUID.randomUUID().toString();
            String second = UUID.randomUUID().toString();
            int portA = prepare(server, first);
            int portB = prepare(server, second);
            assertNotEquals(portA, portB);
            assertNotEquals(occupied.getLocalPort(), portA);
            assertNotEquals(occupied.getLocalPort(), portB);

            // 对方有可达端口。即使双方启动时都判为对称型，仍应尝试并严格核验公钥。
            var key = SessionCrypto.generateKeyPair();
            var exchange = new JsonObject();
            exchange.addProperty("sessionId", second);
            exchange.addProperty("peerClientId", UUID.randomUUID().toString());
            exchange.addProperty("initiator", true);
            exchange.addProperty("peerKeyFingerprint", KeyFingerprint.of(key));
            exchange.addProperty("sessionEndpoint", true);
            exchange.addProperty("natType", NatType.SYMMETRIC.name());
            exchange.addProperty("ip", loopback.getHostAddress());
            exchange.addProperty("port", peer.getLocalPort());
            server.send(ControlMessage.of(MessageType.P2P_ENDPOINT_EXCHANGE, exchange));
            var remote = HolePuncher.punch(peer, null, second, false, key,
                    KeyFingerprint.of(P2PSessions.sessionKeyPair()));
            try {
                assertEquals(portB, remote.peer().getPort());
                var result = results.poll(3, TimeUnit.SECONDS);
                assertNotNull(result);
                assertTrue(result.json().get("success").getAsBoolean());
                assertTrue(result.hasRid(), "新端即使关闭中转也要等双端成功确认");
                assertTrue(ready.isEmpty(), "单端密钥校验通过不能提前交付");
                var decision = new JsonObject();
                decision.addProperty("direct", true);
                server.send(result.reply(MessageType.P2P_RESULT, decision, null));
                var local = assertInstanceOf(P2PChannel.class, ready.poll(3, TimeUnit.SECONDS));
                assertEquals(peer.getLocalPort(), local.peer().getPort());
                var payloads = new LinkedBlockingQueue<byte[]>();
                remote.setReceiver(payloads::add);
                local.send(new byte[]{4, 2});
                assertArrayEquals(new byte[]{4, 2}, payloads.poll(3, TimeUnit.SECONDS));
            } finally {
                remote.close();
            }
            P2PSessions.closeAll();
            // 未开始打洞和已建通道两种 socket 必须一起回收。
            try (var unused = new DatagramSocket(portA); var used = new DatagramSocket(portB)) {
                assertTrue(unused.isBound() && used.isBound());
            }
        } finally {
            P2PSessions.closeAll();
            ctx.setNatInfo(previous);
            client.close();
            broker.stop();
        }
    }

    private static int prepare(ControlConnection server, String id) throws Exception {
        var json = new JsonObject();
        json.addProperty("sessionId", id);
        json.addProperty("prepareEndpoint", true);
        var reply = server.request(ControlMessage.of(MessageType.P2P_ENDPOINT_EXCHANGE, json))
                .get(2, TimeUnit.SECONDS);
        assertEquals(id, reply.json().get("sessionId").getAsString());
        var nat = NatInfo.fromJson(reply.json().getAsJsonObject("nat"));
        assertEquals(0, nat.publicPort(), "不同本地端口不能复用登录映射");
        assertTrue(nat.localPort() > 0);
        return nat.localPort();
    }
}
