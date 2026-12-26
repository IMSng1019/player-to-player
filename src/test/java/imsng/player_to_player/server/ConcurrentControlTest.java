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
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.registry.RegistryHandlers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 TCP 控制通道与生产消息处理器。仅使用内存占用表，分组由测试直接指定，不启动世界。 */
class ConcurrentControlTest {
    private static final int PEERS = 24;
    private static final int STEPS = 64;
    private static final String DIMENSION = "minecraft:overworld";
    private final String loopback = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer server = new ControlServer(loopback, 0);
    private final List<ControlClient> clients = new ArrayList<>();
    private final UUID[] ids = new UUID[PEERS];
    private final ControlConnection[] connections = new ControlConnection[PEERS];

    @Test
    void flightContentionReplacementAndMassDisconnect(@TempDir Path temp) throws Exception {
        var groups = new GroupTable();
        var players = new PlayerTable();
        var registry = new ChunkRegistry(null, null);
        var barriers = new DisconnectCleanupBarrier();
        var disconnected = new CountDownLatch(PEERS);
        var replaced = new CountDownLatch(PEERS / 2);
        var exits = new ExitTransactionHandlers(new ExitTransactionLedger(new ExitTransactionStore(temp.resolve("exit"))),
                null, null, null, null, null, Runnable::run, HelloHandler::withCurrentSession);
        server.on(MessageType.HELLO, new HelloHandler(new GlobalConfig(), new ComputeTable(),
                new EnvironmentSnapshotManager(temp.resolve("root"), temp.resolve("repo"), List.of(), 10),
                "test", players, null));
        RegistryHandlers.register(server, registry, players, null, exits, groups);
        try (var cleanup = new DisconnectCleanupQueue(registry, groups, barriers, () -> { })) {
            server.onDisconnect(connection -> {
                UUID id = connection.peerId();
                if (id == null) return;
                var action = new AtomicReference<Runnable>();
                if (HelloHandler.unregisterIfCurrent(id, connection, () -> {
                    action.set(cleanup.prepare(id));
                    players.remove(id);
                })) {
                    action.get().run();
                    disconnected.countDown();
                } else {
                    replaced.countDown();
                }
            });
            server.start();
            try {
                for (int i = 0; i < PEERS; i++) ids[i] = UUID.randomUUID();
                login(PEERS);
                for (UUID id : ids) {
                    groups.createGroup(id);
                    players.updateGroupRole(id, id, "primary");
                }
                // 飞行路径各隔三列，交错提交且不等待前序回包。方向优先级不能跨连接交换任务。
                var flight = new ArrayList<CompletableFuture<ControlMessage>>();
                for (int step = 0; step < STEPS; step++) {
                    for (int i = 0; i < PEERS; i++) {
                        var pos = new JsonObject();
                        pos.addProperty("dimension", DIMENSION);
                        pos.addProperty("uuid", ids[i].toString());
                        pos.addProperty("x", step * 16);
                        pos.addProperty("y", 160);
                        pos.addProperty("z", i * 48);
                        connections[i].send(ControlMessage.of(MessageType.PLAYER_POS_UPDATE, pos));
                        flight.add(claim(i, step, i * 3));
                    }
                }
                await(flight);
                for (var reply : flight) assertTrue(reply.join().json().get("granted").getAsBoolean());
                assertEquals(PEERS * STEPS, registry.size());
                for (int i = 0; i < PEERS; i++) {
                    assertEquals((STEPS - 1) * 16, players.get(ids[i]).x());
                    assertEquals(ids[i], registry.ownerOf(new ChunkKey(DIMENSION, STEPS - 1, i * 3)));
                }
                // 同 UUID 换接，旧连接的 channelInactive 不能清理新连接的占用。
                login(PEERS / 2);
                assertTrue(replaced.await(10, TimeUnit.SECONDS));
                assertEquals(PEERS, players.size());
                assertEquals(PEERS * STEPS, registry.size());
                var landing = new ArrayList<CompletableFuture<ControlMessage>>();
                for (int i = 0; i < PEERS; i++) landing.add(claim(i, -1000, -1000));
                await(landing);
                UUID owner = registry.ownerOf(new ChunkKey(DIMENSION, -1000, -1000));
                assertNotNull(owner);
                for (int i = 0; i < PEERS; i++) {
                    assertEquals(ids[i].equals(owner), landing.get(i).join().json().get("granted").getAsBoolean());
                }
                // 留下一批不等应答的申请，断连与 IO 抢同一个 HELLO 会话锁。
                var outstanding = new ArrayList<CompletableFuture<ControlMessage>>();
                for (int step = 0; step < 16; step++) {
                    for (int i = 0; i < PEERS; i++) outstanding.add(claim(i, STEPS + step, i * 3));
                }
                clients.forEach(ControlClient::close);
                // 已处理的请求可能成功，未处理的应因断连失败，都不能靠 15 秒超时兜底。
                CompletableFuture.allOf(outstanding.toArray(CompletableFuture[]::new))
                        .handle((ignored, failure) -> null).get(5, TimeUnit.SECONDS);
                assertTrue(disconnected.await(10, TimeUnit.SECONDS));
                assertEquals(0, players.size());
            } finally {
                clients.forEach(ControlClient::close);
                server.stop();
            }
        } finally {
            HelloHandler.clearAll();
        }
        assertEquals(0, registry.size());
        assertTrue(groups.primariesSnapshot().isEmpty());
        for (UUID id : ids) {
            assertFalse(barriers.hasPending(id));
            assertFalse(registry.isExitFrozen(id));
        }
    }

    @Test
    void runtimeSampleRoundTripsAndReplacementDoesNotInheritRecoveryReadiness(@TempDir Path temp) throws Exception {
        var table = new ComputeTable();
        server.on(MessageType.HELLO, new HelloHandler(new GlobalConfig(), table,
                new EnvironmentSnapshotManager(temp.resolve("root"), temp.resolve("repo"), List.of(), 10),
                "test", new PlayerTable(), null));
        imsng.player_to_player.compute.ComputeHandlers.register(server, table);
        server.start();
        try {
            ids[0] = UUID.randomUUID();
            login(1);
            JsonObject report = new imsng.player_to_player.compute.ComputeScore("test", 100, 0,
                    "unknown", 7L << 30, 12L << 30).toJson();
            report.addProperty("clientId", ids[0].toString());
            report.add("load", new imsng.player_to_player.compute.RuntimeLoad(
                    -1, 0, 34, 1, 0, true, ids[0], true, false, 0, 0).toJson());
            var reply = connections[0].request(ControlMessage.of(MessageType.COMPUTE_REPORT, report))
                    .get(5, TimeUnit.SECONDS);
            assertTrue(reply.json().get("accepted").getAsBoolean());
            assertEquals(34, table.loadOf(ids[0]).rttMillis());
            assertEquals(7L << 30, table.get(ids[0]).freeMemoryBytes());
            login(1);
            assertNull(table.loadOf(ids[0]), "同 UUID 新连接必须重新确认接管准备");
        } finally {
            clients.forEach(ControlClient::close);
            server.stop();
            HelloHandler.clearAll();
        }
    }

    private void login(int count) throws Exception {
        var handshakes = new ArrayList<CompletableFuture<ControlMessage>>();
        for (int i = 0; i < count; i++) {
            var client = new ControlClient(loopback, server.boundPort());
            clients.add(client);
            connections[i] = client.connect();
            JsonObject hello = new JsonObject();
            hello.addProperty("version", Protocol.VERSION);
            hello.addProperty("clientId", ids[i].toString());
            hello.addProperty("playerName", "Pilot" + i);
            handshakes.add(connections[i].request(ControlMessage.of(MessageType.HELLO, hello)));
        }
        await(handshakes);
        for (var hello : handshakes) assertTrue(hello.join().json().get("accepted").getAsBoolean());
    }

    private CompletableFuture<ControlMessage> claim(int index, int x, int z) {
        JsonObject json = new JsonObject();
        json.addProperty("dimension", DIMENSION);
        json.addProperty("groupId", ids[index].toString());
        json.addProperty("x", x);
        json.addProperty("z", z);
        json.addProperty("forward", (x & 1) == 0);
        return connections[index].request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, json));
    }

    private static void await(List<CompletableFuture<ControlMessage>> replies) throws Exception {
        CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).get(20, TimeUnit.SECONDS);
    }
}
