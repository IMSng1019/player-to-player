package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ExitPayloadProtocol;
import imsng.player_to_player.group.PlayerStateNbt;
import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.group.TickTransport;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 多主端同时走真实回环控制协议和逐刻 WAL，重发同一份分片并验证关服恢复。
 * 控制连接和玩家是合成的，不启动完整 Minecraft 服务端，也不测地形生成和渲染。
 * 用于高频事务、配额和封段的一致性回归，和普通批次的 NetworkSoakTest 分开计数。
 */
public final class TickNetworkSoakTest {
    private static final int HZ = 10;
    private static final String DIM = "minecraft:overworld";
    private final String address = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer server = new ControlServer(address, 0);
    private final List<ControlClient> clients = new ArrayList<>();
    private final List<Writer> writers = new ArrayList<>();
    private final PlayerTable players = new PlayerTable();
    private final GroupTable groups = new GroupTable();
    private ChunkRegistry claims;
    private final Instant started = Instant.now();
    private long rounds, retries, commits, multipart, totalNanos, worstNanos, maximumHeap;

    private record Writer(UUID owner, UUID member, ControlConnection connection,
                          TickFrame.Encoder encoder, TickFrame.Mirror mirror, ChunkKey anchor,
                          Map<ChunkKey, CompoundTag> active) { }

    @Test void fragmentedFramesReplayAndSurviveCompaction(@TempDir Path root) throws Exception {
        if (System.getProperty("p2p.soak.seconds") == null) exercise(root, 2, 8, false);
        else main(NetworkSoakTest.soakArguments("ticks"));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("传入新建的结果目录和秒数");
        int seconds = Integer.parseInt(args[1]);
        if (seconds < 1 || seconds > 86400) throw new IllegalArgumentException("时长超出范围");
        int groups = NetworkSoakTest.soakGroups(4);
        new TickNetworkSoakTest().exercise(Files.createDirectory(Path.of(args[0])), groups, seconds * HZ, true);
    }

    private void exercise(Path root, int groupCount, int ticks, boolean paced) throws Exception {
        SharedConstants.tryDetectVersion();
        Path wal = root.resolve("wal"), directory = root.resolve("players");
        claims = new ChunkRegistry(new imsng.player_to_player.registry.JsonRegistryStore(root.resolve("registry")), null);
        try (var journal = new DurableChunkJournal(wal)) {
            if (paced) journal.startMaintenance(8L << 20);
            registerReceiver(root, journal);
            try {
                server.start();
                for (int i = 0; i < groupCount; ++i) writers.add(connect(i));
                long clock = System.nanoTime();
                for (int tick = 1; tick <= ticks; ++tick) {
                    long remaining = clock + TimeUnit.SECONDS.toNanos(1) * (tick - 1) / HZ - System.nanoTime();
                    if (paced && remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining);
                    runRound(journal, tick);
                    if (!paced && tick == 4) assertTrue(journal.compact(1));
                    if (tick == 1 || tick % (60 * HZ) == 0) record(root, journal, false);
                }
                assertTrue(multipart >= groupCount && retries >= groupCount);
                assertTrue(journal.pendingCheckpointPlayers().isEmpty());
            } finally {
                clients.forEach(ControlClient::close);
                server.stop();
                HelloHandler.clearAll();
                claims.shutdown();
            }
        }
        try (var restored = new DurableChunkJournal(wal)) {
            assertEquals(commits, restored.durableEpoch());
            assertEquals(9 * groupCount, restored.latestCount());
            assertTrue(restored.pendingCheckpointPlayers().isEmpty());
            for (var writer : writers) checkRestored(directory, restored, writer);
            record(root, restored, true);
        }
    }

    private void registerReceiver(Path root, DurableChunkJournal journal) {
        var config = new GlobalConfig();
        config.durableTickCommits = true;
        server.on(MessageType.HELLO, new HelloHandler(config, new ComputeTable(),
                new EnvironmentSnapshotManager(root.resolve("source"), root.resolve("env"), List.of(), 10),
                "strict", players, null));
        var data = ChunkDataHandlers.register(server, null, claims, journal);
        var storage = new MergeCheckpointStore(journal, root.resolve("players"), data);
        // 本测试不创建退出事务，用正式 HELLO 会话校验；实际退出互斥另由退出用例验证。
        var receiver = new TickHandlers(server, true,
                owner -> new TickCommitter(owner, claims, groups, players, journal, storage, data),
                HelloHandler::withCurrentSession);
        server.onDisconnect(receiver::disconnected);
    }

    @Test
    void abandonedFragmentsReleaseQuotaBeforeOtherWritersCommit(@TempDir Path root) throws Exception {
        SharedConstants.tryDetectVersion();
        claims = new ChunkRegistry(null, null);
        try (var journal = new DurableChunkJournal(root.resolve("wal"))) {
            registerReceiver(root, journal);
            var closed = new java.util.concurrent.CountDownLatch(4);
            server.onDisconnect(ignored -> closed.countDown());
            server.start();
            try {
                // 四份 64 MiB 的未完成帧占满声明字节预算。只发送首片，不构造整份大对象。
                var parts = new ArrayList<CompletableFuture<ControlMessage>>();
                for (int i = 0; i < 4; i++) {
                    var owner = UUID.randomUUID();
                    groups.createGroup(owner);
                    parts.add(login(owner).request(firstFragment(1)));
                }
                for (var part : parts) assertTrue(part.get(5, TimeUnit.SECONDS).json().get("accepted").getAsBoolean());
                var writer = connect(0);
                assertFalse(writer.connection().request(firstFragment(1)).get(5, TimeUnit.SECONDS)
                        .json().get("accepted").getAsBoolean(), "未断开前仍应限制并发重组总量");
                clients.subList(0, 4).forEach(ControlClient::close);
                assertTrue(closed.await(5, TimeUnit.SECONDS));
                // 不能靠五分钟过期恢复。新主必须立即能提交完整基线和相同事务的重试。
                writers.add(writer);
                runRound(journal, 1);
                assertEquals(1, journal.durableEpoch());
            } finally {
                clients.forEach(ControlClient::close);
                server.stop();
                HelloHandler.clearAll();
            }
        }
    }

    @Test
    void sameConnectionCanRetireIncompleteFrameOrWorkerWithoutExhaustingQuota(@TempDir Path root) throws Exception {
        claims = new ChunkRegistry(null, null);
        try (var journal = new DurableChunkJournal(root.resolve("wal"))) {
            registerReceiver(root, journal);
            server.start();
            try {
                var owner = UUID.randomUUID();
                groups.createGroup(owner);
                var link = login(owner);
                for (int generation = 1; generation <= 6; generation++) {
                    for (int i = 0; i < 6; i++) {
                        var result = link.request(firstFragment(generation)).get(5, TimeUnit.SECONDS);
                        assertTrue(result.json().get("accepted").getAsBoolean(), "代次 " + generation + " 帧 " + i);
                        assertFalse(result.json().get("committed").getAsBoolean());
                    }
                }
                assertEquals(0, journal.durableEpoch());
            } finally {
                clients.forEach(ControlClient::close);
                server.stop();
                HelloHandler.clearAll();
            }
        }
    }

    private static ControlMessage firstFragment(long generation) {
        var json = new JsonObject();
        json.addProperty("workerGeneration", generation);
        json.addProperty("sequence", 1);
        json.addProperty("transaction", UUID.randomUUID().toString());
        json.addProperty("totalBytes", TickFrame.MAX_WIRE);
        json.addProperty("part", 0);
        json.addProperty("sha256", "0".repeat(64));
        return ControlMessage.of(MessageType.TICK_COMMIT, json, new byte[ExitPayloadProtocol.FRAGMENT_BYTES]);
    }

    private Writer connect(int index) throws Exception {
        UUID owner = new UUID(801516, index * 2L + 1), member = new UUID(801516, index * 2L + 2);
        var remote = login(owner);
        login(member);
        groups.createGroup(owner);
        assertTrue(groups.addSecondary(owner, member));
        players.updateGroupRole(owner, owner, "primary");
        players.updateGroupRole(member, owner, "secondary");
        var anchor = new ChunkKey(DIM, index * 64 - 100, -7);
        var columns = new HashMap<ChunkKey, CompoundTag>();
        for (int x = 0; x < 3; ++x) for (int z = 0; z < 3; ++z) {
            var key = new ChunkKey(DIM, anchor.x() + x, anchor.z() + z);
            assertTrue(claims.tryClaim(key, owner).granted());
            var tag = new CompoundTag();
            tag.putString("Status", "minecraft:full");
            tag.putInt("xPos", key.x());
            tag.putInt("zPos", key.z());
            var state = new CompoundTag();
            state.putInt("version", 1);
            tag.put(ChunkState.KEY, state);
            if (x == 2 && z == 2) {
                // 每轮完整基线必须真实跨过单片边界；稳定时只发时钟引用。
                byte[] noise = new byte[ExitPayloadProtocol.FRAGMENT_BYTES + 4096];
                new Random(7733 + index).nextBytes(noise);
                tag.putByteArray("noise", noise);
            }
            columns.put(key, tag);
        }
        return new Writer(owner, member, remote, new TickFrame.Encoder(owner),
                new TickFrame.Mirror(4 << 20), anchor, columns);
    }

    private ControlConnection login(UUID id) throws Exception {
        var client = new ControlClient(address, server.boundPort());
        clients.add(client);
        var remote = client.connect();
        var request = new JsonObject();
        request.addProperty("clientId", id.toString());
        request.addProperty("playerName", "TickUser" + id.getLeastSignificantBits());
        request.addProperty("mode", "client");
        request.addProperty("version", Protocol.VERSION);
        var reply = remote.request(ControlMessage.of(MessageType.HELLO, request)).get(15, TimeUnit.SECONDS);
        assertTrue(reply.json().get("accepted").getAsBoolean());
        assertTrue(reply.json().get("durableTickCommits").getAsBoolean());
        return remote;
    }

    private static byte[] player(UUID id, ChunkKey anchor, int amount, int tick) throws Exception {
        var saved = new CompoundTag();
        saved.putUUID("UUID", id);
        saved.putString("Dimension", anchor.dimension());
        var position = new ListTag();
        position.add(DoubleTag.valueOf(anchor.x() * 16 + 5.5));
        position.add(DoubleTag.valueOf(70));
        position.add(DoubleTag.valueOf(anchor.z() * 16 + 0.5));
        saved.put("Pos", position);
        saved.putInt("transfer", amount);
        saved.putLong("tick", tick);
        return PlayerStateNbt.encode(saved);
    }

    private record Delivery(Writer writer, TickFrame.Prepared frame, AtomicLong lost,
                            CompletableFuture<TickTransport.Receipt> receipt) { }

    private static CompletableFuture<TickTransport.Receipt> send(Writer writer, TickFrame.Prepared frame) {
        return TickTransport.send(frame, part -> {
            // 本夹具每组只启动一个源实例，父端固定为该连接的第一代。
            part.json().addProperty("workerGeneration", 1);
            return writer.connection().request(part);
        });
    }

    private void runRound(DurableChunkJournal journal, int step) throws Exception {
        var pending = new ArrayList<Delivery>();
        long begin = System.nanoTime();
        for (Writer writer : writers) {
            int transferred = (step + writer.anchor().x() + 150) % 65;
            for (var tag : writer.active().values()) {
                tag.putLong("LastUpdate", step);
                tag.putLong("InhabitedTime", 2L * step);
            }
            writer.active().get(writer.anchor()).putInt("stock", 64 - transferred);
            var data = Map.of(writer.owner(), player(writer.owner(), writer.anchor(), 0, step),
                    writer.member(), player(writer.member(), writer.anchor(), transferred, step));
            var frame = writer.encoder().prepare(step, data, writer.active(), step % 1800 == 0);
            if (frame.byteCount() > ExitPayloadProtocol.FRAGMENT_BYTES) ++multipart;
            AtomicLong lost = new AtomicLong();
            var result = send(writer, frame);
            if (step == 1 || step % 97 == 0) {
                // 模拟源进程未看到最终回执，既不确认编码器也不推进影子状态，重发整份原事务。
                result = result.thenCompose(original -> {
                    lost.set(original.epoch());
                    return send(writer, frame);
                });
                ++retries;
            }
            pending.add(new Delivery(writer, frame, lost, result));
        }
        var epochs = new java.util.HashSet<Long>();
        for (var item : pending) {
            var receipt = item.receipt().get(30, TimeUnit.SECONDS);
            assertTrue(epochs.add(receipt.epoch()));
            if (item.lost().get() != 0) assertEquals(item.lost().get(), receipt.epoch());
            var writer = item.writer();
            writer.encoder().confirm(item.frame(), receipt.digest());
            assertTrue(writer.mirror().apply(writer.owner(), item.frame().wire()));
            assertEquals(step, writer.mirror().sequence());
            assertTrue(players.get(writer.member()).positionKnown());
            assertEquals(writer.anchor().x() * 16 + 5.5, players.get(writer.member()).x());
            ++commits;
        }
        assertEquals(commits, journal.durableEpoch());
        long duration = System.nanoTime() - begin;
        worstNanos = Math.max(worstNanos, duration);
        maximumHeap = Math.max(maximumHeap, Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
        totalNanos += duration;
        ++rounds;
    }

    private void checkRestored(Path files, DurableChunkJournal journal, Writer writer) throws Exception {
        var mirror = writer.mirror();
        for (var player : List.of(writer.owner(), writer.member())) {
            byte[] encoded = Files.readAllBytes(files.resolve(player + ".dat"));
            assertArrayEquals(mirror.player(player), encoded);
            assertEquals(rounds, PlayerStateNbt.decodeValidated(encoded).getLong("tick"));
        }
        for (var key : writer.active().keySet()) {
            var actual = journal.latest(key).orElseThrow();
            assertEquals(writer.owner(), actual.ownerId());
            assertArrayEquals(mirror.chunk(key), actual.payload());
            var tag = NbtIo.readCompressed(new ByteArrayInputStream(actual.payload()), NbtAccounter.create(4L << 20));
            assertEquals(writer.active().get(key), tag);
            if (key.equals(writer.anchor())) {
                var carrier = PlayerStateNbt.decodeValidated(mirror.player(writer.member()));
                assertEquals(64, carrier.getInt("transfer") + tag.getInt("stock"));
            }
        }
    }

    private void record(Path root, DurableChunkJournal journal, boolean complete) throws Exception {
        var status = new JsonObject();
        status.addProperty("start", started.toString());
        status.addProperty("updated", Instant.now().toString());
        status.addProperty("complete", complete);
        status.addProperty("players", clients.size());
        status.addProperty("groups", writers.size());
        status.addProperty("rounds", rounds);
        status.addProperty("commits", commits);
        status.addProperty("retries", retries);
        status.addProperty("multipart", multipart);
        status.addProperty("epoch", journal.durableEpoch());
        status.addProperty("columns", journal.latestCount());
        status.addProperty("segments", journal.storageStats().segments());
        status.addProperty("maxRoundMillis", worstNanos / 1_000_000.0);
        status.addProperty("meanRoundMillis", totalNanos / 1_000_000.0 / rounds);
        status.addProperty("sampledPeakHeap", maximumHeap);
        JsonUtil.writeFileAtomic(root.resolve("summary.json"), status);
    }
}
