package imsng.player_to_player.metadata;

import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.world.WorldIdentityMarker;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MetadataRecoveryTest {
    @TempDir Path dir;
    private final MetadataLineage lineage = new MetadataLineage(UUID.randomUUID(), UUID.randomUUID());

    private static CompoundTag fields(long day) {
        CompoundTag data = new CompoundTag();
        data.putLong("DayTime", day);
        data.putLong("Time", 410);
        return data;
    }

    @Test void pairedCleanStopImportsOfflineEditsAndDeletionsWithoutImportingPlayerOrForgedInternalKeys() throws Exception {
        CompoundTag previous = fields(2277);
        previous.putString("example:deleted", "old");
        previous.putInt("__p2pPrivate", 1);
        lineage.putInto(previous);
        MetadataRecovery.seal(previous);
        CompoundTag disk = fields(12345);
        MetadataRecovery.stamp(disk, previous);
        disk.putString("example:added", "new");
        disk.putInt("__p2pPrivate", 2);
        disk.put("Player", new CompoundTag());
        CompoundTag result = MetadataRecovery.reconcile(previous, true, disk, fields(2277), lineage, false);
        assertEquals(12345, result.getLong("DayTime"));
        assertFalse(result.contains("example:deleted"));
        assertEquals("new", result.getString("example:added"));
        assertEquals(1, result.getInt("__p2pPrivate"));
        assertFalse(result.contains("Player"));
        assertFalse(result.contains(MetadataRecovery.DISK_TOKEN));
        assertEquals(lineage, MetadataLineage.require(result));
        // 模拟进程启动后已写入新日志，但在下次原版保存之前崩溃。
        result.putLong("DayTime", 12399);
        assertEquals(12399, MetadataRecovery.reconcile(result, true, disk, disk, lineage, false).getLong("DayTime"));
    }

    @Test void conflictsRejectBeforeJournalAppendAndReleaseTheDirectoryLock() throws Exception {
        CompoundTag committed = fields(2277);
        lineage.putInto(committed);
        MetadataRecovery.seal(committed);
        try (var store = MetadataStore.open(dir, "id", committed)) {
            assertEquals(2277, store.snapshot().data().getLong("DayTime"));
        }
        byte[] before = Files.readAllBytes(dir.resolve("metadata.wal"));
        CompoundTag old = fields(12345);
        assertThrows(IOException.class, () -> MetadataStore.open(dir, "id", old, (prior, existing) ->
                MetadataRecovery.reconcile(prior, existing, old, old, lineage, false)));
        assertArrayEquals(before, Files.readAllBytes(dir.resolve("metadata.wal")));
        try (var store = MetadataStore.open(dir, "id", old, (prior, existing) ->
                MetadataRecovery.reconcile(prior, existing, old, old, lineage, true))) {
            assertEquals(2277, store.snapshot().data().getLong("DayTime"));
        }
    }

    @Test void legacyConflictRequiresChoiceAndAnotherInstanceCanNeverClaimTheJournal() throws Exception {
        CompoundTag old = fields(2277);
        CompoundTag migrated = MetadataRecovery.reconcile(old, true, old, old, lineage, false);
        assertEquals(lineage, MetadataLineage.require(migrated));
        assertThrows(IOException.class, () -> MetadataRecovery.reconcile(old, true, fields(8), old, lineage, false));
        var other = new MetadataLineage(UUID.randomUUID(), lineage.recoveryId());
        assertThrows(IOException.class, () -> MetadataRecovery.reconcile(migrated, true, old, old, other, true));
        assertFalse(other.matches(MetadataService.header(new MetadataSnapshot("id", 1, 1, migrated))));
    }

    @Test void explicitRestoreRotatesOnceAndKeepsOldJournals() throws Exception {
        var paths = new P2PPaths(dir);
        Path world = Files.createDirectory(dir.resolve("world"));
        var first = WorldIdentityMarker.bind(paths, world, "world", 42);
        Files.createDirectories(paths.metadataDir());
        Files.writeString(paths.metadataDir().resolve("sentinel"), "original");
        Path request = paths.root().resolve("recovery.txt");
        Files.writeString(request, "restore-world " + UUID.randomUUID());
        assertThrows(IOException.class, () -> WorldIdentityMarker.bind(paths, world, "world", 42));
        assertTrue(Files.isDirectory(paths.metadataDir()));
        Files.writeString(request, "restore-world " + first.instanceId);
        var restored = WorldIdentityMarker.bind(paths, world, "world", 42);
        assertEquals(first.instanceId, restored.instanceId);
        assertNotEquals(first.registryNamespace, restored.registryNamespace);
        assertNotEquals(first.recoveryId, restored.recoveryId);
        assertFalse(Files.exists(request));
        assertFalse(Files.exists(paths.metadataDir()));
        try (var files = Files.list(paths.root())) {
            Path archived = files.filter(path -> path.getFileName().toString().startsWith("world-metadata.stale-"))
                    .findFirst().orElseThrow();
            assertEquals("original", Files.readString(archived.resolve("sentinel")));
        }
        assertEquals(restored.recoveryId, WorldIdentityMarker.bind(paths, world, "world", 42).recoveryId);
    }
}
