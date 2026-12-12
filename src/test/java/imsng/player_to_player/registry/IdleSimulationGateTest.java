package imsng.player_to_player.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class IdleSimulationGateTest {
    private final UUID group = UUID.randomUUID();
    private final ChunkKey key = new ChunkKey("minecraft:overworld", 0, 0);
    private final List<SplitRegion> split = List.of(new SplitRegion(key.dimension(), -1, 1, -1, 1));

    @Test
    void claimDuringSimulationOnlyRetriesUntilPhysicalServerReleasesWorld(@TempDir Path root) {
        var journal = new RegistryMutationJournal(root.resolve("registry.jsonl"));
        var registry = new ChunkRegistry(null, null, journal);
        assertTrue(registry.beginIdleSimulation());
        assertFalse(registry.beginIdleSimulation());
        assertFalse(registry.tryClaim(key, group, () -> false).granted());
        assertFalse(registry.idleRequestedStop(), "已失效的旧主请求不能中断正常模拟");

        var denied = registry.tryClaim(key, group);
        assertTrue(registry.idleRequestedStop());
        assertTrue(denied.retryOnly());
        var response = RegistryHandlers.claimResponse(denied);
        assertFalse(response.get("granted").getAsBoolean());
        assertFalse(response.has("blockingGroup"), "中心没有可供预连接的玩家组");
        assertFalse(response.has("blockingChunk"));
        assertFalse(response.has("hasServerData"));
        assertFalse(registry.beginIdleSimulation(), "重复启动不能清除已收到的停止请求");
        assertTrue(registry.idleRequestedStop());
        assertTrue(registry.tryClaim(key, group).retryOnly(), "正在刷盘时仍不能接管");
        assertNull(registry.ownerOf(key));
        assertFalse(journal.hasEntries());

        registry.endIdleSimulation();
        assertFalse(registry.idleRequestedStop());
        assertTrue(registry.tryClaim(key, group).granted());
        assertTrue(journal.hasEntries());
        assertFalse(registry.beginIdleSimulation());
        var blocked = RegistryHandlers.claimResponse(registry.tryClaim(key, UUID.randomUUID()));
        assertEquals(group.toString(), blocked.get("blockingGroup").getAsString());
        assertEquals(key.asString(), blocked.get("blockingChunk").getAsString());
    }

    @Test
    void emptyExitAndSplitReservationsStillExcludeIdleSimulation() {
        var registry = new ChunkRegistry(null, null);
        assertTrue(registry.freezeForExit(group).isEmpty());
        assertFalse(registry.beginIdleSimulation());
        registry.cancelExitProtection(group);
        registry.restoreExitProtection(group, Set.of());
        assertFalse(registry.beginIdleSimulation());
        registry.completeExitDurably(group, Set.of());
        UUID splitId = UUID.randomUUID();
        assertTrue(registry.reserveSplit(splitId, group, split));
        assertFalse(registry.beginIdleSimulation());
        assertTrue(registry.cancelSplit(splitId, group));
        assertTrue(registry.beginIdleSimulation());
        assertFalse(registry.reserveSplit(splitId, group, split));
        assertTrue(registry.idleRequestedStop());
        assertThrows(IllegalStateException.class,
                () -> registry.freezeOrRecoverForExit(group, Set.of(key), false));
        assertThrows(IllegalStateException.class, () -> registry.restoreExitProtection(group, Set.of(key)));
        assertFalse(registry.isExitFrozen(group));
        assertNull(registry.ownerOf(key));
        registry.endIdleSimulation();
        assertTrue(registry.reserveSplit(splitId, group, split));
    }

    @Test
    void idleWritesPermanentlyInvalidateOnlyTheAffectedDisconnectManifests(@TempDir Path root) {
        var wal = root.resolve("claims.jsonl");
        var store = new JsonRegistryStore(root);
        var registry = new ChunkRegistry(store, null, new RegistryMutationJournal(wal));
        var untouched = new ChunkKey(key.dimension(), 20, 20);
        var other = UUID.randomUUID();
        assertTrue(registry.tryClaim(key, group).granted());
        assertTrue(registry.tryClaim(untouched, other).granted());
        assertEquals(1, registry.releaseAllDurably(group));
        assertEquals(1, registry.releaseAllDurably(other));
        assertThrows(IllegalStateException.class, () -> registry.invalidateIdleClaims(Set.of(key)));

        assertTrue(registry.beginIdleSimulation());
        assertThrows(IllegalStateException.class,
                () -> registry.freezeOrRecoverForExit(group, Set.of(key), true));
        assertTrue(registry.idleRequestedStop());
        registry.invalidateIdleClaims(Set.of(key));
        registry.invalidateIdleClaims(Set.of(key));
        registry.endIdleSimulation();
        assertThrows(IllegalStateException.class,
                () -> registry.freezeOrRecoverForExit(group, Set.of(key), true));

        var recovered = new ChunkRegistry(store, null, new RegistryMutationJournal(wal));
        recovered.load();
        assertThrows(IllegalStateException.class,
                () -> recovered.freezeOrRecoverForExit(group, Set.of(key), true));
        assertEquals(Set.of(untouched), recovered.freezeOrRecoverForExit(other, Set.of(untouched), true));
        assertFalse(recovered.beginIdleSimulation(), "孤儿组恢复预约期间不能接管");
    }

    @Test
    void failedInvalidationDoesNotForgetCredentialOrReleaseGate(@TempDir Path root) throws Exception {
        var wal = root.resolve("claims.jsonl");
        var registry = new ChunkRegistry(null, null, new RegistryMutationJournal(wal));
        registry.tryClaim(key, group);
        registry.releaseAllDurably(group);
        assertTrue(registry.beginIdleSimulation());
        // 在独立测试目录中用同名文件夹模拟 WAL 暂时不可写。
        var saved = Files.move(wal, root.resolve("saved.jsonl"));
        Files.createDirectory(wal);
        assertThrows(IllegalStateException.class, () -> registry.invalidateIdleClaims(Set.of(key)));
        assertThrows(IllegalStateException.class, () -> registry.invalidateIdleClaims(Set.of(key)),
                "写盘失败后内存中也必须保留凭证");
        assertTrue(registry.tryClaim(key, UUID.randomUUID()).retryOnly());
        Files.delete(wal);
        Files.move(saved, wal);
        registry.invalidateIdleClaims(Set.of(key));
        registry.endIdleSimulation();
        assertThrows(IllegalStateException.class,
                () -> registry.freezeOrRecoverForExit(group, Set.of(key), true));
    }

    @Test
    void concurrentClaimAndIdleStartHaveExactlyOneWinner() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 64; i++) {
                var registry = new ChunkRegistry(null, null);
                var start = new CyclicBarrier(2);
                var simulation = executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return registry.beginIdleSimulation();
                });
                var claim = executor.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return registry.tryClaim(key, group);
                });
                boolean running = simulation.get(5, TimeUnit.SECONDS);
                var result = claim.get(5, TimeUnit.SECONDS);
                assertNotEquals(running, result.granted());
                assertEquals(running, result.retryOnly());
                assertEquals(running, registry.idleRequestedStop());
                assertEquals(running ? null : group, registry.ownerOf(key));
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
