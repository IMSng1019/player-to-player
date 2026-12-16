package imsng.player_to_player.env;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static org.junit.jupiter.api.Assertions.*;

/** 在长保留期内模拟大量小文件更新，不能依靠时间到期才限制常驻内存与磁盘。 */
class EnvironmentSnapshotCapacityTest {
    @TempDir Path root;

    private long count(String child) throws IOException {
        try (var paths = Files.list(root.resolve("repo").resolve(child))) {
            return paths.count();
        }
    }

    private EnvironmentSnapshot publish(EnvironmentSnapshotManager manager, Path file, int value) throws Exception {
        manager.applyFileBatch(changed -> {
            try { Files.writeString(file, Integer.toString(value)); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
            changed.add("counter");
        });
        return manager.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
    }

    @Test void activePinnedAndRecentlyRequestedVersionsSurviveImmediateCapacityCollection() throws Exception {
        var game = Files.createDirectories(root.resolve("game"));
        var file = Files.writeString(game.resolve("counter"), "0");
        var manager = new EnvironmentSnapshotManager(game, root.resolve("repo"), List.of(),
                Duration.ofMillis(1), Duration.ofMinutes(5), Duration.ofHours(4));
        try {
            manager.start();
            var pinned = manager.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
            assertTrue(manager.pinForAdmission(pinned.snapshotId()));
            var downloading = publish(manager, file, 1);
            assertNotNull(manager.find(downloading.snapshotId()));
            var old = publish(manager, file, 2);
            var firstPage = publish(manager, file, 3);
            assertEquals(firstPage.snapshotId(), manager.currentForDownload().snapshotId());
            for (int i = 4; i < 40; i++) {
                publish(manager, file, i);
                // 持续请求同一个版本只续期，不额外分配一份受保护的快照。
                assertNotNull(manager.find(downloading.snapshotId()));
            }
            assertTrue(count("manifests") <= 32);
            assertTrue(count("blobs") <= 32);
            assertNull(manager.find(old.snapshotId()));
            assertNotNull(manager.find(firstPage.snapshotId()));
            assertEquals("0", new String(manager.readChunk(manager.find(pinned.snapshotId()), "counter", 0, 8)));
            assertEquals("1", new String(manager.readChunk(manager.find(downloading.snapshotId()), "counter", 0, 8)));
            assertEquals("39", new String(manager.readChunk(manager.current(), "counter", 0, 8)));
        } finally { manager.stop(); }
    }

    @Test void startupLimitsHistoricalVersionsBeforeRestoringAllOfThemIntoMemory() throws Exception {
        var game = Files.createDirectories(root.resolve("game"));
        var store = new EnvironmentSnapshotStore(game, root.resolve("repo"), List.of());
        for (int i = 0; i < 38; i++) {
            Files.writeString(game.resolve("counter"), Integer.toString(i));
            store.buildSnapshot();
        }
        var manager = new EnvironmentSnapshotManager(game, root.resolve("repo"), List.of(), 60);
        try {
            manager.start();
            var latest = manager.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
            assertEquals("37", new String(manager.readChunk(latest, "counter", 0, 8)));
            assertTrue(count("manifests") <= 32);
            assertTrue(count("blobs") <= 32);
        } finally { manager.stop(); }
    }

    @Test void stoppingWhileFirstSnapshotIsBeingWrittenWaitsForWriter() throws Exception {
        var game = Files.createDirectories(root.resolve("game"));
        Files.writeString(game.resolve("counter"), "0");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = new EnvironmentSnapshotStore(game, root.resolve("repo"), List.of(), path -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { throw new IOException(interrupted); }
            return Files.newInputStream(path);
        });
        var manager = new EnvironmentSnapshotManager(game, store, List.of(),
                Duration.ofMillis(10), Duration.ofMinutes(1), Duration.ofMinutes(1));
        manager.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var stopping = CompletableFuture.runAsync(manager::stop);
        try {
            assertThrows(TimeoutException.class, () -> stopping.get(120, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            stopping.get(5, TimeUnit.SECONDS);
        }
        assertEquals(0, count("staging"));
    }
}
