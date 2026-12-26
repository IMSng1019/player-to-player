package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeScore;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ChunkUploadService;
import imsng.player_to_player.group.PlayerStateNbt;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.registry.RegistryMutationJournal;
import imsng.player_to_player.util.Sha256;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 真实中心 TCP 控制连接，游戏侧用可以延迟确认和主动断开的成员模拟。 */
class PrimaryRecoveryTest {
    private final UUID primary = UUID.randomUUID(), backup = UUID.randomUUID(), follower = UUID.randomUUID();
    private final ChunkKey key = new ChunkKey("minecraft:overworld", -1, 2);
    private final String loopback = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer control = new ControlServer(loopback, 0);
    private final GroupTable groups = new GroupTable(() -> this.journal.durableEpoch());
    private final ComputeTable computes = new ComputeTable();
    private final PlayerTable players = new PlayerTable();
    private final GlobalConfig config = new GlobalConfig();
    private final DisconnectCleanupBarrier barrier = new DisconnectCleanupBarrier();
    private final List<ControlClient> clients = new ArrayList<>();
    private final CompletableFuture<ControlMessage> assigned = new CompletableFuture<>();
    private final CompletableFuture<UUID> follow = new CompletableFuture<>();
    private final CompletableFuture<ControlMessage> failure = new CompletableFuture<>();
    private final CompletableFuture<Void> prepared = new CompletableFuture<>();
    private final CompletableFuture<Boolean> confirm = new CompletableFuture<>();
    private final CompletableFuture<Void> frozen = new CompletableFuture<>();
    private final CompletableFuture<Void> flush = new CompletableFuture<>();
    private ChunkRegistry registry;
    private DurableChunkJournal journal;
    private DisconnectCleanupQueue cleanup;
    private ControlClient lost;
    private Path playerDir;
    private boolean blockFlush;
    private boolean staleTerrain;

    private ControlClient connect(UUID member) throws Exception {
        var client = new ControlClient(loopback, control.boundPort());
        clients.add(client);
        client.on(MessageType.SPLIT_PREPARE, (conn, msg) -> {
            if (!"primary_lost".equals(msg.json().get("reason").getAsString())) return;
            prepared.complete(null);
            confirm.thenAccept(accepted -> {
                JsonObject out = msg.json().deepCopy();
                out.addProperty("accepted", accepted);
                conn.send(msg.reply(MessageType.SPLIT_PREPARE, out, null));
            });
        });
        client.on(MessageType.ROLE_ASSIGN, (conn, msg) -> assigned.complete(msg));
        client.on(MessageType.SPLIT_FAILED, (conn, msg) -> failure.complete(msg));
        var connection = client.connect();
        JsonObject hello = new JsonObject();
        hello.addProperty("clientId", member.toString());
        hello.addProperty("playerName", member.equals(primary) ? "Host" : member.equals(backup) ? "Backup" : "Follower");
        hello.addProperty("version", Protocol.VERSION);
        assertTrue(connection.request(ControlMessage.of(MessageType.HELLO, hello))
                .get(5, TimeUnit.SECONDS).json().get("accepted").getAsBoolean());
        return client;
    }

    private void setup(Path root, boolean committedChunk) throws Exception {
        SharedConstants.tryDetectVersion();
        playerDir = root.resolve("players");
        journal = new DurableChunkJournal(root.resolve("wal"));
        registry = new ChunkRegistry(null, null, new RegistryMutationJournal(root.resolve("registry.wal")));
        control.on(MessageType.HELLO, new HelloHandler(config, computes,
                new EnvironmentSnapshotManager(root.resolve("source"), root.resolve("storage"), List.of(), 10),
                "test", players, null));
        var recovery = new PrimaryRecovery(config, groups, computes, players, registry, journal,
                playerDir, () -> { }, (host, members) -> follow.complete(members.iterator().next()), () -> true);
        cleanup = new DisconnectCleanupQueue(registry, groups, barrier, this::flushAll, recovery);
        control.onDisconnect(conn -> {
            if (!primary.equals(conn.peerId())) return;
            var task = new java.util.concurrent.atomic.AtomicReference<Runnable>();
            if (HelloHandler.unregisterIfCurrent(primary, conn, () -> task.set(cleanup.prepare(primary)))) {
                frozen.complete(null);
                task.get().run();
            }
        });
        control.start();
        lost = connect(primary);
        groups.createGroup(primary);
        assertTrue(registry.tryClaim(key, primary).granted());
        if (staleTerrain) storeAnchor();
        for (UUID member : List.of(backup, follower)) {
            connect(member);
            groups.addSecondary(primary, member);
            players.updateGroupRole(member, primary, "secondary");
            players.updatePosition(member, key.dimension(), -3, 70, 36);
            var load = new RuntimeLoad(-1, 0, 30, 1, 0, true, primary, true, false, 0, 0);
            computes.update(member, new ComputeScore("test", member.equals(backup) ? 2000 : 1000, 0,
                    "unknown", 2L << 30, 8L << 30), load);
            CompoundTag tag = new CompoundTag();
            tag.putUUID("UUID", member);
            tag.putString("Dimension", key.dimension());
            ListTag pos = new ListTag();
            for (double value : new double[]{-3, 70, 36}) pos.add(DoubleTag.valueOf(value));
            tag.put("Pos", pos);
            byte[] data = PlayerStateNbt.encode(tag);
            assertTrue(groups.playerUploads(primary, member).write(HelloHandler.connectionOf(primary), member, 1,
                    Sha256.hex(data), () -> true, () -> PlayerDataFileStore.write(playerDir, member, data)));
        }
        if (committedChunk) storeAnchor();
    }

    private void storeAnchor() {
        CompoundTag chunk = new CompoundTag();
        chunk.putInt("xPos", key.x());
        chunk.putInt("zPos", key.z());
        chunk.putString("Status", "minecraft:full");
        var state = new CompoundTag();
        state.putInt("version", 1);
        chunk.put(ChunkState.KEY, state);
        journal.append(primary, new ChunkDeltaBatch(UUID.randomUUID(), 0, 0,
                List.of(ChunkDelta.of(key, 1, ChunkUploadService.compress(chunk)))));
    }

    private void flushAll() {
        if (blockFlush) flush.orTimeout(5, TimeUnit.SECONDS).join();
    }

    private void disconnect() throws Exception {
        lost.close();
        frozen.get(5, TimeUnit.SECONDS);
    }

    private void awaitRelease() throws Exception {
        CompletableFuture.runAsync(() -> barrier.await(primary)).get(10, TimeUnit.SECONDS);
    }

    @AfterEach
    void close() {
        confirm.complete(false);
        flush.complete(null);
        clients.forEach(ControlClient::close);
        control.stop();
        if (cleanup != null) cleanup.close();
        if (journal != null) journal.close();
        HelloHandler.clearAll();
    }

    @Test
    void committedRecoveryRevokesOrphanReplayAndWaitsForFlush(@TempDir Path root) throws Exception {
        setup(root, true);
        blockFlush = true;
        var oldClaim = groups.primaryAuthority(primary);
        disconnect();
        prepared.get(3, TimeUnit.SECONDS);
        assertTrue(registry.isExitFrozen(primary));
        assertFalse(registry.tryClaim(key, backup).granted());
        confirm.complete(true);
        assertFalse(assigned.isDone());
        flush.complete(null);
        awaitRelease();
        var role = assigned.get(3, TimeUnit.SECONDS).json();
        assertEquals("primary", role.get("role").getAsString());
        assertEquals(backup.toString(), role.get("primaryClientId").getAsString());
        assertEquals(follower, follow.get(3, TimeUnit.SECONDS));
        assertEquals(backup, groups.groupOf(follower));
        assertFalse(oldClaim.getAsBoolean());
        assertFalse(registry.isExitFrozen(primary));
        assertNull(registry.ownerOf(key));
        assertThrows(ChunkRegistry.ExpiredExitRecovery.class, () -> registry.freezeOrRecoverForExit(
                primary, Set.of(key), Set.of(primary, backup, follower), true));
        assertTrue(registry.tryClaim(key, backup).granted());
        assertFalse(registry.tryClaim(key, primary, oldClaim).granted());
    }

    @Test
    void closeScoresFavorTheAlreadyReplicatedStandby(@TempDir Path root) throws Exception {
        setup(root, true);
        // 两个副端都已预热。丙的跑分高出 10%，仅乙有来自本组的备用区块。
        var load = new RuntimeLoad(-1, 0, 30, 1, 0, true, primary, true, false, 41, 64000, true);
        computes.update(backup, new ComputeScore("test", 2000, 0, "unknown", 2L << 30, 8L << 30), load);
        computes.update(follower, new ComputeScore("test", 2200, 0, "unknown", 2L << 30, 8L << 30),
                computes.loadOf(follower));
        confirm.complete(true);
        disconnect();
        awaitRelease();
        assertEquals(backup.toString(), assigned.get(3, TimeUnit.SECONDS).json()
                .get("primaryClientId").getAsString());
        assertEquals(follower, follow.get(3, TimeUnit.SECONDS));
    }

    @Test
    void noTerrainUsesTheExistingProtectedOrphanRecovery(@TempDir Path root) throws Exception {
        setup(root, false);
        disconnect();
        awaitRelease();
        assertFalse(assigned.isDone());
        assertFalse(prepared.isDone());
        assertNull(groups.groupOf(backup));
        assertEquals(Set.of(key), registry.freezeOrRecoverForExit(primary, Set.of(key),
                Set.of(primary, backup, follower), true));
    }

    @Test
    void sameOwnerFromPreviousMembershipCannotSubstituteForALiveAnchor(@TempDir Path root) throws Exception {
        staleTerrain = true;
        setup(root, false);
        confirm.complete(true);
        disconnect();
        awaitRelease();
        assertFalse(prepared.isDone());
        assertFalse(assigned.isDone());
    }

    @Test
    void emptyOrChangedPlayerFileNeverGrantsRecovery(@TempDir Path root) throws Exception {
        setup(root, true);
        java.nio.file.Files.write(playerDir.resolve(follower + ".dat"), new byte[]{1, 2, 3});
        disconnect();
        awaitRelease();
        assertFalse(prepared.isDone());
        assertFalse(assigned.isDone());
    }

    @Test
    void refusalFallsBackWithoutStrandingAnAcknowledgedParticipant(@TempDir Path root) throws Exception {
        setup(root, true);
        disconnect();
        prepared.get(3, TimeUnit.SECONDS);
        confirm.complete(false);
        awaitRelease();
        assertFalse(assigned.isDone());
        assertNotNull(failure.get(3, TimeUnit.SECONDS));
        assertFalse(registry.isExitFrozen(primary));
        assertTrue(groups.primariesSnapshot().isEmpty());
    }

    @Test
    void memoryShortageCannotForceACrashPromotion(@TempDir Path root) throws Exception {
        config.minFreeMemoryBytes = 5L << 30;
        setup(root, true);
        disconnect();
        awaitRelease();
        assertFalse(prepared.isDone());
        assertFalse(assigned.isDone());
    }

    @Test
    void replacedControlCannotInheritPendingPromotion(@TempDir Path root) throws Exception {
        setup(root, true);
        disconnect();
        prepared.get(3, TimeUnit.SECONDS);
        connect(backup);
        confirm.complete(true);
        awaitRelease();
        assertFalse(assigned.isDone());
        assertNull(groups.groupOf(backup));
        assertNotNull(failure.get(3, TimeUnit.SECONDS));
    }
}
