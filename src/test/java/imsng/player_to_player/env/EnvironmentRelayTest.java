package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.proxy.ProxyEnvService;
import imsng.player_to_player.proxy.RelayCore;
import imsng.player_to_player.util.JsonUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 真实回环连接覆盖预检、双版本中转、损坏后回源及在线预取，不使用游戏或外部网络。 */
class EnvironmentRelayTest {
    private static final String HOST = InetAddress.getLoopbackAddress().getHostAddress();
    @TempDir Path root;

    @Test void optionalRelayIsIndependentOfLocalPortAndSurvivesControlPortMapping() {
        var info = descriptor(1, "a".repeat(64));
        assertNull(EnvironmentPreflightInfo.fromJson(info.toJson()).environmentRelay());
        var withRelay = info.withEnvironmentRelay("[::1]:42", 43);
        var restored = EnvironmentPreflightInfo.fromJson(withRelay.toJson()).withControlPort(2);
        assertEquals("::1", restored.environmentRelay().host());
        assertEquals(42, restored.environmentRelay().port());
        assertEquals(0, restored.relayPort());
        assertNull(info.withEnvironmentRelay(HOST, -1).environmentRelay());
    }

    @Test @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void proxyRetainsAdmissionWhileMirroringLatestAndPreflightCannotRegisterPlayers() throws Exception {
        try (var center = new Center()) {
            var config = new GlobalConfig();
            config.parentServerAddress = HOST;
            config.controlPort = center.server.boundPort();
            config.envSyncViaRelay = true;
            var service = new ProxyEnvService(config, new P2PPaths(root.resolve("proxy")));
            var relay = new RelayCore(0);
            String previous = System.setProperty("p2p.bindAddress", HOST);
            try {
                assertTrue(service.attachAndStart(relay));
                relay.start();
                var old = center.admitted.withEnvironmentRelay(HOST, relay.boundPort());
                var next = center.latest.withEnvironmentRelay(HOST, relay.boundPort());
                awaitMirror(next);
                int originalRequests = center.fileRequests.get();
                assertTrue(originalRequests > 0, "中转须先向中心取得文件");
                Path client = root.resolve("player");
                EnvSyncClient.forWorld(center.player, config, old)
                        .syncWorld(client, old.snapshotId(), false, () -> true).get(10, TimeUnit.SECONDS);
                EnvSyncClient.forWorld(center.player, config, next)
                        .syncWorld(client, next.snapshotId(), true, () -> true).get(10, TimeUnit.SECONDS);
                assertEquals("old", Files.readString(client.resolve("primary/environment/config/file")));
                assertEquals("new", Files.readString(client.resolve("pending-environment/primary/config/file")));
                assertEquals(originalRequests, center.fileRequests.get(), "中转命中时玩家只向中心读取清单");
            } finally {
                service.stop();
                relay.stop();
                if (previous == null) System.clearProperty("p2p.bindAddress");
                else System.setProperty("p2p.bindAddress", previous);
            }
        }
    }

    @Test @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void cachedButNoLongerApprovedSnapshotIsUnavailableEvenOnAnActiveDownload() throws Exception {
        try (var center = new Center()) {
            var paths = new P2PPaths(root.resolve("previous-relay"));
            var previous = Files.createDirectories(root.resolve("old-pack"));
            Files.writeString(previous.resolve("withdrawn.json"), "{}");
            var former = new EnvironmentSnapshotStore(previous,paths.environmentSnapshotsDir(),List.of()).buildSnapshot();
            var config = new GlobalConfig();
            config.parentServerAddress = HOST;
            config.controlPort = center.server.boundPort();
            var service = new ProxyEnvService(config, paths);
            var relay = new RelayCore(0);
            String oldBind = System.setProperty("p2p.bindAddress", HOST);
            try {
                assertTrue(service.attachAndStart(relay));
                relay.start();
                awaitMirror(center.latest.withEnvironmentRelay(HOST,relay.boundPort()));
                var client = new ControlClient(HOST,relay.boundPort());
                try {
                    var link = client.connect();
                    var query = new JsonObject();
                    query.addProperty("version",Protocol.VERSION);
                    query.addProperty("snapshotId", former.snapshotId());
                    assertFalse(link.request(ControlMessage.of(MessageType.ENV_PREFLIGHT,query.deepCopy()))
                            .get(5,TimeUnit.SECONDS).json().get("accepted").getAsBoolean());
                    query.addProperty("snapshotId",center.latest.snapshotId());
                    assertTrue(link.request(ControlMessage.of(MessageType.ENV_PREFLIGHT,query.deepCopy()))
                            .get(5,TimeUnit.SECONDS).json().get("accepted").getAsBoolean());
                    query.addProperty("snapshotId",former.snapshotId());
                    query.addProperty("path","withdrawn.json");
                    query.addProperty("offset",0);
                    for (var type : List.of(MessageType.ENV_MANIFEST_REQUEST,MessageType.ENV_FILE_REQUEST))
                        assertEquals(MessageType.ERROR,link.request(ControlMessage.of(type,query.deepCopy()))
                                .get(5,TimeUnit.SECONDS).type());
                } finally {client.close();}
            } finally {
                service.stop();
                relay.stop();
                if (oldBind == null) System.clearProperty("p2p.bindAddress");
                else System.setProperty("p2p.bindAddress", oldBind);
            }
        }
    }

    private static void awaitMirror(EnvironmentPreflightInfo info) throws Exception {
        var relay = new ControlClient(HOST, info.environmentRelay().port());
        try {
            var probe = relay.connect();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            var hello = new JsonObject();
            hello.addProperty("version", Protocol.VERSION);
            hello.addProperty("snapshotId", info.snapshotId());
            while (true) {
                var reply = probe.request(ControlMessage.of(MessageType.ENV_PREFLIGHT, hello.deepCopy()))
                        .get(5, TimeUnit.SECONDS);
                if (JsonUtil.getBoolean(reply.json(), "accepted", false)) break;
                assertTrue(System.nanoTime() < end, "中转未能同步最新快照");
                Thread.sleep(25);
            }
            var denied = probe.request(ControlMessage.of(MessageType.RELAY_REGISTER)).get(5, TimeUnit.SECONDS);
            assertEquals("not_authenticated", JsonUtil.getString(denied.json(), "code", ""));
        } finally {
            relay.close();
        }
    }

    @Test void damagedBlockAndStaleSnapshotFallBackToTheOriginalCenterManifest() throws Exception {
        try (var center = new Center()) {
            var relay = new ControlServer(HOST, 0);
            var attempts = new AtomicInteger();
            var files = new AtomicInteger();
            relay.on(MessageType.ENV_PREFLIGHT, (connection, request) -> {
                connection.restrictToEnvironment();
                var answer = request.json().deepCopy();
                answer.addProperty("accepted", true);
                if (attempts.incrementAndGet() == 2) answer.addProperty("snapshotId", "f".repeat(64));
                connection.send(request.reply(MessageType.ENV_PREFLIGHT, answer, null));
            });
            relay.on(MessageType.ENV_FILE_REQUEST, (connection, request) -> {
                files.incrementAndGet();
                var answer = request.json().deepCopy();
                answer.addProperty("total", 3);
                answer.addProperty("last", true);
                // 长度与来源元数据都正确，唯独内容与中心摘要不同。
                connection.send(request.reply(MessageType.ENV_FILE_DATA, answer, new byte[3]));
            });
            relay.start();
            try {
                var info = center.latest.withEnvironmentRelay(HOST, relay.boundPort());
                for (int attempt = 0; attempt < 3; attempt++) {
                    Path folder = root.resolve("player-" + attempt);
                    var config = new GlobalConfig();
                    config.envSyncViaRelay = attempt < 2;
                    EnvSyncClient.forWorld(center.player, config, info)
                            .syncWorld(folder, info.snapshotId(), false, () -> true).get(10, TimeUnit.SECONDS);
                    assertEquals("new", Files.readString(folder.resolve("primary/environment/config/file")));
                }
                assertEquals(2, attempts.get(), "关闭加速后不连接环境中转");
                assertEquals(1, files.get(), "版本不匹配时不向中转发送文件路径");
                assertEquals(3, center.fileRequests.get());
            } finally {
                relay.stop();
            }
        }
    }

    private static EnvironmentPreflightInfo descriptor(int port, String id) {
        return new EnvironmentPreflightInfo(port, 0, "world", "world", id, id, Map.of());
    }

    /** 在同一个内容仓库生成两个版本，保持中心只读连接和生产分块处理器。 */
    private final class Center implements AutoCloseable {
        final ControlServer server = new ControlServer(HOST, 0);
        final AtomicInteger fileRequests = new AtomicInteger();
        final EnvironmentSnapshotManager snapshots = new EnvironmentSnapshotManager(
                root.resolve("source"), root.resolve("repository"), List.of(), 10);
        final ControlClient client;
        final ControlConnection player;
        final EnvironmentPreflightInfo admitted, latest;

        Center() throws Exception {
            var file = Files.createDirectories(root.resolve("source/config")).resolve("file");
            Files.writeString(file, "old");
            snapshots.start();
            String first = snapshots.publishedAfterUpdates().get(10, TimeUnit.SECONDS).snapshotId();
            Files.writeString(file, "new");
            snapshots.requestRefresh();
            String second = snapshots.publishedAfterUpdates().get(10, TimeUnit.SECONDS).snapshotId();
            assertNotEquals(first, second);
            EnvSyncServerHandlers.register((type, handler) -> server.on(type, (connection, request) -> {
                if (type == MessageType.ENV_FILE_REQUEST) fileRequests.incrementAndGet();
                handler.handle(connection, request);
            }), snapshots, new GlobalConfig());
            server.on(MessageType.ENV_PREFLIGHT, (connection, request) -> {
                connection.restrictToEnvironment();
                String id = JsonUtil.getBoolean(request.json(), "latestEnvironment", false) ? second : first;
                connection.send(request.reply(MessageType.ENV_PREFLIGHT, descriptor(server.boundPort(), id).toJson(), null));
            });
            server.start();
            admitted = descriptor(server.boundPort(), first);
            latest = descriptor(server.boundPort(), second);
            client = new ControlClient(HOST, server.boundPort());
            player = client.connect();
            player.request(ControlMessage.of(MessageType.ENV_PREFLIGHT)).get(5, TimeUnit.SECONDS);
        }

        @Override public void close() {
            client.close();
            server.stop();
            snapshots.stop();
        }
    }
}
