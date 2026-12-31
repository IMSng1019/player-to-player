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

    @Test void listUuidsUsesTheSameOnlineSnapshotAsListAcrossGroups() {
        var players = new PlayerTable();
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        players.declare(second, "Beta");
        players.declare(first, "Alpha");
        players.updateGroupRole(first, first, "primary");
        players.updateGroupRole(second, second, "primary");

        // 各组本地只能列出一名玩家。人数与名字对应的 UUID 都要从中心同一份快照取得。
        assertEquals("当前共有 2 名玩家在线: Alpha (" + first + "), Beta (" + second + ")",
                CommandChatHandlers.playerListResponse("list uuids", players));
        assertEquals("当前共有 2 名玩家在线: Alpha, Beta", CommandChatHandlers.playerListResponse("list", players));
        players.remove(first);
        assertEquals("当前共有 1 名玩家在线: Beta (" + second + ")",
                CommandChatHandlers.playerListResponse("list  uuids ", players));
        assertNull(CommandChatHandlers.playerListResponse("list uuid", players));
        assertNull(CommandChatHandlers.playerListResponse("list uuids extra", players));
        assertNull(CommandChatHandlers.playerListResponse("listother", players));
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

    @Test void teleportReplyFollowsItsAuthorAfterMergeAndCompletesOriginalRequestOnce() {
        var groups = new GroupTable();
        Peer source = login("Source", true), target = login("Target", true);
        Peer member = login("Member", true), legacy = login("Legacy", false);
        groups.createGroup(source.id);
        groups.addSecondary(source.id, member.id);
        groups.addSecondary(source.id, legacy.id);
        groups.createGroup(target.id);
        var frame = ControlMessage.of(MessageType.COMMAND_RELAY);
        frame.json().addProperty(Protocol.RID_FIELD, 1024);

        // 未换组仍由原计算服投递，换组后只让发令人收到可见文本。
        CommandChatHandlers.replyAfterTeleport(source, frame, member, groups, source.id, "same");
        assertEquals("same", source.commands.remove(0).json().get("message").getAsString());
        assertTrue(member.commands.isEmpty());
        groups.mergeGroups(source.id, target.id, target.id);
        for (Peer author : List.of(member, source)) {
            CommandChatHandlers.replyAfterTeleport(source, frame, author, groups, source.id, "moved");
            assertEquals(1, source.commands.stream().filter(ControlMessage::hasRid).count());
            var ack = source.commands.stream().filter(ControlMessage::hasRid).findFirst().orElseThrow();
            assertEquals(1024, ack.rid());
            assertEquals("", ack.json().get("message").getAsString(), "旧计算服不能积压下次重连再显示的文本");
            var visible = author.commands.stream().filter(m -> !m.hasRid()).toList();
            assertEquals(1, visible.size());
            assertEquals(author.id.toString(), visible.get(0).json().get("feedbackTo").getAsString());
            assertEquals("moved", visible.get(0).json().get("message").getAsString());
            assertFalse(visible.get(0).json().has("execute"));
            assertTrue(target.commands.isEmpty());
            source.commands.clear();
            member.commands.clear();
        }

        // v1 没有跨组回执直达能力，仍保留原来的有号反馈。已离服的玩家则不能再投递。
        CommandChatHandlers.replyAfterTeleport(source, frame, legacy, groups, source.id, "legacy");
        assertEquals("legacy", source.commands.remove(0).json().get("message").getAsString());
        assertTrue(legacy.commands.isEmpty());
        HelloHandler.unregister(member.id, member);
        CommandChatHandlers.replyAfterTeleport(source, frame, member, groups, source.id, "stale");
        assertTrue(member.commands.isEmpty());
        assertEquals("", source.commands.remove(0).json().get("message").getAsString());
    }

    private Peer login(String name, boolean direct) {
        var hello = new HelloHandler(new GlobalConfig(), new ComputeTable(),
                new EnvironmentSnapshotManager(temporary, temporary, List.of(), 10), "world", new PlayerTable(), null);
        var json = new JsonObject();
        json.addProperty("clientId", UUID.randomUUID().toString());
        json.addProperty("version", Protocol.VERSION);
        json.addProperty("playerName", name);
        json.addProperty("commandRouting", direct ? 2 : 1);
        if (direct) json.addProperty("directChat", true);
        Peer peer = new Peer();
        peers.add(peer);
        hello.handle(peer, ControlMessage.of(MessageType.HELLO, json));
        return peer;
    }

    private static final class Peer implements ControlConnection {
        UUID id;
        final List<JsonObject> received = new ArrayList<>();
        final List<ControlMessage> commands = new ArrayList<>();
        public void send(ControlMessage message) {
            if (message.type() == MessageType.CHAT_RELAY) received.add(message.json());
            if (message.type() == MessageType.COMMAND_RELAY) commands.add(message);
        }
        public CompletableFuture<ControlMessage> request(ControlMessage message) { throw new UnsupportedOperationException(); }
        public SocketAddress remoteAddress() { return null; }
        public UUID peerId() { return id; }
        public void setPeerId(UUID peer) { id = peer; }
        public boolean isOpen() { return true; }
        public void close() { }
    }
}
