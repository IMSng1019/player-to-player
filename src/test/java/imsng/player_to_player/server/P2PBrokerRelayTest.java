package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.p2p.NatInfo;
import imsng.player_to_player.p2p.NatType;
import imsng.player_to_player.registry.PlayerTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 真实双连接，验证中转预备不能单方面替换已经选中的直连。 */
class P2PBrokerRelayTest {
    private final String host = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer center = new ControlServer(host, 0);

    @Test
    void lateNatAndConfirmedHostRegistrationAreUsedInTheSameSession(@TempDir Path temp) throws Exception {
        var config = new GlobalConfig();
        config.serverActsAsRelay = true;
        config.relayPort = 25581;
        center.on(MessageType.HELLO, new HelloHandler(config, new ComputeTable(),
                new EnvironmentSnapshotManager(temp.resolve("world"), temp.resolve("cache"), List.of(), 10),
                "test", new PlayerTable(), null));
        center.onDisconnect(c -> { if (c.peerId() != null) HelloHandler.unregister(c.peerId(), c); });
        P2PBrokerHandlers.register(center, config);
        center.start();
        try (Peer first = new Peer(); Peer second = new Peer()) {
            // HELLO 先于 NAT 检测。发起方补报后立刻请求连接，接待方必须拿到新端点。
            var key = new JsonObject();
            key.addProperty("fingerprint", "a".repeat(64));
            key.addProperty("relayBarrier", true);
            key.add("nat", new NatInfo(NatType.PORT_RESTRICTED_CONE, host, 12345, 12345).toJson());
            first.connection.send(ControlMessage.of(MessageType.P2P_KEY_REPORT, key));
            second.connection.send(ControlMessage.of(MessageType.P2P_KEY_REPORT, key));
            // 控制通道的有序往返，保证接待方的能力协商已结束。
            second.confirm(UUID.randomUUID().toString());
            String id = first.connect(second);
            first.exchange(id);
            var exchange = second.received.poll(5, TimeUnit.SECONDS);
            assertNotNull(exchange);
            assertEquals(12345, exchange.json().get("port").getAsInt());
            first.failure(id);
            var use = second.received.poll(5, TimeUnit.SECONDS);
            assertNotNull(use);
            assertEquals(MessageType.P2P_USE_RELAY, use.type());
            assertTrue(use.hasRid());
            assertTrue(first.received.isEmpty(), "接待方未登记时不得通知请求方发送游戏数据");
            JsonObject reply = new JsonObject();
            reply.addProperty("sessionId", id);
            reply.addProperty("ready", true);
            second.connection.send(use.reply(MessageType.P2P_USE_RELAY, reply, null));
            assertEquals(id, first.receive(MessageType.P2P_USE_RELAY));
        } finally {
            center.stop();
        }
    }

    @Test
    void bothMustOfferAndLateDirectCannotOverrideRelay(@TempDir Path temp) throws Exception {
        var config = new GlobalConfig();
        config.serverActsAsRelay = true;
        config.relayPort = 25581;
        center.on(MessageType.HELLO, new HelloHandler(config, new ComputeTable(),
                new EnvironmentSnapshotManager(temp.resolve("world"), temp.resolve("cache"), List.of(), 10),
                "test", new PlayerTable(), null));
        center.onDisconnect(c -> { if (c.peerId() != null) HelloHandler.unregister(c.peerId(), c); });
        P2PBrokerHandlers.register(center, config);
        center.start();
        try (Peer first = new Peer(); Peer second = new Peer()) {
            String id = first.connect(second);
            assertTrue(first.exchange(id));
            assertTrue(second.exchange(id));
            first.offer(id);
            first.offer(id);
            // 一方重复预备不构成双端预备。另一方直连成功时仍能选择 UDP。
            second.success(id);
            assertTrue(first.confirm(id));

            id = second.connect(first);
            assertTrue(first.exchange(id));
            assertTrue(second.exchange(id));
            first.offer(id);
            second.offer(id);
            assertEquals(id, second.receive(MessageType.P2P_USE_RELAY));
            assertEquals(id, first.receive(MessageType.P2P_USE_RELAY));
            assertFalse(first.confirm(id));
            assertFalse(second.confirm(id));

            // 旧端不支持预备，在原有 P2P_RESULT 失败时仍会给两端下发中转。
            second.reportKey(false);
            id = second.connect(first);
            assertFalse(first.exchange(id));
            assertFalse(second.exchange(id));
            second.failure(id);
            assertEquals(id, first.receive(MessageType.P2P_USE_RELAY));
            assertEquals(id, second.receive(MessageType.P2P_USE_RELAY));

            config.serverActsAsRelay = false;
            second.reportKey(true);
            id = second.connect(first);
            assertFalse(first.exchange(id));
            assertFalse(second.exchange(id));
            first.success(id);
            second.success(id);
        } finally {
            center.stop();
        }
    }

    private final class Peer implements AutoCloseable {
        final UUID id = UUID.randomUUID();
        final ControlClient client = new ControlClient(host, center.boundPort());
        final LinkedBlockingQueue<ControlMessage> received = new LinkedBlockingQueue<>();
        final ControlConnection connection;

        Peer() throws Exception {
            client.on(MessageType.P2P_ENDPOINT_EXCHANGE, (c, m) -> received.add(m));
            client.on(MessageType.P2P_USE_RELAY, (c, m) -> received.add(m));
            connection = client.connect();
            JsonObject hello = new JsonObject();
            hello.addProperty("version", Protocol.VERSION);
            hello.addProperty("playerName", "Tester");
            hello.addProperty("clientId", id.toString());
            assertTrue(connection.request(ControlMessage.of(MessageType.HELLO, hello))
                    .get(5, TimeUnit.SECONDS).json().get("accepted").getAsBoolean());
            reportKey(true);
        }

        void reportKey(boolean accelerated) {
            JsonObject key = new JsonObject();
            key.addProperty("fingerprint", "a".repeat(64));
            if (accelerated) key.addProperty("relayPreparation", true);
            connection.send(ControlMessage.of(MessageType.P2P_KEY_REPORT, key));
        }

        String connect(Peer target) throws Exception {
            JsonObject request = new JsonObject();
            request.addProperty("targetClientId", target.id.toString());
            return connection.request(ControlMessage.of(MessageType.P2P_CONNECT_REQUEST, request))
                    .get(5, TimeUnit.SECONDS).json().get("sessionId").getAsString();
        }

        boolean exchange(String session) throws Exception {
            ControlMessage m = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(m);
            assertEquals(MessageType.P2P_ENDPOINT_EXCHANGE, m.type());
            assertEquals(session, m.json().get("sessionId").getAsString());
            return m.json().has("relayPreparation") && m.json().get("relayPreparation").getAsBoolean();
        }

        String receive(MessageType type) throws Exception {
            ControlMessage m = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(m);
            assertEquals(type, m.type());
            return m.json().get("sessionId").getAsString();
        }

        ControlMessage result(String session, boolean success) {
            JsonObject json = new JsonObject();
            json.addProperty("sessionId", session);
            json.addProperty("success", success);
            return ControlMessage.of(MessageType.P2P_RESULT, json);
        }

        void offer(String session) {
            ControlMessage message = result(session, false);
            message.json().addProperty("relayPrepared", true);
            connection.send(message);
        }

        boolean confirm(String session) throws Exception {
            return connection.request(result(session, true)).get(5, TimeUnit.SECONDS)
                    .json().get("direct").getAsBoolean();
        }

        void success(String session) { connection.send(result(session, true)); }
        void failure(String session) { connection.send(result(session, false)); }
        @Override public void close() { client.close(); }
    }
}
