package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.netproto.ControlClient;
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

class P2PSessionsRelayTest {
    /** 本机 UDP 黑洞 + 真实 TCP 中转注册。预备期间不得通知上层，中心指令到达才交付。 */
    @Test
    void preparedConnectionIsSharedAndOnlyBrokerMayChooseRelay() throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        var relay = new ControlServer(loopback.getHostAddress(), 0);
        var registrations = new LinkedBlockingQueue<UUID>();
        relay.on(MessageType.RELAY_REGISTER, (c, m) -> {
            UUID self = UUID.fromString(m.json().get("clientId").getAsString());
            c.setPeerId(self);
            registrations.add(self);
        });
        var broker = new ControlServer(loopback.getHostAddress(), 0);
        var results = new LinkedBlockingQueue<ControlMessage>();
        broker.on(MessageType.HELLO, (c, m) -> {
            c.setPeerId(UUID.randomUUID());
            c.send(m.reply(MessageType.HELLO_ACK, null, null));
        });
        var clients = new LinkedBlockingQueue<imsng.player_to_player.netproto.ControlConnection>();
        broker.on(MessageType.P2P_KEY_REPORT, (c, m) -> clients.add(c));
        broker.on(MessageType.P2P_RESULT, (c, m) -> results.add(m));
        var ctx = NodeContext.get();
        UUID self = UUID.randomUUID(), peer = UUID.randomUUID(), previous = ctx.clientId();
        NatInfo oldNat = ctx.natInfo();
        ctx.setClientId(self);
        ctx.setNatInfo(NatInfo.UNKNOWN);
        var ready = new LinkedBlockingQueue<String>();
        relay.start();
        broker.start();
        var client = new ControlClient(loopback.getHostAddress(), broker.boundPort());
        try (var silent = new DatagramSocket(0, loopback)) {
            var conn = client.connect();
            conn.request(ControlMessage.of(MessageType.HELLO)).get(5, TimeUnit.SECONDS);
            RelayConnector.configure(loopback.getHostAddress(), relay.boundPort());
            P2PSessions.register(client, conn);
            P2PSessions.addListener((id, remote, transport, initiator) -> ready.add(id));
            var server = clients.poll(5, TimeUnit.SECONDS);
            assertNotNull(server);
            String session = UUID.randomUUID().toString();
            JsonObject exchange = new JsonObject();
            exchange.addProperty("peerClientId", peer.toString());
            exchange.addProperty("sessionId", session);
            exchange.addProperty("ip", loopback.getHostAddress());
            exchange.addProperty("port", silent.getLocalPort());
            exchange.addProperty("relayPreparation", true);
            server.send(ControlMessage.of(MessageType.P2P_ENDPOINT_EXCHANGE, exchange));
            assertEquals(self, registrations.poll(3, TimeUnit.SECONDS));
            var offer = results.poll(4, TimeUnit.SECONDS);
            assertNotNull(offer);
            assertTrue(offer.json().get("relayPrepared").getAsBoolean());
            assertTrue(ready.isEmpty());
            assertNull(P2PSessions.get(session));
            var confirm = server.request(ControlMessage.of(MessageType.P2P_USE_RELAY, exchange));
            assertEquals(session, ready.poll(3, TimeUnit.SECONDS));
            var accepted = confirm.get(3, TimeUnit.SECONDS);
            assertTrue(accepted.json().get("ready").getAsBoolean());
            assertEquals(session, accepted.json().get("sessionId").getAsString());
            assertInstanceOf(RelayClient.class, P2PSessions.get(session));
            assertSame(RelayConnector.getOrConnect(), RelayConnector.getOrConnect());
            // 同一 TCP 通道上的后续请求作为屏障，重复决定不得再次触发组宿主。
            exchange.remove(imsng.player_to_player.netproto.Protocol.RID_FIELD);
            server.send(ControlMessage.of(MessageType.P2P_USE_RELAY, exchange));
            conn.request(ControlMessage.of(MessageType.HELLO)).get(5, TimeUnit.SECONDS);
            assertTrue(ready.isEmpty());
            assertTrue(registrations.isEmpty(), "共享同一控制连接时不应重复登记");
        } finally {
            P2PSessions.closeAll();
            RelayConnector.closeAll();
            client.close();
            broker.stop();
            relay.stop();
            ctx.setClientId(previous);
            ctx.setNatInfo(oldNat);
        }
        assertFalse(RelayConnector.available());
    }
}
