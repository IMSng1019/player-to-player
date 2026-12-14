package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.registry.PlayerTable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** 通过实际 HELLO 与 CHAT_RELAY 处理器验证跨组公聊。目标组没有启动任何计算进程。 */
class CrossGroupChatTest {
    @TempDir Path temporary;
    private final List<Peer> peers = new ArrayList<>();

    @AfterEach void offline() {
        peers.forEach(peer -> HelloHandler.unregister(peer.id, peer));
    }

    @Test void deliverToEachRemotePlayerOnceEvenWhileWorkerIsRestarting() throws Exception {
        GroupTable groups = new GroupTable();
        var handlers = new EnumMap<MessageType, MessageHandler>(MessageType.class);
        CommandChatHandlers.register(handlers::put, null, groups, new PlayerTable(), null, null);
        Peer host = login("Host", true), guest = login("Guest", true);
        Peer remote = login("Remote", true), follower = login("Follower", true);
        Peer mixed = login("Mixed", true), old = login("Old", false);
        groups.createGroup(host.id);
        groups.addSecondary(host.id, guest.id);
        groups.createGroup(remote.id);
        groups.addSecondary(remote.id, follower.id);
        groups.createGroup(mixed.id);
        groups.addSecondary(mixed.id, old.id);

        var frame = new JsonObject();
        frame.addProperty("playerName", "Guest");
        frame.addProperty("playerUuid", ConnectionIdentity.offlineUuid("Guest").toString());
        frame.addProperty("text", "hello");
        handlers.get(MessageType.CHAT_RELAY).handle(host, ControlMessage.of(MessageType.CHAT_RELAY, frame));
        assertTrue(host.received.isEmpty() && guest.received.isEmpty(), "发起组已经收到原版聊天");
        for (Peer peer : List.of(follower, remote)) {
            assertEquals(1, peer.received.size());
            assertTrue(peer.received.get(0).get("directChat").getAsBoolean());
            assertEquals(guest.id.toString(), peer.received.get(0).get("playerUuid").getAsString());
        }
        assertTrue(old.received.isEmpty(), "混合组只能由组服广播一次");
        assertEquals(1, mixed.received.size());
        assertFalse(mixed.received.get(0).has("directChat"));
    }

    private Peer login(String name, boolean direct) {
        var hello = new HelloHandler(new GlobalConfig(), new ComputeTable(),
                new EnvironmentSnapshotManager(temporary, temporary, List.of(), 10), "world", new PlayerTable(), null);
        var json = new JsonObject();
        json.addProperty("clientId", UUID.randomUUID().toString());
        json.addProperty("version", Protocol.VERSION);
        json.addProperty("playerName", name);
        if (direct) json.addProperty("directChat", true);
        Peer peer = new Peer();
        peers.add(peer);
        hello.handle(peer, ControlMessage.of(MessageType.HELLO, json));
        return peer;
    }

    private static final class Peer implements ControlConnection {
        UUID id;
        final List<JsonObject> received = new ArrayList<>();
        public void send(ControlMessage message) {
            if (message.type() == MessageType.CHAT_RELAY) received.add(message.json());
        }
        public CompletableFuture<ControlMessage> request(ControlMessage message) { throw new UnsupportedOperationException(); }
        public SocketAddress remoteAddress() { return null; }
        public UUID peerId() { return id; }
        public void setPeerId(UUID peer) { id = peer; }
        public boolean isOpen() { return true; }
        public void close() { }
    }
}
