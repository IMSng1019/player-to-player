package imsng.player_to_player.registry;

import imsng.player_to_player.server.GroupTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 只依赖磁盘上的注册表与日志重启，不保留任何旧进程中的会话或组表。 */
class MergeDecisionRecoveryTest {
    @TempDir Path root;
    private final UUID source = UUID.randomUUID();
    private final UUID target = UUID.randomUUID();
    private final ChunkKey key = new ChunkKey("minecraft:overworld", -2, 12);
    private final MergeDecision plan = MergeDecision.pending(UUID.randomUUID(), source, target);
    private final MergeDecision committed = plan.commit("b".repeat(64));

    private Path wal() { return root.resolve("changes.jsonl"); }

    private ChunkRegistry restart() {
        var registry = new ChunkRegistry(new JsonRegistryStore(root), null, new RegistryMutationJournal(wal()));
        registry.load();
        return registry;
    }

    private ChunkRegistry prepare() {
        ChunkRegistry registry = restart();
        assertTrue(registry.tryClaim(key, source).granted());
        registry.beginMerge(plan);
        return registry;
    }

    private void commit(ChunkRegistry registry) {
        GroupTable groups = new GroupTable();
        groups.createGroup(source);
        groups.createGroup(target);
        assertNotNull(registry.finishMerge(committed, groups, Set.of(source), unused -> false,
                (members, keys) -> assertTrue(keys.contains(key))));
    }

    @Test
    void preparationWithoutCommitIsAbortedIncludingAfterCheckpoint() {
        ChunkRegistry registry = prepare();
        registry.persist();
        ChunkRegistry recovered = restart();
        assertEquals(source, recovered.ownerOf(key));
        assertEquals(plan.abort(), recovered.mergeDecision(plan.mergeId()));
        assertThrows(IllegalStateException.class, () -> recovered.beginMerge(plan));
        assertEquals(plan.abort(), restart().mergeDecision(plan.mergeId()));
    }

    @Test
    void committedOwnershipAndDecisionSurviveWalAndSnapshotRecovery() {
        commit(prepare());
        ChunkRegistry recovered = restart();
        assertEquals(target, recovered.ownerOf(key));
        assertEquals(committed, recovered.mergeDecision(plan.mergeId()));
        recovered.abortMerge(plan.mergeId());
        recovered.persist();
        recovered = restart();
        assertEquals(committed, recovered.mergeDecision(plan.mergeId()));
        assertEquals(target, recovered.ownerOf(key));
        assertEquals(1, recovered.releaseOrphanedClaimsAtStartup());
        ChunkRegistry fresh = restart();
        assertNull(fresh.ownerOf(key));
        assertEquals(committed, fresh.mergeDecision(plan.mergeId()));
    }

    @Test
    void duplicateDecisionCannotStealALaterSourceClaim() {
        ChunkRegistry registry = prepare();
        commit(registry);
        assertTrue(registry.release(key, target));
        assertTrue(registry.tryClaim(key, source).granted());
        new RegistryMutationJournal(wal()).appendMerge(committed);
        assertEquals(source, restart().ownerOf(key));
        new RegistryMutationJournal(wal()).appendMerge(plan.abort());
        assertThrows(IllegalStateException.class, this::restart);
    }

    @Test
    void truncatedCommitLosesNeitherSourceClaimNorDecisionConsistency() throws IOException {
        commit(prepare());
        byte[] complete = Files.readAllBytes(wal());
        Files.write(wal(), java.util.Arrays.copyOf(complete, complete.length - 12),
                StandardOpenOption.TRUNCATE_EXISTING);
        ChunkRegistry recovered = restart();
        assertEquals(plan.abort(), recovered.mergeDecision(plan.mergeId()));
        assertEquals(source, recovered.ownerOf(key));
    }
}
