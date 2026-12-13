package imsng.player_to_player.metadata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import imsng.player_to_player.world.WorldIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class MetadataFilesTest {
    @TempDir Path directory;
    private final MetadataLineage lineage = new MetadataLineage(UUID.randomUUID(), UUID.randomUUID());
    private static CompoundTag data(long seed, long day, long time) {
        CompoundTag value = new CompoundTag();
        CompoundTag generation = new CompoundTag(); generation.putLong("seed", seed);
        value.put("WorldGenSettings", generation); value.putLong("DayTime", day); value.putLong("Time", time);
        return value;
    }
    private MetadataSnapshot snapshot(CompoundTag data) {
        return snapshot(data, lineage);
    }
    private static MetadataSnapshot snapshot(CompoundTag data, MetadataLineage lineage) {
        data = data.copy();
        if (lineage != null) lineage.putInto(data);
        CompoundTag root = new CompoundTag(); root.put("Data", data);
        return new MetadataSnapshot(WorldIdentity.ofLevelData(root).orElseThrow(), 4, 2, data);
    }
    private void write(Path world, CompoundTag data) throws Exception {
        Files.createDirectories(world); CompoundTag root = new CompoundTag(); root.put("Data", data);
        NbtIo.writeCompressed(root, world.resolve("level.dat"));
    }

    @Test void sameCacheRetainsPlayerButUsesFreshClockAndMetadata() throws Exception {
        Path environment = directory.resolve("environment"); Files.createDirectories(environment);
        Path save = directory.resolve("save");
        CompoundTag old = data(42, 10, 900);
        MetadataFiles.prepareSave(environment, save, snapshot(old), 1234);
        CompoundTag player = new CompoundTag(); player.putString("inventory", "valuable"); old.put("Player", player);
        old.putString("deletedField", "stale"); write(save, old);
        CompoundTag authoritative = data(42, 7000, 80); authoritative.putString("modField", "retained");
        authoritative.putString("__p2pCommandReceipt", "internal-authority-ledger");
        MetadataFiles.prepareSave(environment, save, snapshot(authoritative), 1234, lineage);
        CompoundTag result = NbtIo.readCompressed(save.resolve("level.dat"), NbtAccounter.unlimitedHeap()).getCompound("Data");
        assertEquals(7000, result.getLong("DayTime")); assertEquals(80, result.getLong("Time"));
        assertEquals(player, result.getCompound("Player")); assertEquals("retained", result.getString("modField"));
        assertFalse(result.contains("deletedField"));
        assertFalse(result.contains("__p2pCommandReceipt"));
        assertFalse(result.contains("__p2pInstanceId"));
        assertFalse(result.contains("__p2pRecoveryId"));
        assertArrayEquals(Files.readAllBytes(save.resolve("level.dat")), Files.readAllBytes(save.resolve("level.dat_old")));
    }

    @Test void sameGeneratorWithNewWorldOrRestoreQuarantinesPlayerAndSavedData() throws Exception {
        Path env = directory.resolve("env");
        Path save = directory.resolve("save");
        var old = data(42, 0, 78);
        MetadataFiles.prepareSave(env, save, snapshot(old), 1234);
        var reset = new MetadataLineage(UUID.randomUUID(), lineage.recoveryId());
        var restored = new MetadataLineage(reset.instanceId(), UUID.randomUUID());
        for (MetadataLineage next : java.util.List.of(reset, restored)) {
            old.put("Player", new CompoundTag());
            write(save, old);
            Files.writeString(Files.createDirectories(save.resolve("data")).resolve("mod.dat"), "old");
            MetadataFiles.prepareSave(env, save, snapshot(data(42, 2277, 776), next), 1234);
            assertFalse(Files.exists(save.resolve("data/mod.dat")));
            CompoundTag result = NbtIo.readCompressed(save.resolve("level.dat"), NbtAccounter.unlimitedHeap()).getCompound("Data");
            assertFalse(result.contains("Player"));
            assertEquals(776, result.getLong("Time"));
        }
        try (var dirs = Files.list(directory)) {
            var backups = dirs.filter(dir -> dir.getFileName().toString().startsWith("save.stale-")).toList();
            assertEquals(2, backups.size());
            for (Path backup : backups) assertEquals("old", Files.readString(backup.resolve("data/mod.dat")));
        }
    }

    @Test void missingOrBrokenMarkerCannotBeAdoptedEvenWithMatchingGenerationHash() throws Exception {
        Path env = directory.resolve("env");
        // 历史环境内残留的标记不能被安装到本地目录，尤其不能在复制失败时伪装成安装完成。
        Files.writeString(Files.createDirectories(env).resolve(MetadataFiles.CACHE_IDENTITY), "foreign");
        Path save = directory.resolve("save");
        var old = data(42, 5, 6);
        write(save, old);
        for (boolean broken : new boolean[]{false, true}) {
            if (broken) Files.writeString(save.resolve(MetadataFiles.CACHE_IDENTITY), "truncated");
            Files.writeString(save.resolve("old.dat"), "leftover");
            MetadataFiles.prepareSave(env, save, snapshot(old), 1234);
            assertFalse(Files.exists(save.resolve("old.dat")));
        }
    }

    @Test void invalidSnapshotOrWorldChangeDuringWorkerLaunchLeavesPreparedPlayerAndCacheUntouched() throws Exception {
        Path env = directory.resolve("env");
        Path save = directory.resolve("save");
        var old = data(42, 5, 6);
        MetadataFiles.prepareSave(env, save, snapshot(old), 1234);
        old.put("Player", new CompoundTag());
        write(save, old);
        byte[] prepared = Files.readAllBytes(save.resolve("level.dat"));
        var changed = snapshot(data(42, 0, 99), new MetadataLineage(lineage.instanceId(), UUID.randomUUID()));
        assertThrows(IOException.class, () -> MetadataFiles.prepareSave(env, save, changed, 1234, lineage));
        assertThrows(IOException.class, () -> MetadataFiles.prepareSave(env, save, snapshot(old, null), 1234));
        CompoundTag noTime = old.copy();
        noTime.remove("Time");
        assertThrows(IOException.class, () -> MetadataFiles.prepareSave(env, save, snapshot(noTime), 1234));
        Files.writeString(save.resolve(MetadataFiles.CACHE_IDENTITY), "changed");
        assertThrows(IOException.class, () -> MetadataFiles.prepareSave(env, save, snapshot(old), 1234, lineage));
        assertArrayEquals(prepared, Files.readAllBytes(save.resolve("level.dat")));
        try (var dirs = Files.list(directory)) { assertEquals(1, dirs.count()); }
    }

    @Test void differentWorldQuarantinesEntireCacheBeforeInstallingSnapshot() throws Exception {
        Path environment = directory.resolve("environment"); Files.createDirectories(environment);
        Path save = directory.resolve("save");
        MetadataFiles.prepareSave(environment, save, snapshot(data(1, 0, 99)), 1234);
        Files.createDirectories(save.resolve("region")); Files.writeString(save.resolve("region/old.mca"), "old-chunks");
        MetadataFiles.prepareSave(environment, save, snapshot(data(2, 50, 5)), 1234);
        assertFalse(Files.exists(save.resolve("region/old.mca")));
        assertEquals(snapshot(data(2, 50, 5)).worldId(), WorldIdentity.ofLevelDatFile(save.resolve("level.dat")).orElseThrow());
        try (var files = Files.list(directory)) { assertTrue(files.anyMatch(path -> path.getFileName().toString().startsWith("save.stale-"))); }
    }

    @Test void refusesSnapshotWhoseGenerationIdentityDoesNotMatchEnvelope() {
        MetadataSnapshot invalid = new MetadataSnapshot("wrong-world", 0, 1, snapshot(data(42, 0, 0)).data());
        assertThrows(IOException.class, () -> MetadataFiles.prepareSave(directory.resolve("env"), directory.resolve("save"), invalid, 1234));
        assertFalse(Files.exists(directory.resolve("save")));
    }
}
