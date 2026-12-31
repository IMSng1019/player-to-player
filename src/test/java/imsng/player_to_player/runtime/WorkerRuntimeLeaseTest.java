package imsng.player_to_player.runtime;

import imsng.player_to_player.config.P2PPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class WorkerRuntimeLeaseTest {
    @TempDir Path temp;

    @Test void originalWorldLockCoversOnlyItsOwnEscapedInstallation() throws Exception {
        var paths = new P2PPaths(temp);
        var world = paths.worldFolder("realm", "main+world");
        var root = world.resolve("runtime");
        var working = Files.createDirectories(P2PPaths.workerInstallation(world));
        try (var lease = WorkerRuntimeLease.acquire(root)) {
            assertThrows(IOException.class, () -> WorkerRuntimeLease.acquire(root));
            assertThrows(IOException.class, () -> lease.markReady(root.resolve("primary"), "old", Runnable::run));
            assertThrows(IOException.class, () -> lease.markReady(
                    P2PPaths.workerInstallation(paths.worldFolder("realm", "other")), "other", Runnable::run));
            lease.markReady(working, "new", Runnable::run);
            assertTrue(Files.readString(working.resolve(RuntimeInstallation.CACHE_IDENTITY)).startsWith("new\n"));
        }
        assertFalse(Files.exists(root.resolve("primary")));
    }

    @Test void publicationDoesNotWaitForReclaimButTheNextGenerationMustWaitForIt() throws Exception {
        Path root = temp.resolve("runtime");
        Path environment = temp.resolve("environment");
        Path working = root.resolve("primary");
        Path mod = environment.resolve("mods/managed.jar");
        Files.createDirectories(mod.getParent());
        Files.writeString(mod, "first");
        var lease = WorkerRuntimeLease.acquire(root);
        RuntimeInstallation.install(environment, working, "world", Map.of(), "one");
        RuntimeInstallation.markReady(working, "one");
        Files.writeString(working.resolve("local.txt"), "user data");
        Files.writeString(mod, "second");
        RuntimeInstallation.install(environment, working, "world", Map.of(), "two");
        Path backup;
        try (var paths = Files.list(root)) {
            backup = paths.filter(path -> path.getFileName().toString().startsWith("primary.previous-"))
                    .findFirst().orElseThrow();
        }
        AtomicReference<Runnable> queued = new AtomicReference<>();
        // 人工控制后台任务开始的时刻，验证 READY 已可发布，旧目录清理仍未开始。
        lease.markReady(working, "two", queued::set);
        assertNotNull(queued.get());
        assertTrue(Files.exists(working.resolve(RuntimeInstallation.CACHE_IDENTITY)));
        assertTrue(Files.exists(backup.resolve("mods/managed.jar")));
        assertThrows(IOException.class, () -> lease.markReady(working, "two", Runnable::run));
        var closing = new CountDownLatch(1);
        var released = CompletableFuture.runAsync(() -> {
            closing.countDown();
            assertDoesNotThrow(lease::close);
        });
        try {
            assertTrue(closing.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> released.get(100, TimeUnit.MILLISECONDS));
            assertThrows(IOException.class, () -> WorkerRuntimeLease.acquire(root));
        } finally {
            queued.get().run();
        }
        released.get(5, TimeUnit.SECONDS);
        assertFalse(Files.exists(backup));
        assertEquals("second", Files.readString(working.resolve("mods/managed.jar")));
        assertEquals("user data", Files.readString(backup.resolveSibling(
                backup.getFileName().toString().replace("previous-", "preserved-")).resolve("local.txt")));
        try (var next = WorkerRuntimeLease.acquire(root)) {
            assertThrows(IOException.class, () -> lease.markReady(working, "stale", Runnable::run));
            // 过期会话再次关闭，不能删除下一代持有者刚写入的标记。
            Files.writeString(root.resolve(".worker.pid"), "123");
            lease.close();
            assertEquals("123", Files.readString(root.resolve(".worker.pid")));
        }
    }

    @Test void anUnavailableExecutorCannotInvalidateReadyDataOrLeaveTheDirectoryLocked() throws Exception {
        Path working = temp.resolve("primary");
        Files.createDirectories(working);
        try (var lease = WorkerRuntimeLease.acquire(temp)) {
            assertThrows(IOException.class, () -> lease.markReady(temp.resolve("other"), "hash", Runnable::run));
            assertFalse(Files.exists(temp.resolve("other")));
            lease.markReady(working, "hash", task -> { throw new RejectedExecutionException("关停"); });
            assertTrue(Files.readString(working.resolve(RuntimeInstallation.CACHE_IDENTITY)).startsWith("hash\n"));
        }
        try (var ignored = WorkerRuntimeLease.acquire(temp)) {
            assertTrue(Files.isDirectory(working));
        }
    }
}
