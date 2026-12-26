package imsng.player_to_player.server;

import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.PlayerStateNbt;
import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.Sha256;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TickCommitterTest {
    private final UUID primary = UUID.randomUUID(), secondary = UUID.randomUUID();
    private final ChunkKey key = new ChunkKey("minecraft:overworld", 1, 8);
    private final GroupTable groups = new GroupTable();
    private final PlayerTable players = new PlayerTable();
    private final ChunkRegistry registry = new ChunkRegistry(null, null);
    private final TickFrame.Encoder encoder = new TickFrame.Encoder(primary);
    @TempDir Path dir;

    TickCommitterTest() {
        SharedConstants.tryDetectVersion();
        groups.createGroup(primary);
        groups.addSecondary(primary, secondary);
        players.declare(primary, "owner");
        players.declare(secondary, "guest");
        players.updateGroupRole(primary, primary, "primary");
        players.updateGroupRole(secondary, primary, "secondary");
        assertTrue(registry.tryClaim(key, primary).granted());
    }

    private TickCommitter target(DurableChunkJournal journal) {
        var data = ChunkDataHandlers.register((type,handler) -> {}, null, registry, journal);
        var checkpoints = new MergeCheckpointStore(journal, dir.resolve("players"), null);
        return new TickCommitter(primary, registry, groups, players, journal, checkpoints, data);
    }

    private byte[] player(UUID id, int items) throws Exception {
        var tag = new CompoundTag();
        tag.putUUID("UUID", id);
        tag.putString("Dimension", key.dimension());
        var pos = new ListTag();
        for (double n : new double[]{20.5,67.0,130.5}) pos.add(DoubleTag.valueOf(n));
        tag.put("Pos", pos);
        tag.putInt("items", items);
        return PlayerStateNbt.encode(tag);
    }

    private TickFrame.Prepared stage(int tick, int count) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", key.x()); tag.putInt("zPos", key.z());
        tag.putString("Status", "minecraft:full");
        tag.putInt("remaining", 100 - count);
        tag.putLong("LastUpdate", tick);
        tag.putLong("InhabitedTime", tick);
        var state = new CompoundTag(); state.putInt("version", 1); tag.put(ChunkState.KEY, state);
        return encoder.prepare(tick, Map.of(primary, player(primary, 0), secondary, player(secondary, count)),
                Map.of(key, tag), false);
    }

    @Test void recoveryMatchesTheLastAtomicPlayerAndChunkPairEvenIfTheAckWasLost() throws Exception {
        try (var journal = new DurableChunkJournal(dir.resolve("wal"))) {
            var target = target(journal);
            for (int tick = 1; tick <= 10; tick++) {
                int transferred = tick <= 4 ? 14 : 26;
                var frame = stage(tick, transferred);
                var ticket = target.ticket();
                var ack = target.commit(ticket, frame.wire());
                assertEquals(frame.digest(), ack.digest());
                assertEquals(tick, ack.sequence());
                long latest = journal.durableEpoch();
                assertEquals(ack, target.commit(ticket, frame.wire()));
                assertEquals(latest, journal.durableEpoch(), "重放不能修改存档顺序");
                encoder.confirm(frame, ack.digest());
                if (tick == 4 || tick == 9) assertTrue(journal.compact(1));
            }
            assertTrue(groups.playerUploads(primary, secondary).confirmed(Sha256.hex(player(secondary, 26))));
            assertTrue(players.get(secondary).positionKnown());
            assertEquals(20.5, players.get(secondary).x());
        }
        try (var journal = new DurableChunkJournal(dir.resolve("wal"))) {
            target(journal);
            var player = PlayerStateNbt.decodeValidated(Files.readAllBytes(dir.resolve("players/" + secondary + ".dat")));
            var terrain = NbtIo.readCompressed(new ByteArrayInputStream(journal.latest(key).orElseThrow().payload()),
                    NbtAccounter.create(1 << 20));
            assertEquals(26, player.getInt("items"));
            assertEquals(100, player.getInt("items") + terrain.getInt("remaining"));
            assertEquals(10, terrain.getLong("InhabitedTime"));
        }
    }

    @Test void gapStaleMemberAndRegrantedCoordinateCannotChangeThePreviousFrame() throws Exception {
        try (var journal = new DurableChunkJournal(dir.resolve("wal"))) {
            var target = target(journal);
            var frame = stage(1, 42);
            var ticket = target.ticket();
            target.commit(ticket, frame.wire());
            encoder.confirm(frame, frame.digest());
            var next = stage(2, 42);
            encoder.confirm(next, next.digest());
            var skipped = stage(3, 66);
            long prior = journal.durableEpoch();
            assertThrows(IllegalStateException.class, () -> target.commit(target.ticket(), skipped.wire()));
            assertTrue(registry.release(key, primary));
            assertTrue(registry.tryClaim(key, primary).granted());
            assertThrows(IllegalStateException.class, () -> target.commit(ticket, next.wire()));
            assertThrows(IllegalStateException.class, () -> target.commit(target.ticket(), next.wire()));
            groups.removeClient(secondary);
            groups.addSecondary(primary, secondary);
            assertThrows(IllegalStateException.class, () -> target.commit(ticket, skipped.wire()));
            assertEquals(prior, journal.durableEpoch());
            assertEquals(42, PlayerStateNbt.decodeValidated(Files.readAllBytes(
                    dir.resolve("players/" + secondary + ".dat"))).getInt("items"));
        }
    }

    @Test void clockDeltasDoNotRewriteLargeChunksAndSurviveBothColdAndHotRecovery() throws Exception {
        var state = new CompoundTag();
        state.putInt("version", 1);
        var tag = new CompoundTag();
        tag.put(ChunkState.KEY, state);
        tag.putInt("xPos", key.x());
        tag.putInt("zPos", key.z());
        tag.putString("Status", "minecraft:full");
        byte[] noise = new byte[256 << 10];
        new java.util.Random(93).nextBytes(noise);
        tag.putByteArray("fixture", noise);
        Path root = dir.resolve("wal");
        Path active = root.resolve("chunks.wal");
        try (var journal = new DurableChunkJournal(root)) {
            var target = target(journal);
            for (int tick = 1; tick <= 32; ++tick) {
                tag.putLong("LastUpdate", tick);
                tag.putLong("InhabitedTime", tick * 2L);
                var frame = encoder.prepare(tick, Map.of(primary, player(primary, tick)), Map.of(key, tag), false);
                assertEquals(tick > 1, frame.frame().columns().get(0).clockOnly());
                var receipt = target.commit(target.ticket(), frame.wire());
                encoder.confirm(frame, receipt.digest());
                if (tick == 1 || tick == 16) assertTrue(journal.compact(1));
            }
            assertTrue(Files.size(active) < 48_000, "16 次时钟更新不应写入 16 份 256 KiB 地形");
        }
        for (int round = 0; round < 2; ++round) {
            try (var journal = new DurableChunkJournal(root)) {
                var stored = journal.latest(key).orElseThrow();
                assertEquals(32, stored.durableEpoch());
                assertEquals(Sha256.hex(stored.payload()), stored.sha256());
                assertEquals(tag, NbtIo.readCompressed(new ByteArrayInputStream(stored.payload()),
                        NbtAccounter.create(1 << 20)));
                if (round == 0) assertTrue(journal.compact(1));
            }
        }
    }

    @Test void departureAllowsOnlyAnUnwrittenFrameToChangeItsRoster() throws Exception {
        try (var journal = new DurableChunkJournal(dir.resolve("wal"))) {
            var target = target(journal);
            var first = stage(1, 42);
            var receipt = target.commit(target.ticket(), first.wire());
            encoder.confirm(first, receipt.digest());
            var removed = stage(2, 44);
            var old = target.ticket();
            groups.removeClient(secondary);
            assertEquals(receipt, target.commit(target.ticket(), first.wire()), "之前的确认丢包可原样重取");
            assertThrows(imsng.player_to_player.group.TickTransport.RosterChanged.class,
                    () -> target.commit(old, removed.wire()));
            assertEquals(receipt.durableEpoch(), journal.durableEpoch());
            var tag = NbtIo.readCompressed(new ByteArrayInputStream(journal.latest(key).orElseThrow().payload()),
                    NbtAccounter.create(1 << 20));
            var reduced = encoder.prepare(3, Map.of(primary, player(primary, 6)), Map.of(key, tag), true);
            assertEquals(2, target.commit(target.ticket(), reduced.wire()).sequence());
            assertEquals(42, PlayerStateNbt.decodeValidated(Files.readAllBytes(
                    dir.resolve("players/" + secondary + ".dat"))).getInt("items"));
        }
    }

    @Test void failedPlayerPublishNeverGivesPermissionToReplaceAnAlreadyDurableFrame() throws Exception {
        Path playerDir = dir.resolve("players");
        Path wal = dir.resolve("wal");
        var original = stage(1, 33);
        try (var journal = new DurableChunkJournal(wal)) {
            var target = target(journal);
            // 路径临时被普通文件占用，复现 WAL 已经 force、玩家 .dat 尚无法替换。
            Files.createFile(playerDir);
            var admission = target.ticket();
            assertThrows(IllegalStateException.class, () -> target.commit(admission, original.wire()));
            assertTrue(journal.checkpointPending(original.frame().transaction()));
            groups.removeClient(secondary);
            var failure = assertThrows(IllegalStateException.class, () -> target.commit(admission, original.wire()));
            assertFalse(failure instanceof imsng.player_to_player.group.TickTransport.RosterChanged,
                    "写盘结果已知时不能通知计算实例换人重发");
        }
        Files.delete(playerDir);
        try (var journal = new DurableChunkJournal(wal)) {
            target(journal);
            assertFalse(journal.checkpointPending(original.frame().transaction()));
            assertEquals(33, PlayerStateNbt.decodeValidated(Files.readAllBytes(
                    playerDir.resolve(secondary + ".dat"))).getInt("items"));
            assertFalse(PlayerDataFileStore.pending(playerDir.resolve(secondary + ".dat")));
        }
    }

    @Test void tornClockRecordCannotReplaceThePreviousCompletePlayerAndChunk() throws Exception {
        Path wal = dir.resolve("wal");
        Path active = wal.resolve("chunks.wal");
        try (var journal = new DurableChunkJournal(wal)) {
            var target = target(journal);
            var first = stage(1, 12);
            encoder.confirm(first, target.commit(target.ticket(), first.wire()).digest());
            long offset = Files.size(active);
            var second = stage(2, 12);
            assertTrue(second.frame().columns().get(0).clockOnly());
            journal.appendTick(second.frame(), second.digest());
            assertTrue(Files.size(active) > offset);
        }
        try (var channel = java.nio.channels.FileChannel.open(active, java.nio.file.StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 3);
        }
        try (var journal = new DurableChunkJournal(wal)) {
            target(journal);
            assertEquals(1, journal.durableEpoch());
            var tag = NbtIo.readCompressed(new ByteArrayInputStream(journal.latest(key).orElseThrow().payload()),
                    NbtAccounter.create(1 << 20));
            assertEquals(1, tag.getLong("LastUpdate"));
            assertTrue(journal.pendingCheckpointPlayers().isEmpty());
        }
    }

    @Test void noGrantOrMissingPlayerAnchorCannotProduceACommit() throws Exception {
        try (var journal = new DurableChunkJournal(dir.resolve("wal"))) {
            var target = target(journal);
            var incomplete = encoder.prepare(1, Map.of(primary, player(primary, 4)), Map.of(), false);
            assertThrows(IllegalArgumentException.class, () -> target.commit(target.ticket(), incomplete.wire()));
            var valid = stage(2, 77);
            var expired = target.ticket();
            groups.removeClient(secondary);
            groups.addSecondary(primary, secondary);
            assertThrows(IllegalStateException.class, () -> target.commit(expired, valid.wire()));
            assertEquals(0, journal.durableEpoch());
            assertTrue(registry.release(key, primary));
            assertThrows(IllegalStateException.class, () -> target.commit(target.ticket(), valid.wire()));
            assertEquals(0, journal.durableEpoch());
        }
    }
}
