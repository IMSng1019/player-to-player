package imsng.player_to_player.group;

import imsng.player_to_player.api.ChunkDataAdapter;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ChunkDataRegistryTest {
    private final ChunkPos pos = new ChunkPos(-7, 1);
    private final ResourceLocation machines = new ResourceLocation("example", "machines");

    private static class Adapter implements ChunkDataAdapter {
        CompoundTag data;
        int version;
        int releases;
        public Optional<CompoundTag> save(ServerLevel level, ChunkPos pos) { return Optional.ofNullable(data); }
        public void load(ServerLevel level, ChunkPos pos, int savedVersion, Optional<CompoundTag> saved) {
            version = savedVersion;
            data = saved.orElse(null);
        }
        public void unload(ServerLevel level, ChunkPos pos) { releases++; data = null; }
    }

    private static CompoundTag energy(int value) {
        var tag = new CompoundTag();
        tag.putInt("energy", value);
        return tag;
    }

    private CompoundTag withData(int version, int amount) {
        var state = new CompoundTag();
        var adapters = new CompoundTag();
        var original = new CompoundTag();
        original.putInt("version", version);
        original.put("data", energy(amount));
        adapters.put(machines.toString(), original);
        state.put("adapters", adapters);
        return state;
    }

    @Test
    void uninstalledAdaptersSurviveIntermediateHostAndNeverLeakAcrossColumns() {
        var passing = new ChunkDataRegistry();
        var source = withData(1, 52);
        passing.load(null, pos, source);
        source.getCompound("adapters").getCompound(machines.toString()).put("data", energy(0));
        var target = new CompoundTag();
        passing.save(null, pos, target);
        assertEquals(withData(1, 52), target);
        target.getCompound("adapters").remove(machines.toString());
        var copy = new CompoundTag();
        passing.save(null, pos, copy);
        assertEquals(withData(1, 52), copy);
        var other = new CompoundTag();
        passing.save(null, new ChunkPos(-7, 2), other);
        assertTrue(other.isEmpty());
        passing.forget(null, pos.toLong());
        passing.save(null, pos, other);
        assertTrue(other.isEmpty());
    }

    @Test
    void versionedDataCanBeUpdatedClearedAndUnloadedExactlyOnce() {
        var registry = new ChunkDataRegistry();
        var adapter = new Adapter();
        registry.add(machines, 2, adapter);
        assertThrows(IllegalArgumentException.class, () -> registry.add(machines, 2, adapter));
        assertThrows(IllegalArgumentException.class, () -> registry.add(new ResourceLocation("test", "bad"), 0, adapter));
        var old = withData(1, 128);
        registry.load(null, pos, old);
        assertEquals(1, adapter.version);
        adapter.data.putInt("energy", 64);
        assertEquals(withData(1, 128), old);
        var current = new CompoundTag();
        registry.save(null, pos, current);
        adapter.data.putInt("energy", 11);
        assertEquals(withData(2, 64), current);
        adapter.data = null;
        var cleared = new CompoundTag();
        registry.save(null, pos, cleared);
        assertTrue(cleared.isEmpty());
        registry.forget(null, pos.toLong());
        registry.forget(null, pos.toLong());
        assertEquals(1, adapter.releases);
        registry.load(null, pos, cleared);
        assertEquals(0, adapter.version);
        assertNull(adapter.data);
    }

    @Test
    void futureSchemasAndOverBudgetPayloadsFailBeforePublishingAnyPartialResult() {
        var registry = new ChunkDataRegistry();
        var current = new Adapter();
        registry.add(machines, 1, current);
        assertThrows(IllegalStateException.class, () -> registry.load(null, pos, withData(2, 100)));
        assertNull(current.data);
        registry.load(null, pos, withData(1, 100));
        current.data.putByteArray("tooBig", new byte[(4 << 20) + 1]);
        var state = new CompoundTag();
        assertThrows(IllegalArgumentException.class, () -> registry.save(null, pos, state));
        assertTrue(state.isEmpty());
    }

    @Test
    void partialLoadReleasesAlreadyInvokedAdaptersInReverseOrder() {
        var registry = new ChunkDataRegistry();
        List<String> operations = new ArrayList<>();
        for (String name : List.of("two", "one")) {
            registry.add(new ResourceLocation("demo", name), 1, new Adapter() {
                @Override public void load(ServerLevel level, ChunkPos pos, int version, Optional<CompoundTag> data) {
                    operations.add(name);
                    if (name.equals("two")) throw new IllegalStateException("failed");
                }
                @Override public void unload(ServerLevel level, ChunkPos pos) { operations.add("-" + name); }
            });
        }
        assertThrows(IllegalStateException.class, () -> registry.load(null, pos, new CompoundTag()));
        assertEquals(List.of("one", "two", "-two", "-one"), operations);
        registry.forget(null, pos.toLong());
        assertEquals(4, operations.size());
    }
}
