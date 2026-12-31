package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ExitBundle;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class WorkerExitBundleStoreTest {
    @TempDir Path temp;
    final UUID id = UUID.randomUUID();

    private ExitManifest manifest() {
        return new ExitManifest(UUID.randomUUID(), id, id, Set.of(id), Set.of());
    }

    private Path save(ExitManifest manifest) throws Exception {
        Path file = temp.resolve("exit-" + UUID.randomUUID() + ".bin");
        WorkerExitBundleStore.write(file, new ExitBundle(manifest, Map.of(id, new byte[]{1}), Map.of()));
        return file;
    }

    @Test void stoppingTheServerAloneDoesNotFinishPublication() throws Exception {
        var manifest = manifest();
        var file = save(manifest);
        var announced = new CompletableFuture<ExitBundle>();
        var process = new CompletableFuture<Void>();
        var result = WorkerExitBundleStore.publication(file, manifest, announced, process);
        assertFalse(result.isDone(), "原版停服和文件存在都不能替代交付回执");
        var bundle = WorkerExitBundleStore.read(file);
        announced.complete(bundle);
        assertSame(bundle, result.get(3, TimeUnit.SECONDS));
        process.complete(null);
        assertSame(bundle, result.join(), "进程结束不能覆盖已收到的结果");
    }

    @Test void processExitWithoutIpcReceiptRecoversOnlyTheMatchingCompleteFile() throws Exception {
        var expected = manifest();
        var file = save(expected);
        var stopped = CompletableFuture.completedFuture(0);
        var recovered = WorkerExitBundleStore.publication(file, expected, new CompletableFuture<>(), stopped);
        assertArrayEquals(new byte[]{1}, recovered.get(3, TimeUnit.SECONDS).playerData(id));
        assertTrue(Files.exists(file), "完成本地核对不代表中心确认，不能删除退出包");

        // 进程退出码为 0 也可能没有发布完毕。无文件、错误事务和写到一半的文件都必须立即报告。
        Path broken = save(expected);
        Files.write(broken, new byte[]{0, 0});
        for (Path invalid : java.util.List.of(temp.resolve("missing.bin"), save(manifest()), broken)) {
            var failed = WorkerExitBundleStore.publication(invalid, expected, new CompletableFuture<>(), stopped);
            assertThrows(ExecutionException.class, () -> failed.get(3, TimeUnit.SECONDS));
        }
        assertTrue(Files.exists(broken));
    }

    @Test void exactManifestIsRequiredEvenIfSameFilenameWasReplaced() throws Exception {
        ExitManifest first = manifest();
        Path file = save(first);
        WorkerExitBundleStore.discardCommitted(file, manifest());
        assertTrue(Files.exists(file));
        WorkerExitBundleStore.discardCommitted(file, first);
        assertFalse(Files.exists(file));
    }

    @Test void historicalCleanupRequiresPositiveNonAbandonedReceipt() throws Exception {
        ExitManifest first = manifest();
        Path file = save(first);
        JsonObject reply = new JsonObject();
        reply.addProperty("accepted", true);
        reply.addProperty("committed", true);
        reply.add("manifest", first.toJson());
        var status = ControlMessage.of(MessageType.EXIT_STATUS, reply);
        WorkerExitBundleStore.acceptStatus(file, first, status);
        assertTrue(Files.exists(file), "旧版本中心无法确认是否放弃事务");
        reply.addProperty("abandoned", true);
        WorkerExitBundleStore.acceptStatus(file, first, status);
        assertTrue(Files.exists(file));
        reply.addProperty("abandoned", false);
        reply.addProperty("committed", false);
        WorkerExitBundleStore.acceptStatus(file, first, status);
        assertTrue(Files.exists(file));
        reply.addProperty("committed", true);
        reply.add("manifest", manifest().toJson());
        WorkerExitBundleStore.acceptStatus(file, first, status);
        assertTrue(Files.exists(file));
        reply.add("manifest", first.toJson());
        WorkerExitBundleStore.acceptStatus(file, first, status);
        assertFalse(Files.exists(file));
    }

    @Test void workerLockProtectsManagedStaging() throws Exception {
        try (var lock = WorkerRuntimeLease.acquire(temp)) {
            assertThrows(java.io.IOException.class, () -> WorkerRuntimeLease.acquire(temp));
        }
        try (var lock = WorkerRuntimeLease.acquire(temp)) {
            assertNotNull(lock);
        }
    }

    @Test void leaseCleansOnlyOwnedAndInactiveArtifacts() throws Exception {
        Path partial = Files.createDirectory(temp.resolve(".runtime-install-1234"));
        Path unknown = Files.createDirectory(temp.resolve(".runtime-install-5678"));
        WorkerInstallationFiles.record(partial, new imsng.player_to_player.env.EnvironmentManifest(Map.of()));
        Files.writeString(partial.resolve("partial.jar"), "incomplete");
        Files.writeString(unknown.resolve("personal"), "untouched");
        UUID session = UUID.randomUUID();
        Path stale = temp.resolve("session-" + session + ".json");
        JsonObject record = new JsonObject();
        record.addProperty("runtimeId", session.toString());
        record.addProperty("token", "test");
        record.addProperty("ipcPort", 12345);
        Files.writeString(stale, record.toString());
        Path invalid = temp.resolve("session-" + UUID.randomUUID() + ".json");
        Files.writeString(invalid, record.toString());
        Path pending = save(manifest());
        try (var lock = WorkerRuntimeLease.acquire(temp)) {
            assertFalse(Files.exists(stale));
            assertFalse(Files.exists(partial));
            assertTrue(Files.exists(invalid));
            assertTrue(Files.exists(unknown.resolve("personal")));
            assertTrue(Files.exists(pending));
        }
    }

    @Test void liveOrphanPidPreventsReuseEvenWhenFileLockIsFree() throws Exception {
        Files.writeString(temp.resolve(".worker.pid"), Long.toString(ProcessHandle.current().pid()));
        assertThrows(java.io.IOException.class, () -> WorkerRuntimeLease.acquire(temp));
    }
}
