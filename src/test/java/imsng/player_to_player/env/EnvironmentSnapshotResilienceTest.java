package imsng.player_to_player.env;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.io.UncheckedIOException;
import static org.junit.jupiter.api.Assertions.*;

/** 在独立临时目录验证长期运行时的损坏恢复和暂时不可读边界。 */
class EnvironmentSnapshotResilienceTest {
    @TempDir Path root;

    private EnvironmentSnapshotStore store() {
        return new EnvironmentSnapshotStore(root.resolve("game"), root.resolve("repo"), List.of());
    }

    @Test void fullPassRepairsEvenSameLengthCorruptionWithoutChangingSnapshotId() throws Exception {
        Path source = Files.createDirectories(root.resolve("game"));
        Files.writeString(source.resolve("pack.txt"), "abc");
        var store = store();
        var initial = store.buildSnapshot();
        var blob = store.blobPath(initial.manifest().files().get("pack.txt").sha256());
        for (var damaged : List.of("bad", "truncated-or-extended")) {
            var time = Files.getLastModifiedTime(blob);
            Files.writeString(blob, damaged);
            Files.setLastModifiedTime(blob, time);
            assertEquals(initial.snapshotId(), store.buildSnapshot().snapshotId());
            assertEquals("abc", Files.readString(blob));
        }
    }

    @Test void restartQuarantinesDamagedManifestAndRestoresRequiredBytesFromSource() throws Exception {
        Path source = Files.createDirectories(root.resolve("game"));
        Files.writeString(source.resolve("pack.txt"), "abc");
        var store = store();
        var initial = store.buildSnapshot();
        var blob = store.blobPath(initial.manifest().files().get("pack.txt").sha256());
        Files.writeString(blob, "bad");
        var restarted = store();
        assertTrue(restarted.loadSnapshots().isEmpty());
        var recovered = restarted.buildSnapshot();
        assertEquals(initial.snapshotId(), recovered.snapshotId());
        assertEquals("abc", Files.readString(blob));
        assertTrue(store().loadSnapshots().containsKey(recovered.snapshotId()));
    }

    @Test void startupCannotResurrectSnapshotsThatOnceFollowedFileLinks() throws Exception {
        Path source = Files.createDirectories(root.resolve("game"));
        Files.writeString(source.resolve("file"), "abc");
        var initial = store().buildSnapshot();
        var manifest = root.resolve("repo/manifests").resolve(initial.snapshotId() + ".json");
        var json = imsng.player_to_player.util.JsonUtil.parseObject(Files.readString(manifest));
        json.remove("scanVersion");
        Files.writeString(manifest, json.toString());
        assertTrue(store().loadSnapshots().isEmpty());
        assertEquals(initial.snapshotId(), store().buildSnapshot().snapshotId());
    }

    @Test void busyNewFileCannotBeSilentlySkippedOrReplaceLastGoodSnapshot() throws Exception {
        Path source = Files.createDirectories(root.resolve("game"));
        Files.writeString(source.resolve("stable"), "stable");
        var store = new EnvironmentSnapshotStore(source, root.resolve("repo"), List.of(), path -> {
            if (path.endsWith("appending")) {
                Files.writeString(path, "X", java.nio.file.StandardOpenOption.APPEND);
            }
            return Files.newInputStream(path);
        });
        var initial = store.buildSnapshot();
        Files.writeString(source.resolve("appending"), "v1");
        assertThrows(IOException.class, store::buildSnapshot);
        assertEquals(Set.of(initial.snapshotId()), store().loadSnapshots().keySet());
        assertEquals("stable", new String(store.readAllBytes(initial, "stable")));
    }

    @Test void temporaryRootDisappearanceCannotBePublishedAsWholeTreeDeletion() throws Exception {
        Path source = Files.createDirectories(root.resolve("game"));
        Files.writeString(source.resolve("pack.txt"), "abc");
        var store = store();
        var initial = store.buildSnapshot();
        Files.move(source, root.resolve("pending-swap"));
        assertThrows(IOException.class, store::buildSnapshot);
        assertEquals("abc", new String(store.readAllBytes(initial, "pack.txt")));
    }

    @Test void emptyLeafIsPartOfSnapshotButExcludedLeafIsNot() throws Exception {
        var store = store();
        Path game = Files.createDirectories(root.resolve("game"));
        var initial = store.buildSnapshot();
        Files.createDirectories(game.resolve("mod/empty/子目录"));
        Files.createDirectories(game.resolve("logs"));
        var withEmpty = store.buildSnapshot();
        assertEquals(Set.of("mod/empty/子目录"), withEmpty.manifest().emptyDirectories());
        assertNotEquals(initial.snapshotId(), withEmpty.snapshotId());
        assertEquals(withEmpty.snapshotId(), store().loadSnapshots().get(withEmpty.snapshotId()).snapshotId());
        Files.writeString(game.resolve("mod/empty/子目录/file"), "");
        assertNotEquals(withEmpty.snapshotId(), store.buildSnapshot().snapshotId());
    }

    @Test void knownBusyFileKeepsLastBytesButBlocksPromotionUntilRecovered() throws Exception {
        var game = Files.createDirectories(root.resolve("game"));
        var busy = Files.writeString(game.resolve("busy.dat"), "v1");
        var regular = Files.writeString(game.resolve("regular.dat"), "v1");
        var locked = new AtomicBoolean();
        // 在源文件打开边界模拟整段独占，测试不依赖特定操作系统的共享读语义。
        var store = new EnvironmentSnapshotStore(game, root.resolve("repo"), List.of(), path -> {
            if (locked.get() && path.equals(busy.toAbsolutePath().normalize())) throw new IOException("模拟模组独占打开");
            return Files.newInputStream(path);
        });
        var manager = new EnvironmentSnapshotManager(game, store, List.of(),
                Duration.ofMillis(50), Duration.ofMinutes(1), Duration.ofMinutes(1));
        try {
            manager.start();
            var first = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            assertFalse(manager.hasPendingUploads());
            manager.applyFileBatch(batch -> {
                assertTrue(manager.hasPendingUploads());
                locked.set(true);
                try {
                    Files.writeString(busy, "v2");
                    Files.writeString(regular, "v2");
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
                batch.addAll(List.of("busy.dat", "regular.dat"));
            });
            assertTrue(manager.hasPendingUploads());
            assertThrows(ExecutionException.class, () -> manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS));
            var partial = manager.current();
            assertNotEquals(first.snapshotId(), partial.snapshotId());
            assertEquals("v1", new String(store.readAllBytes(partial, "busy.dat")));
            assertEquals("v2", new String(store.readAllBytes(partial, "regular.dat")));
            assertTrue(manager.hasPendingUploads());
            locked.set(false);
            var recovered = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            assertFalse(manager.hasPendingUploads());
            assertEquals("v2", new String(store.readAllBytes(recovered, "busy.dat")));
        } finally { manager.stop(); }
    }

    @Test void linkCannotPublishExcludedBytesOrDirectoryContents() throws Exception {
        var game = Files.createDirectories(root.resolve("game"));
        var excluded = Files.createDirectories(game.resolve("logs"));
        var secret = Files.writeString(excluded.resolve("internal"), "private");
        try {
            Files.createSymbolicLink(game.resolve("alias"), secret);
            Files.createSymbolicLink(game.resolve("aliasDir"), excluded);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException unsupported) {
            // Windows 没有创建符号链接权限时，用系统能提供的真实普通文件仍验证排除树。
            if (!Files.exists(secret)) throw unsupported;
        }
        var snapshot = store().buildSnapshot();
        assertTrue(snapshot.manifest().files().isEmpty());
        assertTrue(snapshot.manifest().emptyDirectories().isEmpty());
    }
}
