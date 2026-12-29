package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.PlayerTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 TCP 连接，使用与物理服相同的 PLAY 配对入口；不需要真实账号。 */
class ControlLoginBindingTest {
    private final UUID id = UUID.randomUUID();
    private final GameProfile profile = new GameProfile(id, "LocalTest");
    private final String host = InetAddress.getLoopbackAddress().getHostAddress();

    private ControlServer open(Path root, boolean online) {
        var config = new GlobalConfig();
        config.requirePlayBindingOffline = !online;
        var server = new ControlServer(host, 0);
        server.on(MessageType.HELLO, new HelloHandler(config, new ComputeTable(),
                new EnvironmentSnapshotManager(root.resolve("world"), root.resolve("cache"), List.of(), 10),
                "fixture", new PlayerTable(), null, online));
        server.on(MessageType.EXIT_STATUS, (conn, msg) -> conn.send(msg.reply(MessageType.EXIT_STATUS, null, null)));
        server.on(MessageType.CHUNK_CLAIM_REQUEST, (conn, msg) ->
                conn.send(msg.reply(MessageType.CHUNK_CLAIM_RESPONSE, null, null)));
        server.onDisconnect(conn -> HelloHandler.unregister(conn.peerId(), conn));
        server.start();
        return server;
    }

    private ControlMessage hello(ControlConnection conn, UUID nonce, boolean reconnect) throws Exception {
        var body = new JsonObject();
        body.addProperty("version", Protocol.VERSION);
        body.addProperty("mode", "client");
        body.addProperty("clientId", id.toString());
        body.addProperty("playerName", profile.getName());
        if (nonce != null) body.addProperty(reconnect ? "exitBinding" : "monitorBinding", nonce.toString());
        var response = conn.request(ControlMessage.of(MessageType.HELLO, body)).get(4, TimeUnit.SECONDS);
        assertEquals(MessageType.HELLO_ACK, response.type());
        assertFalse(response.json().toString().contains(String.valueOf(nonce)));
        return response;
    }

    @Test
    void exitOnlyHintCannotSubstituteForThePlayProof(@TempDir Path root) throws Exception {
        var center = open(root, true);
        var client = new ControlClient(host, center.boundPort());
        try {
            var body = new JsonObject();
            body.addProperty("version", Protocol.VERSION);
            body.addProperty("mode", "client");
            body.addProperty("clientId", id.toString());
            body.addProperty("playerName", profile.getName());
            body.addProperty("exitOnly", true);
            var response = client.connect().request(ControlMessage.of(MessageType.HELLO, body)).get(4, TimeUnit.SECONDS);
            assertFalse(response.json().get("accepted").getAsBoolean());
            assertNull(HelloHandler.connectionOf(id));
        } finally {
            client.close();
            center.stop();
            HelloHandler.clearAll();
        }
    }

    @Test
    void controlMayArriveFirstButOnlyAnExactLoginCanPublish(@TempDir Path root) throws Exception {
        ControlServer center = open(root, true);
        var first = new ControlClient(host, center.boundPort());
        var second = new ControlClient(host, center.boundPort());
        var third = new ControlClient(host, center.boundPort());
        try {
            var connection = first.connect();
            UUID nonce = UUID.randomUUID();
            var waiting = hello(connection, nonce, false);
            assertTrue(waiting.json().get("playBindingPending").getAsBoolean());
            assertNull(HelloHandler.connectionOf(id));
            assertEquals(MessageType.ERROR, connection.request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST))
                    .get(4, TimeUnit.SECONDS).type());
            MonitorAccess.SERVER.play(profile, nonce, true);
            var accepted = hello(connection, nonce, false);
            assertTrue(accepted.json().get("accepted").getAsBoolean());
            var current = HelloHandler.connectionOf(id);
            assertNotNull(current);
            assertEquals(profile, MonitorAccess.SERVER.profile(current));
            assertFalse(hello(second.connect(), null, false).json().get("accepted").getAsBoolean());
            UUID different = UUID.randomUUID();
            MonitorAccess.SERVER.play(new GameProfile(UUID.randomUUID(), profile.getName()), different, true);
            assertFalse(hello(third.connect(), different, false).json().get("accepted").getAsBoolean());
            assertSame(current, HelloHandler.connectionOf(id));
            assertEquals(MessageType.CHUNK_CLAIM_RESPONSE, connection.request(
                    ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST)).get(4, TimeUnit.SECONDS).type());
        } finally {
            first.close();
            second.close();
            third.close();
            center.stop();
            HelloHandler.clearAll();
        }
    }

    @Test
    void exitReconnectCannotAcquireOwnershipOrMonitorOrReplaceNextLogin(@TempDir Path root) throws Exception {
        ControlServer center = open(root, false);
        var first = new ControlClient(host, center.boundPort());
        var exit = new ControlClient(host, center.boundPort());
        var replacement = new ControlClient(host, center.boundPort());
        var expired = new ControlClient(host, center.boundPort());
        try {
            UUID key = UUID.randomUUID();
            MonitorAccess.SERVER.play(profile, key, false);
            assertTrue(hello(first.connect(), key, false).json().get("accepted").getAsBoolean());
            first.close();
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (HelloHandler.connectionOf(id) != null && System.nanoTime() < limit) TimeUnit.MILLISECONDS.sleep(10);
            assertNull(HelloHandler.connectionOf(id));
            var reconnect = exit.connect();
            assertTrue(hello(reconnect, key, true).json().get("accepted").getAsBoolean());
            assertNull(MonitorAccess.SERVER.profile(HelloHandler.connectionOf(id)));
            assertEquals(MessageType.EXIT_STATUS, reconnect.request(
                    ControlMessage.of(MessageType.EXIT_STATUS)).get(3, TimeUnit.SECONDS).type());
            for (var type : List.of(MessageType.CHUNK_CLAIM_REQUEST, MessageType.HELLO,
                    MessageType.ENV_PREFLIGHT, MessageType.P2P_KEY_REPORT, MessageType.TICK_COMMIT, MessageType.METADATA_CHANGE)) {
                assertEquals(MessageType.ERROR, reconnect.request(ControlMessage.of(type)).get(3, TimeUnit.SECONDS).type());
            }
            UUID newKey = UUID.randomUUID();
            MonitorAccess.SERVER.play(profile, newKey, false);
            assertTrue(hello(replacement.connect(), newKey, false).json().get("accepted").getAsBoolean());
            var current = HelloHandler.connectionOf(id);
            assertFalse(hello(expired.connect(), key, true).json().get("accepted").getAsBoolean());
            assertSame(current, HelloHandler.connectionOf(id));
        } finally {
            first.close();
            exit.close();
            replacement.close();
            expired.close();
            center.stop();
            HelloHandler.clearAll();
        }
    }
}
