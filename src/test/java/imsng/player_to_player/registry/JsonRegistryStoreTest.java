package imsng.player_to_player.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 自定义维度可以有多级路径。文件系统名称只用于定位快照，不能代替完整区块键。 */
class JsonRegistryStoreTest {
    @TempDir Path root;

    @Test
    void dimensionsSharingAnEscapedFileNameRemainIndependentAfterCheckpoint() {
        var registry = open();
        var forest = new ChunkKey("test:deep/forest", -32, 31);
        var plains = new ChunkKey("test:deep_forest", -32, 31);
        var caves = new ChunkKey("test_deep:forest", -32, 31);
        var claims = Map.of(forest, UUID.randomUUID(), plains, UUID.randomUUID(), caves, UUID.randomUUID());
        claims.forEach((key, owner) -> assertTrue(registry.tryClaim(key, owner).granted()));
        registry.shutdown();
        var reloaded = open();
        reloaded.load();
        assertEquals(3, reloaded.size());
        claims.forEach((key, owner) -> assertEquals(owner, reloaded.ownerOf(key)));
        assertTrue(reloaded.release(forest, claims.get(forest)));
        reloaded.shutdown();
        var last = open();
        last.load();
        assertNull(last.ownerOf(forest));
        assertEquals(claims.get(plains), last.ownerOf(plains));
        assertEquals(claims.get(caves), last.ownerOf(caves));
    }

    @Test
    void longestLegalDimensionCanBeSavedAndRemovedWithoutChangingVanillaFileNames() {
        var first = new ChunkKey("test:" + "a".repeat(251), 0, 0);
        var second = new ChunkKey("test:" + "a".repeat(250) + "b", 0, 0);
        var vanilla = new ChunkKey("minecraft:overworld", 0, 0);
        var owner = UUID.randomUUID();
        var state = Map.of(first, owner, second, owner, vanilla, owner);
        var store = new JsonRegistryStore(root);
        assertTrue(first.hasEncodableDimension());
        store.save(state);
        assertEquals(state, store.load());
        assertTrue(Files.isRegularFile(root.resolve("minecraft_overworld.json")));
        store.save(Map.of(vanilla, owner));
        assertEquals(Map.of(vanilla, owner), store.load());
    }

    private ChunkRegistry open() {
        return new ChunkRegistry(new JsonRegistryStore(root.resolve("registry")), null,
                new RegistryMutationJournal(root.resolve("claims.jsonl")));
    }
}
