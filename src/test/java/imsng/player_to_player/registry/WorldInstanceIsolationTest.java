package imsng.player_to_player.registry;

import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.env.EnvironmentPathPolicy;
import imsng.player_to_player.world.WorldIdentity;
import imsng.player_to_player.world.WorldIdentityMarker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 直接在临时存档运行真实的 UUID 持久化与目录隔离，不需要启动原版游戏。 */
class WorldInstanceIsolationTest {
    @TempDir Path root;

    @Test
    void sameSeedReplacementIsolatesAllStateAndKeepsItsOwnDatabaseTable() throws IOException {
        P2PPaths paths = new P2PPaths(root);
        Path world = root.resolve("world");
        WorldIdentityMarker original = WorldIdentityMarker.bind(paths, world, "world", 42);
        List<Path> states = List.of(paths.durableChunkJournalDir(), paths.registryDir(),
                paths.exitTransactionsDir(), paths.exitPayloadsDir(), paths.metadataDir());
        for (Path state : states) Files.writeString(Files.createDirectories(state).resolve("proof"), "old");
        WorldIdentityMarker same = WorldIdentityMarker.bind(paths, world, "renamed", 42);
        assertEquals(original.instanceId, same.instanceId);
        assertEquals(original.registryNamespace, same.registryNamespace);
        for (Path state : states) assertTrue(Files.exists(state.resolve("proof")));

        Files.move(world, root.resolve("backup"));
        WorldIdentityMarker next = WorldIdentityMarker.bind(paths, world, "world", 42);
        assertNotEquals(original.instanceId, next.instanceId);
        assertNotEquals(MysqlRegistryStore.tableName(original.registryNamespace),
                MysqlRegistryStore.tableName(next.registryNamespace));
        assertTrue(MysqlRegistryStore.tableName(next.registryNamespace).matches("p2p_chunk_claims_[0-9a-f]{32}"));
        for (Path state : states) {
            assertFalse(Files.exists(state));
            try (var entries = Files.list(paths.root())) {
                Path old = entries.filter(p -> p.getFileName().toString().startsWith(state.getFileName() + ".stale-"))
                        .findFirst().orElseThrow();
                assertEquals("old", Files.readString(old.resolve("proof")));
            }
        }
        assertEquals(next.registryNamespace,
                WorldIdentityMarker.bind(paths, world, "world", 42).registryNamespace);
    }

    @Test
    void legacyUpgradeKeepsClaimsAndDatabaseUntilWorldChanges() throws IOException {
        P2PPaths paths = new P2PPaths(root);
        Path world = root.resolve("world");
        WorldIdentityMarker legacy = new WorldIdentityMarker();
        legacy.formatVersion = WorldIdentity.FORMAT_VERSION;
        legacy.hasWorldSeed = true;
        legacy.worldSeed = 42;
        legacy.identityHash = "a".repeat(64);
        legacy.save(paths.worldIdentityMarker());
        Files.createDirectories(paths.registryDir());
        Files.writeString(paths.registryMutationJournal(), "preserved");
        WorldIdentityMarker upgraded = WorldIdentityMarker.bind(paths, world, "world", 42);
        assertNotNull(upgraded.instanceId);
        assertEquals("p2p_chunk_claims", MysqlRegistryStore.tableName(upgraded.registryNamespace));
        assertEquals("preserved", Files.readString(paths.registryMutationJournal()));
        assertNotNull(WorldIdentityMarker.bind(paths, world, "world", 43).registryNamespace);
        assertFalse(Files.exists(paths.registryMutationJournal()));
    }

    @Test
    void unreadableOrUnmovableStateCannotAdvanceGlobalIdentity() throws IOException {
        P2PPaths paths = new P2PPaths(root);
        Path world = root.resolve("world");
        WorldIdentityMarker original = WorldIdentityMarker.bind(paths, world, "world", 42);
        Files.writeString(paths.metadataDir(), "invalid");
        assertThrows(IOException.class, () -> WorldIdentityMarker.bind(paths, root.resolve("next"), "world", 42));
        assertEquals(original.instanceId, WorldIdentityMarker.read(paths.worldIdentityMarker()).instanceId);
        Files.delete(paths.metadataDir());
        Files.writeString(world.resolve(WorldIdentityMarker.INSTANCE_FILE), "not-a-uuid");
        assertThrows(IOException.class, () -> WorldIdentityMarker.bind(paths, world, "world", 42));
        Files.createDirectory(paths.worldIdentityMarker().resolveSibling("world-identity.json.tmp"));
        assertThrows(IOException.class, () -> WorldIdentityMarker.bind(paths, root.resolve("next"), "world", 42));
        assertEquals(original.instanceId, WorldIdentityMarker.read(paths.worldIdentityMarker()).instanceId);
    }

    @Test
    void instanceFileStaysOutOfEnvironmentEvenInCustomWorldPaths() {
        var policy = EnvironmentPathPolicy.create(EnvironmentPathPolicy.worldMetadataExclusions("saves/local"));
        assertFalse(policy.includes("world/" + WorldIdentityMarker.INSTANCE_FILE));
        assertFalse(policy.includes("saves/local/" + WorldIdentityMarker.INSTANCE_FILE));
        assertFalse(policy.includes("saves/local/dimensions/example/moon/region/r.0.0.mca"));
    }
}
