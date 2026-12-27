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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class EnvironmentPublicationTest {
    @TempDir Path directory;

    @Test void retiringAnAdmissionVersionKeepsBlobsUntilRetentionExpires() throws Exception {
        var source = Files.createDirectories(directory.resolve("source"));
        var repository = directory.resolve("repository");
        var file = Files.writeString(source.resolve("config.json"), "old");
        var manager = new EnvironmentSnapshotManager(source, repository, List.of(),
                Duration.ofMillis(20), Duration.ofMillis(60), Duration.ofMillis(150));
        try {
            manager.start();
            var first = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            assertTrue(manager.pinForAdmission(first.snapshotId()));
            assertFalse(manager.pinForAdmission("missing"));
            manager.applyFileBatch(batch -> {
                write(file, "new");
                batch.add("config.json");
            });
            var second = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            assertNotEquals(first.snapshotId(), second.snapshotId());
            Thread.sleep(450); // 跨越多个回收周期，期间不经 find 刷新访问时间。
            assertArrayEquals("old".getBytes(), manager.readChunk(manager.find(first.snapshotId()), "config.json", 0, 8));
            assertTrue(manager.pinForAdmission(second.snapshotId()));
            Path old = repository.resolve("manifests").resolve(first.snapshotId() + ".json");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (Files.exists(old) && System.nanoTime() < deadline) Thread.sleep(30);
            assertFalse(Files.exists(old));
            assertNull(manager.find(first.snapshotId()));
            assertNotNull(manager.find(second.snapshotId()));
        } finally { manager.stop(); }
    }

    @Test void batchGateDoesNotPublishHalfWrittenFilesAndReaderTimeoutIsIsolated() throws Exception {
        var source = Files.createDirectories(directory.resolve("source"));
        var manager = new EnvironmentSnapshotManager(source, directory.resolve("repo"), List.of(),
                Duration.ofMillis(20), Duration.ofSeconds(20), Duration.ofMinutes(10));
        try {
            manager.start();
            var first = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            var waiting = new AtomicReference<CompletableFuture<EnvironmentSnapshot>>();
            manager.applyFileBatch(batch -> {
                write(source.resolve("a.json"), "1");
                batch.add("a.json");
                manager.requestRefresh();
                // 模拟第一个接管请求中途断线，不能取消第二个请求正在等待的同一批发布。
                manager.publishedAfterUpdates().cancel(false);
                waiting.set(manager.publishedAfterUpdates());
                try { Thread.sleep(120); }
                catch (InterruptedException error) { throw new AssertionError(error); }
                assertFalse(waiting.get().isDone());
                assertEquals(first.snapshotId(), manager.current().snapshotId());
                write(source.resolve("b.json"), "2");
                batch.add("b.json");
            });
            var result = waiting.get().get(5, TimeUnit.SECONDS);
            assertEquals(java.util.Set.of("a.json", "b.json"), result.manifest().files().keySet());
            assertEquals(result.snapshotId(), manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS).snapshotId());
        } finally { manager.stop(); }
    }

    @Test void stopFailsOutstandingReadersWithoutReturningStaleSnapshot() throws Exception {
        var manager = new EnvironmentSnapshotManager(directory.resolve("source"), directory.resolve("repo"), List.of(),
                Duration.ofSeconds(20), Duration.ofSeconds(30), Duration.ofMinutes(10));
        try {
            manager.start();
            manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            manager.requestRefresh();
            var waiting = manager.publishedAfterUpdates();
            manager.stop();
            assertTrue(waiting.isCompletedExceptionally());
            assertTrue(manager.publishedAfterUpdates().isCompletedExceptionally());
        } finally { manager.stop(); }
    }

    @Test void aTakeoverAdvancesTheQueuedBuildAndTheNormalReaderGetsTheSameVersion() throws Exception {
        var source = Files.createDirectories(directory.resolve("source"));
        var file = Files.writeString(source.resolve("config.json"), "before");
        var manager = new EnvironmentSnapshotManager(source, directory.resolve("repo"), List.of(),
                Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10));
        try {
            manager.start();
            var initial = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            manager.applyFileBatch(batch -> {
                write(file, "after");
                batch.add("config.json");
            });
            var regular = manager.publishedAfterUpdates();
            assertFalse(regular.isDone(), "普通读取不应跳过防抖窗口");
            var urgent = manager.publishedForTakeover().get(5, TimeUnit.SECONDS);
            assertNotEquals(initial.snapshotId(), urgent.snapshotId());
            assertSame(urgent, regular.get(5, TimeUnit.SECONDS));
            assertArrayEquals("after".getBytes(), manager.readChunk(urgent, "config.json", 0, 8));
        } finally { manager.stop(); }
    }

    @Test void aTakeoverDuringAnUploadWaitsForTheWholeBatchBeforeExpediting() throws Exception {
        var source = Files.createDirectories(directory.resolve("source"));
        var manager = new EnvironmentSnapshotManager(source, directory.resolve("repo"), List.of(),
                Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10));
        var waiting = new AtomicReference<CompletableFuture<EnvironmentSnapshot>>();
        try {
            manager.start();
            var first = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            manager.applyFileBatch(batch -> {
                write(source.resolve("first.json"), "one");
                batch.add("first.json");
                manager.publishedForTakeover().cancel(false);
                waiting.set(manager.publishedForTakeover());
                assertFalse(waiting.get().isDone());
                assertSame(first, manager.current());
                write(source.resolve("last.json"), "two");
                batch.add("last.json");
            });
            var result = waiting.get().get(5, TimeUnit.SECONDS);
            assertEquals(java.util.Set.of("first.json", "last.json"), result.manifest().files().keySet());
            assertEquals(result.snapshotId(), manager.current().snapshotId());
        } finally { manager.stop(); }
    }

    @Test void aLateChangeDuringPublicationRequiresAnotherFreshBuildForAllWaitingWorkers() throws Exception {
        var source = Files.createDirectories(directory.resolve("source"));
        var file = Files.writeString(source.resolve("config.json"), "one");
        var manager = new EnvironmentSnapshotManager(source, directory.resolve("repo"), List.of(),
                Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10));
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try {
            manager.start();
            manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            try (var listener = manager.onPublished(snapshot -> {
                started.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            })) {
                write(file, "two");
                manager.requestRefresh();
                var first = manager.publishedForTakeover();
                assertTrue(started.await(5, TimeUnit.SECONDS));
                write(file, "three");
                manager.requestRefresh();
                var following = manager.publishedForTakeover();
                var sameBuild = manager.publishedForTakeover();
                assertFalse(following.isDone());
                release.countDown();
                var previous = first.get(5, TimeUnit.SECONDS);
                var latest = following.get(5, TimeUnit.SECONDS);
                assertSame(latest, sameBuild.get(5, TimeUnit.SECONDS));
                assertNotEquals(previous.snapshotId(), latest.snapshotId());
                assertArrayEquals("three".getBytes(), manager.readChunk(latest, "config.json", 0, 8));
            }
        } finally {
            release.countDown();
            manager.stop();
        }
    }

    @Test void rejectedSourceReplacementCannotSatisfyAWaitingTakeoverWithTheOldSnapshot() throws Exception {
        var manager = new EnvironmentSnapshotManager(directory.resolve("source"), directory.resolve("repo"), List.of(),
                Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10));
        try {
            manager.start();
            var first = manager.publishedAfterUpdates().get(5, TimeUnit.SECONDS);
            manager.beginSourceUpdate();
            var waiting = manager.publishedForTakeover();
            assertFalse(waiting.isDone());
            manager.endSourceUpdate(false);
            assertTrue(waiting.isCompletedExceptionally());
            assertSame(first, manager.current());
            assertEquals(first.snapshotId(), manager.publishedForTakeover().get(5, TimeUnit.SECONDS).snapshotId());
        } finally { manager.stop(); }
    }

    private static void write(Path file, String value) {
        try { Files.writeString(file, value); }
        catch (IOException error) { throw new UncheckedIOException(error); }
    }
}
