package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.group.PlayerDirectory;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageHandler;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.registry.RegistryHandlers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HelloSessionGuardTest {

    private static final UUID CLIENT =
            UUID.fromString("9207ce8d-2b04-4fd8-a9f7-a437ce1211a0");

    @TempDir
    Path temporary;
    private final PlayerTable players = new PlayerTable();

    @Test
    void repeatedHelloKeepsTheLoginMarkerButReplacingTheControlConnectionRotatesIt() {
        var sessions = handler();
        var first = new FakeConnection();
        sessions.handle(first, hello());
        UUID login = ConnectionIdentity.playSession(CLIENT);
        assertTrue(login != null);
        sessions.handle(first, hello());
        assertEquals(login, ConnectionIdentity.playSession(CLIENT));
        var next = new FakeConnection();
        sessions.handle(next, hello());
        UUID replacement = ConnectionIdentity.playSession(CLIENT);
        assertTrue(replacement != null && !login.equals(replacement));
        HelloHandler.unregister(CLIENT, first);
        assertEquals(replacement, ConnectionIdentity.playSession(CLIENT));
        HelloHandler.unregister(CLIENT, next);
        assertNull(ConnectionIdentity.playSession(CLIENT));
    }

    @Test
    void incompatibleWritersCannotJoinOrReplaceACurrentSession() {
        var sessions = handler();
        var active = new FakeConnection();
        sessions.handle(active, hello());
        var old = hello();
        old.json().addProperty("version", 14);
        var incompatible = new FakeConnection();
        sessions.handle(incompatible, old);
        assertNull(incompatible.peerId());
        assertTrue(HelloHandler.withCurrentSession(active, () -> true));
    }

    @Test void publishedNetworkRulesRequireBothCapabilitiesBeforeReplacingALiveSession() throws Exception {
        var root = java.nio.file.Files.createDirectories(temporary.resolve("source"));
        var publisher = new imsng.player_to_player.env.EnvironmentPublisher(
                imsng.player_to_player.env.pack.PackRules.parse("""
                        {"simulationNetworks":{"test:color":{"minecraft:chest":["CustomName"]}}}
                        """), Set.of(), "0.19.3", null);
        var snapshots = new EnvironmentSnapshotManager(root, temporary.resolve("store"), List.of(), 10, publisher);
        var config = new GlobalConfig();
        var groups = new GroupTable();
        try {
            snapshots.start();
            snapshots.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
            EnvironmentPreflightServer.install((type, route) -> { }, snapshots, "world", "world",
                    java.util.Map.of(), () -> 25580, groups, config);
            assertTrue(EnvironmentPreflightServer.currentInfo().ready());
            var sessions = new HelloHandler(config, new ComputeTable(), snapshots, "world", players, null);
            var active = new FakeConnection();
            var proposal = hello();
            proposal.json().addProperty("simulationLinks", 1);
            proposal.json().addProperty("simulationNetworks", 1);
            sessions.handle(active, proposal);
            assertTrue(ConnectionIdentity.supportsSimulationNetworks(CLIENT));
            for (String flag : List.of("simulationLinks", "simulationNetworks")) {
                var partial = hello();
                partial.json().addProperty(flag, 1);
                var old = new FakeConnection();
                sessions.handle(old, partial);
                assertNull(old.peerId());
                assertTrue(HelloHandler.withCurrentSession(active, () -> true));
            }
            config.singleComputeGroup = true;
            var fallback = new FakeConnection();
            sessions.handle(fallback, hello());
            assertEquals(CLIENT, fallback.peerId());
            assertFalse(ConnectionIdentity.supportsSimulationNetworks(CLIENT));
        } finally {
            EnvironmentPreflightServer.clear();
            snapshots.stop();
        }
    }

    @Test
    void runtimeSamplesMustBelongToTheCurrentAuthenticatedConnection() {
        var sessions = handler();
        var old = new FakeConnection();
        var fresh = new FakeConnection();
        sessions.handle(old, hello());
        var table = new ComputeTable();
        var routes = new EnumMap<MessageType, MessageHandler>(MessageType.class);
        imsng.player_to_player.compute.ComputeHandlers.register(routes::put, table);
        JsonObject report = new imsng.player_to_player.compute.ComputeScore("cpu", 1000, 0,
                "unknown", 1000, 2000).toJson();
        UUID outsider = UUID.randomUUID();
        report.addProperty("clientId", outsider.toString());
        var message = ControlMessage.of(MessageType.COMPUTE_REPORT, report);
        routes.get(MessageType.COMPUTE_REPORT).handle(old, message);
        assertNull(table.get(outsider));
        sessions.handle(fresh, hello());
        report.addProperty("clientId", CLIENT.toString());
        routes.get(MessageType.COMPUTE_REPORT).handle(old, message);
        assertNull(table.get(CLIENT));
        routes.get(MessageType.COMPUTE_REPORT).handle(fresh, message);
        assertEquals(1000, table.get(CLIENT).freeMemoryBytes());
    }

    @Test
    void positionCannotReviveDisconnectedMemberOrOverwriteNextLogin() {
        var handler = handler();
        var host = new FakeConnection();
        var member = new FakeConnection();
        handler.handle(host, hello());
        UUID id = UUID.randomUUID();
        var join = hello();
        join.json().addProperty("clientId", id.toString());
        join.json().addProperty("playerName", "Flyer");
        handler.handle(member, join);
        GroupTable groups = new GroupTable();
        groups.createGroup(CLIENT);
        groups.addSecondary(CLIENT, id);
        players.updateGroupRole(id, CLIENT, "secondary");
        EnumMap<MessageType, MessageHandler> routes = new EnumMap<>(MessageType.class);
        RegistryHandlers.register(routes::put, null, players, null, null, groups);
        var positions = routes.get(MessageType.PLAYER_POS_UPDATE);
        positions.handle(host, position(ConnectionIdentity.offlineUuid("Flyer"), 32));
        assertEquals(32, players.get(id).x());

        // 中心先摘在线行，异步刷盘结束才移除组成员。原主仍可能持有原版实体并发出最后一帧。
        HelloHandler.unregisterIfCurrent(id, member, () -> players.remove(id));
        positions.handle(host, position(id, 64));
        assertNull(players.get(id));
        handler.handle(new FakeConnection(), join);
        var fresh = players.get(id);
        positions.handle(host, position(id, 96));
        assertEquals(fresh, players.get(id), "重登尚未获分组，不属于旧主的写入范围");
    }

    @Test
    void formerPrimaryCannotOverwriteNewHostPositionAfterMerge() {
        var handler = handler();
        var old = new FakeConnection();
        var host = new FakeConnection();
        handler.handle(old, hello());
        UUID id = UUID.randomUUID();
        var join = hello();
        join.json().addProperty("clientId", id.toString());
        join.json().addProperty("playerName", "Flyer");
        handler.handle(host, join);
        var groups = new GroupTable();
        groups.createGroup(CLIENT);
        groups.createGroup(id);
        groups.mergeGroups(CLIENT, id, id);
        players.updateGroupRole(id, id, "primary");
        players.updateGroupRole(CLIENT, id, "secondary");
        EnumMap<MessageType, MessageHandler> routes = new EnumMap<>(MessageType.class);
        RegistryHandlers.register(routes::put, null, players, null, null, groups);
        var positions = routes.get(MessageType.PLAYER_POS_UPDATE);
        positions.handle(host, position(CLIENT, 800));
        positions.handle(old, position(CLIENT, 16));
        assertEquals(800, players.get(CLIENT).x(), "旧主虽仍在组内，已无权写位置");
        assertEquals("test", players.get(CLIENT).playerName(), "坐标帧不能重命名 HELLO 身份");
        var incomplete = position(CLIENT, 1024);
        incomplete.json().remove("y");
        positions.handle(host, incomplete);
        assertEquals(800, players.get(CLIENT).x());
    }

    private static ControlMessage position(UUID uuid, double x) {
        JsonObject json = new JsonObject();
        json.addProperty("uuid", uuid.toString());
        json.addProperty("name", "Flyer");
        json.addProperty("dimension", "minecraft:overworld");
        json.addProperty("x", x);
        json.addProperty("y", 120);
        json.addProperty("z", -16);
        return ControlMessage.of(MessageType.PLAYER_POS_UPDATE, json);
    }

    @AfterEach
    void clearOnlineSessions() {
        HelloHandler.clearAll();
    }

    @Test
    void oldConnectionCannotWriteAfterReplacementHello() {
        HelloHandler handler = handler();
        FakeConnection oldConnection = new FakeConnection();
        FakeConnection newConnection = new FakeConnection();
        handler.handle(oldConnection, hello());
        assertTrue(HelloHandler.withCurrentSession(oldConnection, () -> true));

        handler.handle(newConnection, hello());

        assertFalse(HelloHandler.unregisterIfCurrent(CLIENT, oldConnection));
        assertFalse(HelloHandler.withCurrentSession(oldConnection, () -> true));
        assertTrue(HelloHandler.withCurrentSession(newConnection, () -> true));
    }

    @Test
    void onlineDirectoryPublishesAtomicGroupChangesAndIgnoresClosedConnections() {
        HelloHandler handler = handler();
        FakeConnection host = new FakeConnection();
        FakeConnection follower = new FakeConnection();
        handler.handle(host, hello());
        UUID second = UUID.randomUUID();
        var message = hello();
        message.json().addProperty("clientId", second.toString());
        message.json().addProperty("playerName", "Follower");
        handler.handle(follower, message);

        GroupTable groups = new GroupTable();
        groups.createGroup(CLIENT);
        groups.addSecondary(CLIENT, second);
        var before = groups.groupsSnapshot();
        groups.splitGroup(CLIENT, Set.of(second), second);
        JsonObject frame = new JsonObject();
        frame.addProperty("groupId", CLIENT.toString());
        var directory = new PlayerDirectory();
        var rows = PermissionRelay.onlineDirectory(before.values());
        for (var row : rows) {
            assertEquals(Set.of("name", "uuid", "primary", "groupId"), row.getAsJsonObject().keySet());
        }
        frame.add("onlinePlayers", rows);
        directory.update(frame);
        assertEquals(2, directory.snapshot().groupPlayers().size());
        assertFalse(directory.snapshot().groupPlayers().get(1).primary());

        frame.add("onlinePlayers", PermissionRelay.onlineDirectory(groups.groupsSnapshot().values()));
        directory.update(frame);
        assertEquals(1, directory.snapshot().groupPlayers().size());
        assertEquals(2, directory.snapshot().players().size());
        assertTrue(directory.snapshot().players().stream().allMatch(PlayerDirectory.Entry::primary));
        follower.close();
        frame.add("onlinePlayers", PermissionRelay.onlineDirectory(groups.groupsSnapshot().values()));
        directory.update(frame);
        assertEquals(List.of("test"), directory.namesIncluding(List.of()));
    }

    @Test
    void replacementHelloWaitsForStartedOldSessionWrite() throws Exception {
        HelloHandler handler = handler();
        FakeConnection oldConnection = new FakeConnection();
        FakeConnection newConnection = new FakeConnection();
        handler.handle(oldConnection, hello());
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch allowWrite = new CountDownLatch(1);

        CompletableFuture<Boolean> oldWrite = CompletableFuture.supplyAsync(() ->
                HelloHandler.withCurrentSession(oldConnection, () -> {
                    writeEntered.countDown();
                    try {
                        return allowWrite.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }));
        assertTrue(writeEntered.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> replacement = CompletableFuture.runAsync(
                () -> handler.handle(newConnection, hello()));
        assertFalse(replacement.isDone());

        allowWrite.countDown();

        assertTrue(oldWrite.get(5, TimeUnit.SECONDS));
        replacement.get(5, TimeUnit.SECONDS);
        assertTrue(HelloHandler.withCurrentSession(newConnection, () -> true));
    }

    @Test
    void replacementHelloWaitsForDisconnectStatePublication() throws Exception {
        HelloHandler handler = handler();
        FakeConnection oldConnection = new FakeConnection();
        CountDownLatch replacementIdentified = new CountDownLatch(1);
        FakeConnection newConnection = new FakeConnection(replacementIdentified);
        handler.handle(oldConnection, hello());
        CountDownLatch publicationEntered = new CountDownLatch(1);
        CountDownLatch allowPublication = new CountDownLatch(1);
        AtomicBoolean published = new AtomicBoolean();

        CompletableFuture<Boolean> removal = CompletableFuture.supplyAsync(() ->
                HelloHandler.unregisterIfCurrent(CLIENT, oldConnection, () -> {
                    publicationEntered.countDown();
                    try {
                        if (!allowPublication.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("等待测试发布许可超时");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("等待测试发布许可被中断", e);
                    }
                    published.set(true);
                }));
        assertTrue(publicationEntered.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> replacement = CompletableFuture.runAsync(
                () -> handler.handle(newConnection, hello()));
        assertTrue(replacementIdentified.await(5, TimeUnit.SECONDS));
        assertFalse(replacement.isDone());
        assertFalse(published.get());

        allowPublication.countDown();

        assertTrue(removal.get(5, TimeUnit.SECONDS));
        replacement.get(5, TimeUnit.SECONDS);
        assertTrue(published.get());
        assertTrue(HelloHandler.withCurrentSession(newConnection, () -> true));
    }

    private HelloHandler handler() {
        EnvironmentSnapshotManager snapshots = new EnvironmentSnapshotManager(
                temporary.resolve("source"), temporary.resolve("repository"),
                List.of(), 10);
        return new HelloHandler(
                new GlobalConfig(), new ComputeTable(), snapshots, "world",
                players, null);
    }

    private static ControlMessage hello() {
        JsonObject json = new JsonObject();
        json.addProperty("version", Protocol.VERSION);
        json.addProperty("clientId", CLIENT.toString());
        json.addProperty("playerName", "test");
        json.addProperty("mode", "client");
        return ControlMessage.of(MessageType.HELLO, json);
    }

    private static final class FakeConnection implements ControlConnection {
        private final CountDownLatch peerIdSet;
        private UUID peerId;
        private boolean open = true;

        private FakeConnection() {
            this(null);
        }

        private FakeConnection(CountDownLatch peerIdSet) {
            this.peerIdSet = peerIdSet;
        }

        @Override
        public void send(ControlMessage message) {
        }

        @Override
        public CompletableFuture<ControlMessage> request(ControlMessage message) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketAddress remoteAddress() {
            return null;
        }

        @Override
        public UUID peerId() {
            return peerId;
        }

        @Override
        public void setPeerId(UUID peerId) {
            this.peerId = peerId;
            if (peerIdSet != null) {
                peerIdSet.countDown();
            }
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }
}
