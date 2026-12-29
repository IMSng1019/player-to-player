package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.ChunkUploadService;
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
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 可独立运行的长时间回环压力夹具。使用真实控制连接、玩家位置处理器、占用判定和区块日志。
 * 合成客户端只驱动位置和持久化数据，区块生成、图形渲染与 MCA 物化另由游戏进程测试覆盖。
 */
public final class NetworkSoakTest {
    private static final String DIM = "minecraft:overworld";
    private static final int MEMBERS = 4;
    private final List<ControlClient> clients = new ArrayList<>();
    private final List<ControlConnection> remotes = new ArrayList<>();
    private final PlayerTable players = new PlayerTable();
    private final GroupTable groups = new GroupTable();
    private ChunkRegistry registry;
    private final Map<ChunkKey, ChunkDelta> expected = new HashMap<>();
    private final String host = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer server = new ControlServer(host, 0);
    private final java.util.concurrent.ExecutorService writes = Executors.newFixedThreadPool(2);
    private final Instant start = Instant.now();
    private int retries, conflicts, commits, passes;
    private long worstMillis, maxHeap, totalNanos;

    @Test void realControlClientsCommitAndRecoverDespiteDuplicateBatches(@TempDir Path temp) throws Exception {
        if (System.getProperty("p2p.soak.seconds") == null) run(temp, 2, 3, 0);
        else main(soakArguments("network"));
    }

    /** 每次长测单独保留在构建目录，重跑不能改写旧的核对证据。 */
    static String[] soakArguments(String name) throws java.io.IOException {
        var root = Files.createDirectories(Path.of(System.getProperty("p2p.soak.root")));
        return new String[]{root.resolve(name + "-" + UUID.randomUUID()).toString(),
                System.getProperty("p2p.soak.seconds")};
    }

    /** 至少两组才能验证异组四邻拒绝。普通批次每组四条连接，逐刻测试每组两条。 */
    static int soakGroups(int defaultGroups) {
        int groups = Integer.parseInt(System.getProperty("p2p.soak.groups", Integer.toString(defaultGroups)));
        if (groups < 2 || groups > 64) throw new IllegalArgumentException("回环长测组数应为 2 至 64");
        return groups;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("需要新的结果目录和运行秒数");
        int seconds = Integer.parseInt(args[1]);
        if (seconds < 1 || seconds > 86400) throw new IllegalArgumentException("时长超出范围");
        int groups = soakGroups(8);
        Path root = Files.createDirectory(Path.of(args[0]));
        new NetworkSoakTest().run(root, groups, seconds, 200);
    }

    private UUID id(int index) { return new UUID(800013, index + 1); }
    private String name(int index) { return "Probe" + index; }

    private void run(Path root, int groupCount, int seconds, int delay) throws Exception {
        var journalRoot = root.resolve("storage");
        registry = new ChunkRegistry(new imsng.player_to_player.registry.JsonRegistryStore(root.resolve("registry")), null);
        registry.startAutoPersist();
        try (var journal = new DurableChunkJournal(journalRoot)) {
            journal.startMaintenance(1L << 20);
            var config = new GlobalConfig();
            server.on(MessageType.HELLO, new HelloHandler(config, new ComputeTable(),
                    new EnvironmentSnapshotManager(root.resolve("source"), root.resolve("env"), List.of(), 10),
                    "load", players, null));
            RegistryHandlers.register(server, registry, players, null, null, groups);
            // 存储夹具直接调用真实批次解码和 WAL。没有游戏本体时不调用 MCA 物化或退出处理。
            server.on(MessageType.CHUNK_DATA_BATCH, (conn, request) -> writes.execute(() -> {
                JsonObject ack = new JsonObject();
                try {
                    var batch = ChunkDeltaBatch.decode(request.binary());
                    var owns = registry.uploadAuthority(conn.peerId());
                    if (!HelloHandler.withCurrentSession(conn, () -> batch.deltas().stream().allMatch(d -> owns.test(d.key()))))
                        throw new IllegalStateException("错误的区块归属");
                    var saved = journal.append(conn.peerId(), batch);
                    ack.addProperty("duplicate", saved.duplicate());
                    ack.addProperty("sequence", batch.sequence());
                } catch (Exception ex) {
                    ack.addProperty("failure", ex.toString());
                }
                conn.send(request.reply(MessageType.CHUNK_DATA_BATCH, ack, null));
            }));
            try {
                server.start();
                for (int i = 0; i < groupCount * MEMBERS; i++) connect(i);
                long started = System.nanoTime();
                for (int second = 0; second < seconds; ++second) {
                    for (int sub = 0; sub < 5; ++sub) {
                        int step = second * 5 + sub;
                        long due = started + TimeUnit.MILLISECONDS.toNanos((long) step * delay);
                        if (delay > 0 && due > System.nanoTime()) {
                            long wait = due - System.nanoTime();
                            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
                        }
                        for (int i = 0; i < clients.size(); i++) position(i, step);
                        if (sub == 4) verifyRound(groupCount, second, step);
                    }
                    if (second == 0 || (second + 1) % 60 == 0)
                        report(root, journal, false);
                }
                assertEquals(groupCount * seconds, journal.batchCount());
            } finally {
                clients.forEach(ControlClient::close);
                server.stop();
                writes.shutdown();
                assertTrue(writes.awaitTermination(15, TimeUnit.SECONDS));
                HelloHandler.clearAll();
                registry.shutdown();
            }
        }
        try (var recovered = new DurableChunkJournal(journalRoot)) {
            assertEquals(commits, recovered.batchCount());
            assertEquals(expected.size(), recovered.latestCount());
            for (var entry : expected.entrySet()) {
                var durable = recovered.latest(entry.getKey()).orElseThrow();
                assertArrayEquals(entry.getValue().payload(), durable.payload());
            }
            report(root, recovered, true);
        }
    }

    private void connect(int i) throws Exception {
        var client = new ControlClient(host, server.boundPort());
        clients.add(client);
        var conn = client.connect();
        remotes.add(conn);
        JsonObject hello = new JsonObject();
        hello.addProperty("clientId", id(i).toString());
        hello.addProperty("playerName", name(i));
        hello.addProperty("version", Protocol.VERSION);
        hello.addProperty("mode", "client");
        assertTrue(conn.request(ControlMessage.of(MessageType.HELLO, hello))
                .get(10, TimeUnit.SECONDS).json().get("accepted").getAsBoolean());
        int primary = i - i % MEMBERS;
        if (i == primary) groups.createGroup(id(i));
        else assertTrue(groups.addSecondary(id(primary), id(i)));
        players.updateGroupRole(id(i), id(primary), i == primary ? "primary" : "secondary");
    }

    private void position(int index, int step) {
        var row = new JsonObject();
        row.addProperty("uuid", id(index).toString());
        row.addProperty("name", name(index));
        row.addProperty("dimension", DIM);
        row.addProperty("x", index / MEMBERS * 1600 + (step % 32) * 16 + 0.5);
        row.addProperty("y", 68.0);
        row.addProperty("z", index + (step % 100) / 100.0);
        remotes.get(index - index % MEMBERS).send(ControlMessage.of(MessageType.PLAYER_POS_UPDATE, row));
    }

    private void verifyRound(int groupCount, int second, int step) throws Exception {
        long began = System.nanoTime();
        var answers = new ArrayList<CompletableFuture<ControlMessage>>();
        for (int g = 0; g < groupCount; g++) {
            int player = g * MEMBERS;
            var key = new ChunkKey(DIM, g * 100 + step % 32, 0);
            assertTrue(registry.tryClaim(key, id(player)).granted());
            if (second % 30 == 0) {
                assertFalse(registry.tryClaim(key.neighbors4().get(0), id((player + MEMBERS) % clients.size())).granted());
                conflicts++;
            }
            CompoundTag tag = new CompoundTag();
            tag.putInt("xPos", key.x());
            tag.putInt("zPos", key.z());
            tag.putLong("LastUpdate", step);
            byte[] bytes = new byte[768];
            new java.util.Random(101L * step + g).nextBytes(bytes);
            tag.putByteArray("payload", bytes);
            var delta = ChunkDelta.of(key, step, ChunkUploadService.compress(tag));
            expected.put(key, delta);
            var data = new ChunkDeltaBatch(id(player), 1, second, List.of(delta)).encode();
            answers.add(remotes.get(player).request(ControlMessage.of(MessageType.CHUNK_DATA_BATCH, new JsonObject(), data)));
        }
        for (int g = 0; g < groupCount; g++) {
            var ack = answers.get(g).get(12, TimeUnit.SECONDS).json();
            assertFalse(ack.has("failure"), ack::toString);
            assertFalse(ack.get("duplicate").getAsBoolean());
            assertEquals(second, ack.get("sequence").getAsInt());
            commits++;
            if (second % 17 == 0) {
                var delta = expected.get(new ChunkKey(DIM, g * 100 + step % 32, 0));
                var replay = new ChunkDeltaBatch(id(g * MEMBERS), 1, second, List.of(delta)).encode();
                var duplicate = remotes.get(g * MEMBERS).request(ControlMessage.of(
                        MessageType.CHUNK_DATA_BATCH, new JsonObject(), replay)).get(12, TimeUnit.SECONDS);
                assertTrue(duplicate.json().get("duplicate").getAsBoolean());
                retries++;
            }
        }
        for (int i = 0; i < clients.size(); i++) {
            var actual = players.get(id(i));
            assertTrue(actual.positionKnown());
            assertEquals(i + (step % 100) / 100.0, actual.z());
            assertEquals(id(i - i % MEMBERS), actual.groupId());
        }
        long elapsed = System.nanoTime() - began;
        worstMillis = Math.max(worstMillis, elapsed / 1_000_000);
        totalNanos += elapsed;
        maxHeap = Math.max(maxHeap, Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
        ++passes;
    }

    private void report(Path root, DurableChunkJournal journal, boolean complete) throws Exception {
        JsonObject status = new JsonObject();
        status.addProperty("start", start.toString());
        status.addProperty("updated", Instant.now().toString());
        status.addProperty("complete", complete);
        status.addProperty("players", clients.size());
        status.addProperty("groups", clients.size() / MEMBERS);
        status.addProperty("rounds", passes);
        status.addProperty("positions", (long) passes * 5 * clients.size());
        status.addProperty("commits", commits);
        status.addProperty("duplicates", retries);
        status.addProperty("denied", conflicts);
        status.addProperty("columns", journal.latestCount());
        status.addProperty("segments", journal.storageStats().segments());
        status.addProperty("maxRoundMillis", worstMillis);
        status.addProperty("meanRoundMillis", totalNanos / 1_000_000.0 / passes);
        status.addProperty("sampledPeakHeap", maxHeap);
        JsonUtil.writeFileAtomic(root.resolve("summary.json"), status);
    }
}
