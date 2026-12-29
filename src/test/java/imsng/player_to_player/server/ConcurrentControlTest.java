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
import imsng.player_to_player.registry.JsonRegistryStore;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.registry.RegistryHandlers;
import imsng.player_to_player.registry.RegistryMutationJournal;
import imsng.player_to_player.util.Sha256;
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

/** 真实 TCP 控制通道与生产消息处理器。分组由测试直接指定，不启动游戏世界。 */
class ConcurrentControlTest {
    private static final int PEERS = Integer.getInteger("p2p.control.peers", 24);
    private static final int STEPS = 64;
    private static final String DIMENSION = "minecraft:overworld";
    private final String loopback = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer server = new ControlServer(loopback, 0);
    private final List<ControlClient> clients = new ArrayList<>();
    private final UUID[] ids = new UUID[PEERS];
    private final ControlConnection[] connections = new ControlConnection[PEERS];

    private void register(Path temp, ChunkRegistry registry, GroupTable groups, PlayerTable players,
                          DurableChunkJournal journal) {
        var exits = new ExitTransactionHandlers(new ExitTransactionLedger(new ExitTransactionStore(temp.resolve("exit"))),
                null, null, null, null, null, Runnable::run, HelloHandler::withCurrentSession);
        server.on(MessageType.HELLO, new HelloHandler(new GlobalConfig(), new ComputeTable(),
                new EnvironmentSnapshotManager(temp.resolve("root"), temp.resolve("repo"), List.of(), 10),
                "test", players, null));
        var data = ChunkDataHandlers.register(server, null, registry, journal);
        data.setExitTransactions(exits);
        RegistryHandlers.register(server, registry, players, data.releaseWriteback(), exits, groups);
    }

    @Test
    void invalidChunkHeadersCannotAliasAValidWorldOrCoordinate(@TempDir Path temp) throws Exception {
        var groups = new GroupTable();
        var registry = new ChunkRegistry(null, null);
        register(temp, registry, groups, new PlayerTable(), null);
        server.start();
        try {
            ids[0] = UUID.randomUUID();
            login(1);
            groups.createGroup(ids[0]);
            // 通过真实编码器和解码器，让 JSON 数字与线上完全一致。无效数据不得进入读盘或写盘任务。
            var header = new JsonObject();
            header.addProperty("groupId", ids[0].toString());
            header.addProperty("releaseId", UUID.randomUUID().toString());
            header.addProperty("dimension", DIMENSION);
            header.addProperty("x", 12);
            header.addProperty("z", -0.5);
            var invalid = new ArrayList<CompletableFuture<ControlMessage>>();
            for (var type : List.of(MessageType.CHUNK_DATA_REQUEST, MessageType.CHUNK_DATA_UPLOAD,
                    MessageType.CHUNK_PROBE_REQUEST, MessageType.CHUNK_CLAIM_REQUEST, MessageType.CHUNK_RELEASE)) {
                invalid.add(connections[0].request(ControlMessage.of(type, header)));
            }
            header.addProperty("z", 0);
            // 原版会把无命名空间的 overworld 解析成 minecraft:overworld。不能发放两份独立授权。
            for (String dimension : List.of("overworld", ":overworld", " ", "test:" + "a".repeat(252))) {
                header.addProperty("dimension", dimension);
                invalid.add(connections[0].request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, header)));
            }
            await(invalid);
            assertEquals(0, registry.size());
            for (var reply : invalid) {
                assertEquals(MessageType.ERROR, reply.join().type());
                assertEquals("invalid_request", reply.join().json().get("code").getAsString());
            }
            header.addProperty("dimension", "test:" + "a".repeat(251));
            assertTrue(connections[0].request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, header))
                    .get(5, TimeUnit.SECONDS).json().get("granted").getAsBoolean());
            assertTrue(claim(0, 12, 0).get(5, TimeUnit.SECONDS).json().get("granted").getAsBoolean());
            assertEquals(2, registry.size(), "同坐标在合法的不同维度仍可分别申请");
        } finally {
            clients.forEach(ControlClient::close);
            server.stop();
            HelloHandler.clearAll();
        }
    }

    /** 每对同时申请同一列或相邻两列，获胜的一方并发重发释放。接管后再迟到一次，不能误删新占用。 */
    @Test
    void contestedReleasesAndLateDuplicatesSurviveRegistryRestart(@TempDir Path temp) throws Exception {
        var groups = new GroupTable();
        var store = new JsonRegistryStore(temp.resolve("claims"));
        var log = temp.resolve("changes.jsonl");
        var registry = new ChunkRegistry(store, null, new RegistryMutationJournal(log));
        record Transfer(int from, int to, ChunkKey key, ControlMessage release) { }
        var transfers = new ArrayList<Transfer>();
        var columns = new ArrayList<ChunkKey>();
        try (var journal = new DurableChunkJournal(temp.resolve("world"))) {
            register(temp, registry, groups, new PlayerTable(), journal);
            server.start();
            try {
                for (int i = 0; i < PEERS; ++i) ids[i] = UUID.randomUUID();
                login(PEERS);
                for (var id : ids) groups.createGroup(id);
                var claims = new ArrayList<CompletableFuture<ControlMessage>>();
                for (int i = 0; i < PEERS; i++) {
                    int pair = i / 2;
                    // 同一位置在不同维度相互独立，同行的各对至少留出两列空隙。
                    String dimension = (pair & 1) == 0 ? DIMENSION : "minecraft:the_nether";
                    int x = -32 + ((pair & 2) == 0 ? 0 : i % 2);
                    var key = new ChunkKey(dimension, x, -64 + 4 * (pair / 2));
                    columns.add(key);
                    claims.add(claim(i, key));
                }
                await(claims);
                assertEquals(PEERS / 2, registry.size());
                var releasing = new ArrayList<CompletableFuture<ControlMessage>>();
                for (int first = 0; first < PEERS; first += 2) {
                    int won = claims.get(first).join().json().get("granted").getAsBoolean() ? first : first + 1;
                    int lost = won == first ? first + 1 : first;
                    var key = columns.get(won);
                    assertEquals(ids[won], registry.ownerOf(key));
                    var denied = claims.get(lost).join().json();
                    assertFalse(denied.get("granted").getAsBoolean());
                    assertEquals(key.asString(), denied.get("blockingChunk").getAsString());
                    assertEquals(ids[won].toString(), denied.get("blockingGroup").getAsString());
                    var header = chunkHeader(won, key);
                    header.addProperty("releaseId", UUID.randomUUID().toString());
                    var release = ControlMessage.of(MessageType.CHUNK_RELEASE, header);
                    transfers.add(new Transfer(won, lost, key, release));
                    releasing.add(connections[won].request(release));
                    releasing.add(connections[won].request(release));
                }
                checkReleases(releasing);
                assertEquals(0, registry.size());
                // 第一份快照只含释放回执。下一任授权仅写变更日志，重启时需合并两者。
                registry.persist();
                var next = new ArrayList<CompletableFuture<ControlMessage>>();
                for (var move : transfers) next.add(claim(move.to(), move.key()));
                await(next);
                for (var ack : next) assertTrue(ack.join().json().get("granted").getAsBoolean());
                releasing.clear();
                for (var move : transfers) {
                    releasing.add(connections[move.from()].request(move.release()));
                }
                checkReleases(releasing);
                assertEquals(0, journal.batchCount(), "干净列的重复释放不能产生虚假的区块写入");
                for (var move : transfers) assertEquals(ids[move.to()], registry.ownerOf(move.key()));
            } finally {
                clients.forEach(ControlClient::close);
                server.stop();
                HelloHandler.clearAll();
            }
        }
        // 模拟中心在下次自动快照前停机，直接从已刷写的文件重开，不额外调用 persist。
        var recovered = new ChunkRegistry(store, null, new RegistryMutationJournal(log));
        recovered.load();
        assertEquals(transfers.size(), recovered.size());
        for (var move : transfers) {
            assertEquals(ids[move.to()], recovered.ownerOf(move.key()));
            var operation = UUID.fromString(move.release().json().get("releaseId").getAsString());
            assertNotNull(recovered.findReleaseReceipt(operation, move.key(), ids[move.from()],
                    0, Sha256.hex(ControlMessage.NO_BINARY)));
        }
    }

    private static void checkReleases(List<CompletableFuture<ControlMessage>> replies) throws Exception {
        await(replies);
        for (var future : replies) {
            var ack = future.join();
            assertEquals(MessageType.CHUNK_RELEASE_ACK, ack.type(), ack::toString);
            assertTrue(ack.json().get("released").getAsBoolean());
            assertFalse(ack.json().get("finalDataWritten").getAsBoolean());
        }
    }

    @Test
    void flightContentionReplacementAndMassDisconnect(@TempDir Path temp) throws Exception {
        var groups = new GroupTable();
        var players = new PlayerTable();
        var registry = new ChunkRegistry(null, null);
        var barriers = new DisconnectCleanupBarrier();
        var disconnected = new CountDownLatch(PEERS);
        var replaced = new CountDownLatch(PEERS / 2);
        register(temp, registry, groups, players, null);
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
        return claim(index, new ChunkKey(DIMENSION, x, z));
    }

    private CompletableFuture<ControlMessage> claim(int index, ChunkKey key) {
        var json = chunkHeader(index, key);
        json.addProperty("forward", (key.x() & 1) == 0);
        return connections[index].request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, json));
    }

    private JsonObject chunkHeader(int index, ChunkKey key) {
        JsonObject json = new JsonObject();
        json.addProperty("dimension", key.dimension());
        json.addProperty("groupId", ids[index].toString());
        json.addProperty("x", key.x());
        json.addProperty("z", key.z());
        return json;
    }

    private static void await(List<CompletableFuture<ControlMessage>> replies) throws Exception {
        CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).get(20, TimeUnit.SECONDS);
    }
}
