package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.PlayerDirectory;
import imsng.player_to_player.group.SessionMessages;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 分离已发布、新主还没有建立计算服 IPC 的真实双向控制连接。 */
class WorkerCommandForwardingTest {
    private static final String ADDRESS = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer server = new ControlServer(ADDRESS, 0);
    private final UUID player = UUID.randomUUID();
    private final UUID previous = NodeContext.get().clientId();
    private ControlClient client;
    private ControlConnection incoming;
    private ControlConnection remote;

    @BeforeEach void connect() throws Exception {
        var accepted = new CompletableFuture<ControlConnection>();
        server.on(MessageType.HELLO, (connection, message) -> {
            connection.setPeerId(player);
            accepted.complete(connection);
            connection.send(message.reply(MessageType.HELLO_ACK, null, null));
        });
        server.start();
        client = new ControlClient(ADDRESS, server.boundPort());
        NodeContext.get().setClientId(player);
        remote = client.connect();
        WorkerProcess.registerForwarders(client, remote);
        remote.request(ControlMessage.of(MessageType.HELLO)).get(5, TimeUnit.SECONDS);
        incoming = accepted.get(5, TimeUnit.SECONDS);
    }

    @AfterEach void disconnect() {
        WorkerProcess.clearForwarders(remote);
        if (client != null) client.close();
        server.stop();
        SessionMessages.SESSION.update(null, player);
        NodeContext.get().setClientId(previous);
    }

    @Test
    void newHostAcknowledgesCommandsBeforeWorkerAttaches() throws Exception {
        assertFalse(WorkerProcess.isRunning());

        // 目标组已生效，但原版世界还没有启动。必须明确传送尚未执行，中心才可安全重询。
        JsonObject tp = new JsonObject();
        tp.addProperty("execute", true);
        tp.addProperty("command", "execute in minecraft:overworld run teleport Beta -1603.5 135 811.5");
        tp.addProperty("dimension", "minecraft:overworld");
        tp.addProperty("teleportChunk", "minecraft:overworld;-101;50");
        tp.addProperty("teleportPlayer", player.toString());
        var pending = send(incoming, tp);
        assertFalse(pending.json().get("executed").getAsBoolean());
        assertTrue(pending.json().get("teleportPending").getAsBoolean());
        assertEquals("switching", pending.json().get("teleportWait").getAsString());

        // 不把缺少半个落点的帧和普通命令变成可重试操作，避免新主稍后多执行一次。
        tp.remove("teleportChunk");
        var invalid = send(incoming, tp);
        assertFalse(invalid.json().get("executed").getAsBoolean());
        assertFalse(invalid.json().has("teleportPending"));
        assertNotEquals(pending.rid(), invalid.rid());

        JsonObject give = new JsonObject();
        give.addProperty("execute", true);
        give.addProperty("command", "give Beta diamond 3");
        var rejected = send(incoming, give);
        assertFalse(rejected.json().get("executed").getAsBoolean());
        assertFalse(rejected.json().has("teleportPending"));
        assertFalse(rejected.json().get("message").getAsString().isBlank());
    }

    private static ControlMessage send(ControlConnection connection, JsonObject data) throws Exception {
        var reply = connection.request(ControlMessage.of(MessageType.COMMAND_RELAY, data))
                .get(3, TimeUnit.SECONDS);
        assertEquals(MessageType.COMMAND_RELAY, reply.type());
        assertTrue(reply.hasRid());
        return reply;
    }

    @Test
    void feedbackSurvivesATunnelSwitchButCannotTargetAnotherPlayerOrExecuteAnything() throws Exception {
        var messages = SessionMessages.SESSION;
        UUID newHost = UUID.randomUUID();
        messages.update(new PlayerDirectory.Snapshot(newHost, List.of(
                new PlayerDirectory.Entry(player, "Beta", newHost, false))), player);
        messages.drain(newHost);
        JsonObject note = new JsonObject();
        note.addProperty("feedbackTo", player.toString());
        note.addProperty("message", "传送完成");
        incoming.send(ControlMessage.of(MessageType.COMMAND_RELAY, note.deepCopy()));
        note.addProperty("execute", true);
        incoming.send(ControlMessage.of(MessageType.COMMAND_RELAY, note.deepCopy()));
        note.remove("execute");
        note.addProperty("feedbackTo", newHost.toString());
        incoming.send(ControlMessage.of(MessageType.COMMAND_RELAY, note));
        // 同一 TCP 管线的探活应答到达时，前面三帧都已处理。
        incoming.request(ControlMessage.of(MessageType.PING)).get(5, TimeUnit.SECONDS);
        assertTrue(messages.drain(player).isEmpty());
        assertEquals(List.of(new SessionMessages.Line(null, "传送完成")), messages.drain(newHost));
        assertTrue(messages.drain(newHost).isEmpty());
    }
}
