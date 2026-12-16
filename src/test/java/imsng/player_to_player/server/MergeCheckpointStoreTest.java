package imsng.player_to_player.server;

import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.group.PlayerStateNbt;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MergeCheckpointStoreTest {
    @TempDir Path root;
    private final UUID source = UUID.randomUUID();
    private final UUID merge = UUID.randomUUID();
    private final ChunkKey key = new ChunkKey("minecraft:overworld", -1, 2);

    private ExitCommitPayload checkpoint(int count) throws Exception {
        CompoundTag state = new CompoundTag();
        state.putString("Dimension", key.dimension());
        state.putUUID("UUID", source);
        state.putInt("XpLevel", count);
        ListTag pos = new ListTag();
        for (double coordinate : new double[]{-1, 70, 32}) pos.add(DoubleTag.valueOf(coordinate));
        state.put("Pos", pos);
        return new ExitCommitPayload(new ExitManifest(merge, source, source, Set.of(source), Set.of(key)),
                Map.of(source, PlayerStateNbt.encode(state)),
                List.of(ChunkDelta.of(key, 1, new byte[]{(byte) count})));
    }

    @Test
    void playerOnlyCommitSurvivesRestartButClickAloneCannotAuthorizeLivePlayer() throws Exception {
        var player = PlayerStateNbt.decodeValidated(checkpoint(7).playerData().get(source));
        player.putBoolean("player_to_player:respawn_requested", true);
        var manifest = new ExitManifest(merge, source, source, Set.of(source), Set.of());
        try (var wal = new DurableChunkJournal(root)) {
            var store = new MergeCheckpointStore(wal, root, null);
            player.putFloat("Health", 18);
            assertThrows(IllegalArgumentException.class, () -> store.apply(new ExitCommitPayload(
                    manifest, Map.of(source, PlayerStateNbt.encode(player)), List.of())));
            player.putFloat("Health", 0);
            store.apply(new ExitCommitPayload(manifest, Map.of(source, PlayerStateNbt.encode(player)), List.of()));
        }
        try (var wal = new DurableChunkJournal(root)) {
            new MergeCheckpointStore(wal, root, null);
            assertEquals(player, PlayerStateNbt.decodeValidated(Files.readAllBytes(root.resolve(source + ".dat"))));
            assertTrue(wal.latest(key).isEmpty());
        }
    }

    @Test
    void recoversBothHalvesAndNeverReplaysOverNewerPlayer() throws Exception {
        ExitCommitPayload first = checkpoint(3);
        ExitCommitPayload later = checkpoint(8);
        Path file = root.resolve(source + ".dat");
        try (var wal = new DurableChunkJournal(root)) {
            wal.appendCheckpoint(first); // 模拟刷盘成功后正式玩家文件还没写就断电
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertTrue(wal.exitCommits().isEmpty());
            assertArrayEquals(new byte[]{3}, wal.latest(key).orElseThrow().payload());
            new MergeCheckpointStore(wal, root, null);
            assertArrayEquals(first.playerData().get(source), Files.readAllBytes(file));
            assertTrue(PlayerDataFileStore.write(root, source, later.playerData().get(source)));
        }
        try (var wal = new DurableChunkJournal(root)) {
            var store = new MergeCheckpointStore(wal, root, null);
            store.apply(first);
            assertThrows(IllegalArgumentException.class, () -> store.apply(later));
            assertArrayEquals(later.playerData().get(source), Files.readAllBytes(file));
            assertFalse(PlayerDataFileStore.pending(file));
            assertTrue(wal.pendingCheckpointPlayers().isEmpty());
        }
    }

    @Test
    void truncatedMarkerPublishesNeitherHalf() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            wal.appendCheckpoint(checkpoint(1));
        }
        try (var file = FileChannel.open(root.resolve("chunks.wal"), StandardOpenOption.WRITE)) {
            file.truncate(file.size() - 1);
        }
        try (var wal = new DurableChunkJournal(root)) {
            new MergeCheckpointStore(wal, root, null);
            assertTrue(wal.latest(key).isEmpty());
            assertFalse(Files.exists(root.resolve(source + ".dat")));
        }
    }

    @Test
    void fileFailureBlocksRacingPlayerUploadUntilRetry() throws Exception {
        Path directory = root.resolve("players");
        Files.createFile(directory);
        var payload = checkpoint(9);
        try (var wal = new DurableChunkJournal(root)) {
            var store = new MergeCheckpointStore(wal, directory, null);
            assertThrows(IllegalStateException.class, () -> store.apply(payload));
            Files.delete(directory);
            assertFalse(PlayerDataFileStore.write(directory, source, checkpoint(1).playerData().get(source)));
            store.apply(payload);
            assertArrayEquals(payload.playerData().get(source), Files.readAllBytes(directory.resolve(source + ".dat")));
        }
    }
}
