package imsng.player_to_player.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class ClaimBatchTest {
    @TempDir Path root;
    private final UUID group = UUID.randomUUID();
    private final UUID rival = UUID.randomUUID();
    private static final BooleanSupplier CURRENT = () -> true;

    private static ChunkKey key(int x) {
        return new ChunkKey("minecraft:overworld", x, 0);
    }

    @Test
    void eachCoordinateKeepsItsOwnBarrierAndOnlyNewGrantsReachWal() throws Exception {
        Path file = root.resolve("wal");
        var registry = new ChunkRegistry(null, null, new RegistryMutationJournal(file));
        assertTrue(registry.tryClaim(key(0), rival).granted());
        assertTrue(registry.tryClaim(key(2), group).granted());
        var old = registry.claimAuthority(key(2), group);
        assertTrue(registry.reserveSplit(UUID.randomUUID(), rival,
                List.of(new SplitRegion(key(5).dimension(), 5, 5, 0, 0))));
        Map<ChunkKey, BooleanSupplier> requests = Map.of(
                key(1), CURRENT, key(2), CURRENT, key(3), () -> false, key(4), CURRENT,
                key(7), CURRENT, key(8), CURRENT);
        var results = registry.tryClaimBatch(group, requests);
        assertTrue(results.get(key(1)).mergeable());
        assertFalse(results.get(key(3)).granted());
        assertFalse(results.get(key(4)).granted());
        assertFalse(results.get(key(4)).mergeable());
        assertTrue(old.getAsBoolean());
        assertTrue(results.get(key(2)).granted());
        assertTrue(results.get(key(7)).granted());
        assertTrue(results.get(key(8)).granted());
        assertEquals(4, Files.readAllLines(file).size());
        assertEquals(Map.of(key(0), rival, key(2), group, key(7), group, key(8), group),
                new RegistryMutationJournal(file).replay(Map.of()));
        registry.freezeForDisconnect(group);
        assertTrue(registry.tryClaimBatch(group, requests).values().stream().noneMatch(ChunkRegistry.ClaimResult::granted));
    }

    @Test
    void allWritesPrecedeTerrainProbesAndReplayInOriginalFormat() throws Exception {
        Path file = root.resolve("batch");
        Path individual = root.resolve("single");
        var journal = new RegistryMutationJournal(file);
        var control = new RegistryMutationJournal(individual);
        Map<ChunkKey, BooleanSupplier> requests = new LinkedHashMap<>();
        for (int i = 0; i < 32; ++i) {
            requests.put(key(i), CURRENT);
            control.appendPut(key(i), group);
        }
        // 首次查询地形时所有新占用都已落盘，独立读取者应看到完整批次。
        var checked = new java.util.concurrent.atomic.AtomicBoolean();
        var probe = new RegionFileProbe(root, key -> {
            if (!checked.getAndSet(true)) {
                assertEquals(requests.keySet(), new RegistryMutationJournal(file).replay(Map.of()).keySet());
            }
            return true;
        });
        var registry = new ChunkRegistry(null, probe, journal);
        var results = registry.tryClaimBatch(group, requests);
        assertTrue(checked.get());
        assertTrue(results.values().stream().allMatch(ChunkRegistry.ClaimResult::hasServerData));
        assertEquals(-1L, Files.mismatch(individual, file));
    }

    @Test
    void delayedBatchCannotOverwriteAnyClaimGrantedAfterIngress() {
        var registry = new ChunkRegistry(null, null, new RegistryMutationJournal(root.resolve("wal")));
        assertTrue(registry.tryClaim(key(1), group).granted());
        assertTrue(registry.tryClaim(key(2), group).granted());
        var before = registry.uploadAuthority(group);
        assertTrue(registry.tryClaim(key(2), group).granted());
        assertTrue(registry.release(key(1), group));
        assertTrue(registry.tryClaim(key(1), group).granted());
        assertTrue(registry.tryClaim(key(3), group).granted());
        assertFalse(before.test(key(1)), "同组重领必须撤销排队批次的写权");
        assertTrue(before.test(key(2)), "同组重试不改变授权");
        assertFalse(before.test(key(3)), "排队期间首次授权也不能接受旧帧");
        assertEquals(1, registry.migrate(List.of(key(2)), group, rival));
        assertEquals(1, registry.migrate(List.of(key(2)), rival, group));
        assertFalse(before.test(key(2)));
    }

    @Test
    void invalidLastFrameCannotPublishEarlierGrants() {
        Path file = root.resolve("wal");
        var registry = new ChunkRegistry(null, null, new RegistryMutationJournal(file, 512));
        Map<ChunkKey, BooleanSupplier> requests = new LinkedHashMap<>();
        requests.put(key(0), CURRENT);
        requests.put(new ChunkKey("dimension".repeat(100), 0, 0), CURRENT);
        assertThrows(IllegalStateException.class, () -> registry.tryClaimBatch(group, requests));
        assertFalse(Files.exists(file));
        assertNull(registry.ownerOf(key(0)));
    }

    @Test
    void batchReadsSparseNegativeAndDamagedRegionsAndRechecksJournal() throws Exception {
        var region = Files.createDirectories(root.resolve("region"));
        byte[] bytes = new byte[8192];
        ByteBuffer.wrap(bytes).putInt(31 * 4, 513);
        var file = Files.write(region.resolve("r.-1.0.mca"), bytes);
        Files.write(region.resolve("r.0.0.mca"), new byte[10]);
        var journal = new java.util.concurrent.atomic.AtomicInteger();
        var probe = new RegionFileProbe(root, k -> k.equals(key(32)) && journal.incrementAndGet() == 2);
        var keys = List.of(key(-1), key(-2), key(0), key(32), key(33));
        assertEquals(Set.of(key(-1), key(0), key(32)), probe.withServerData(keys));
        Files.write(file, new byte[8192]);
        assertEquals(Set.of(key(0)), probe.withServerData(keys), "不能跨批复用旧位置表");
    }
}
