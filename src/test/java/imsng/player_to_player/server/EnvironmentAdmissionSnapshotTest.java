package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentPreflightInfo;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageHandler;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class EnvironmentAdmissionSnapshotTest {
    @TempDir Path directory;

    @Test void simulationPolicyIsPinnedWithThePlayingGeneration() throws Exception {
        var source = Files.createDirectories(directory.resolve("server"));
        var publisher = new imsng.player_to_player.env.EnvironmentPublisher(
                imsng.player_to_player.env.pack.PackRules.parse("{}"), java.util.Set.of(), "0.19.3", null);
        var manager = new EnvironmentSnapshotManager(source, directory.resolve("store"), List.of(), 10, publisher);
        var config = new GlobalConfig();
        config.automaticCompatibility = true;
        var groups = new GroupTable();
        UUID owner = UUID.randomUUID();
        try {
            manager.start();
            manager.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
            EnvironmentPreflightServer.install((type, handler) -> { }, manager, "world", "world", Map.of(),
                    () -> 25580, groups, config);
            assertTrue(EnvironmentPreflightServer.currentInfo().ready());
            assertFalse(EnvironmentPreflightServer.singleComputeGroup(config));
            groups.createGroup(owner);
            manager.applyFileBatch(changes -> {
                try {
                    imsng.player_to_player.env.pack.PackPlanTest.mod(source, "server_client-manufacture",
                            "manufacture", "server", "");
                } catch (IOException e) { throw new UncheckedIOException(e); }
                changes.add("mods/server_client-manufacture.jar");
            });
            var next = manager.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
            assertEquals("manufacture=UNKNOWN", next.simulationRestriction(true, false));
            assertNotEquals(next.snapshotId(), EnvironmentPreflightServer.currentInfo().snapshotId());
            assertFalse(EnvironmentPreflightServer.singleComputeGroup(config), "不能当场把已有的多组改成单组");
            groups.removeClient(owner);
            assertEquals(next.snapshotId(), EnvironmentPreflightServer.currentInfo().snapshotId());
            assertTrue(EnvironmentPreflightServer.singleComputeGroup(config));
            assertFalse(config.singleComputeGroup, "临时兼容决定不得写回服主配置");
        } finally {
            EnvironmentPreflightServer.clear();
            manager.stop();
        }
    }

    @Test void publishedUpdateStaysDownloadableWithoutExcludingNewPlayers() throws Exception {
        Path source = Files.createDirectories(directory.resolve("source"));
        Path file = Files.writeString(source.resolve("settings.json"), "1");
        var manager = new EnvironmentSnapshotManager(source, directory.resolve("storage"), List.of(), 10);
        var gate = new EnvironmentAdmissionGate();
        var groups = new GroupTable();
        var routes = new EnumMap<MessageType, MessageHandler>(MessageType.class);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        try {
            manager.start();
            manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            EnvironmentPreflightServer.install(routes::put, manager, "world", "world", Map.of(),
                    () -> 25580, groups, new GlobalConfig());
            var original = EnvironmentPreflightServer.currentInfo();
            assertTrue(original.ready());
            assertEquals("", gate.admit(groups, first, original.runtimeHash(),
                    () -> EnvironmentPreflightServer.currentInfo().runtimeHash(), () -> groups.createGroup(first)));

            // 首组仍在运行时回传配置，另一个玩家重新登录。实际只读控制握手应与 MC 预检一致。
            manager.applyFileBatch(paths -> {
                try { Files.writeString(file, "2"); }
                catch (IOException e) { throw new UncheckedIOException(e); }
                paths.add("settings.json");
            });
            var fresh = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            MessageHandler handler = routes.get(MessageType.ENV_PREFLIGHT);
            var login = query(handler, false);
            var latest = query(handler, true);
            assertEquals(original, login);
            assertEquals(fresh.snapshotId(), latest.snapshotId());
            assertEquals(EnvironmentPreflightServer.latestInfo(), latest);
            assertNotEquals(original.runtimeHash(), latest.runtimeHash());
            assertArrayEquals(new byte[]{'1'}, manager.readChunk(manager.find(login.snapshotId()), "settings.json", 0, 8));
            assertArrayEquals(new byte[]{'2'}, manager.readChunk(fresh, "settings.json", 0, 8));
            assertFalse(gate.admit(groups, second, latest.runtimeHash(),
                    () -> EnvironmentPreflightServer.currentInfo().runtimeHash(), () -> fail("禁止跨版本加入")).isEmpty());
            assertEquals("", gate.admit(groups, second, login.runtimeHash(),
                    () -> EnvironmentPreflightServer.currentInfo().runtimeHash(), () -> groups.addSecondary(first, second)));

            // 交接时旧主离开，继任者仍继承原准入版本，最后一组离开后才能切换。
            assertNotNull(groups.splitGroup(first, java.util.Set.of(second), second));
            groups.removeClient(first);
            assertEquals(original, query(handler, false));
            groups.removeClient(second);
            assertEquals(latest, query(handler, false));
            assertEquals("", gate.admit(groups, second, latest.runtimeHash(),
                    () -> EnvironmentPreflightServer.currentInfo().runtimeHash(), () -> groups.createGroup(second)));
        } finally {
            EnvironmentPreflightServer.clear();
            manager.stop();
        }
    }

    private static EnvironmentPreflightInfo query(MessageHandler handler, boolean latest) {
        var data = new JsonObject();
        data.addProperty("version", Protocol.VERSION);
        if (latest) data.addProperty("latestEnvironment", true);
        var response = new CompletableFuture<ControlMessage>();
        handler.handle(new ControlConnection() {
            boolean readOnly;
            public void send(ControlMessage message) { assertTrue(readOnly); response.complete(message); }
            public CompletableFuture<ControlMessage> request(ControlMessage message) { throw new AssertionError(); }
            public SocketAddress remoteAddress() { return null; }
            public UUID peerId() { return null; }
            public void setPeerId(UUID id) { throw new AssertionError(); }
            public void restrictToEnvironment() { readOnly = true; }
            public boolean isOpen() { return true; }
            public void close() {}
        }, ControlMessage.of(MessageType.ENV_PREFLIGHT, data));
        assertTrue(response.isDone());
        return EnvironmentPreflightInfo.fromJson(response.join().json());
    }
}
