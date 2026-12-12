package imsng.player_to_player.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ForcedChunksSavedData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class IdleTicketIndexTest {
    private final ChunkKey key = new ChunkKey("minecraft:overworld", -2, 7);
    private final long packed = ChunkPos.asLong(key.x(), key.z());
    private final UUID owner = UUID.randomUUID();
    private final ForcedChunksSavedData saved = new ForcedChunksSavedData();
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    @TempDir Path root;

    @Test
    void inheritedTerrainRequiresLatestDurableProtoAndCurrentOwner() throws Exception {
        try (var journal = new DurableChunkJournal(root)) {
            var index = index(journal);
            CompoundTag proto = terrain(false, null);
            proto.putString("Status", "minecraft:structure_starts");
            proto.putInt("DataVersion", 3700);
            proto.put("structures", new CompoundTag());
            proto.put("CarvingMasks", new CompoundTag());
            for (String field : List.of("block_entities", "sections", "block_ticks", "fluid_ticks",
                    "entities", "PostProcessing")) proto.put(field, new ListTag());
            append(journal, proto);
            assertFalse(index.refresh());
            tasks.remove().run();
            assertFalse(index.canReleaseTerrain(key), "后台解压完成后仍等主线程发布");
            assertTrue(index.refresh());
            assertTrue(index.canReleaseTerrain(key));
            var request = new JsonObject();
            var offered = new JsonArray();
            offered.add(key.asString());
            offered.add("invalid");
            request.add("reviewInherited", offered);
            assertEquals(1, IdleSimulation.reviewInherited(request, owner, ignored -> owner, index).size());
            assertEquals(0, IdleSimulation.reviewInherited(request, owner, ignored -> UUID.randomUUID(), index).size());
            for (int i = 0; i < 128; i++) offered.add(key.asString());
            assertEquals(0, IdleSimulation.reviewInherited(request, owner, ignored -> owner, index).size());
            var legacy = proto.copy();
            legacy.remove(ChunkState.KEY);
            append(journal, legacy);
            assertFalse(index.canReleaseTerrain(key), "版本一变立刻失效，不能等下一轮解压");
            assertFalse(index.refresh());
            tasks.remove().run();
            assertTrue(index.refresh());
            assertFalse(index.canReleaseTerrain(key), "旧存档没有附属数据，不能沿用前一条证明");
            append(journal, terrain(true, null));
            assertFalse(index.refresh());
            tasks.remove().run();
            assertTrue(index.refresh());
            assertFalse(index.canReleaseTerrain(key));
            assertTrue(index.active().get(key).forced());
        }
    }

    private IdleTicketIndex index(DurableChunkJournal journal) {
        return new IdleTicketIndex(Map.of(key.dimension(), saved), journal, tasks::add);
    }

    private CompoundTag terrain(boolean forced, Integer remaining) {
        var terrain = new CompoundTag();
        terrain.putInt("xPos", key.x());
        terrain.putInt("zPos", key.z());
        var state = new CompoundTag();
        state.putInt("version", 1);
        terrain.put(ChunkState.KEY, state);
        if (!forced && remaining == null) return terrain;
        var tickets = new CompoundTag();
        tickets.putLong("chunk", packed);
        tickets.putBoolean("forced", forced);
        var portals = new ListTag();
        if (remaining != null) {
            var portal = new CompoundTag();
            portal.putLong("key", new BlockPos(key.x() << 4, 64, key.z() << 4).asLong());
            portal.putInt("radius", 3);
            portal.putInt("remaining", remaining);
            portals.add(portal);
        }
        tickets.put("portals", portals);
        state.put("tickets", tickets);
        return terrain;
    }

    private void append(DurableChunkJournal journal, CompoundTag tag) throws IOException {
        var bytes = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, bytes);
        var delta = ChunkDelta.of(key, 1, bytes.toByteArray());
        journal.append(owner, new ChunkDeltaBatch(UUID.randomUUID(), 0, 0, List.of(delta)));
    }

    @Test
    void oldTerrainCannotRemoveVanillaForcedChunksButNewEmptyStateCan() throws Exception {
        saved.getChunks().add(packed);
        try (var journal = new DurableChunkJournal(root)) {
            var index = index(journal);
            assertTrue(index.refresh());
            var initial = index.active();
            assertTrue(initial.get(key).forced());
            assertThrows(UnsupportedOperationException.class, initial::clear);
            var old = terrain(false, null);
            old.remove(ChunkState.KEY);
            append(journal, old);
            assertFalse(index.refresh());
            assertFalse(index.refresh());
            assertEquals(1, tasks.size());
            tasks.remove().run();
            assertTrue(index.refresh());
            assertEquals(initial, index.active());
            assertFalse(saved.isDirty());

            append(journal, terrain(false, null));
            assertFalse(index.refresh());
            tasks.remove().run();
            assertTrue(saved.getChunks().contains(packed), "解压任务不得修改原版存档");
            assertTrue(index.refresh());
            assertTrue(index.active().isEmpty());
            assertTrue(initial.get(key).forced(), "先前给出的快照不能随索引改变");
            assertFalse(saved.getChunks().contains(packed));
            assertTrue(saved.isDirty());
            assertTrue(index.refresh());
            assertTrue(tasks.isEmpty(), "空闲时不得重新排队解压");
        }
    }

    @Test
    void newerWriteKeepsRefreshPendingAndRestartRecoversRemainingPortalTicks() throws Exception {
        try (var journal = new DurableChunkJournal(root)) {
            var index = index(journal);
            append(journal, terrain(true, 31));
            assertFalse(index.refresh());
            tasks.remove().run();
            assertFalse(journal.hasTicketChanges());
            append(journal, terrain(false, 0));
            assertFalse(index.refresh(), "新写入尚未解析，不能按旧清单交回");
            assertTrue(saved.getChunks().contains(packed));
            assertTrue(saved.isDirty());
            tasks.remove().run();
            assertTrue(index.refresh());
            assertFalse(saved.getChunks().contains(packed));
            assertEquals(0, index.active().get(key).portals().get(0).remainingTicks());
        }
        try (var journal = new DurableChunkJournal(root)) {
            var recovered = index(journal);
            assertFalse(recovered.refresh());
            tasks.remove().run();
            assertTrue(recovered.refresh());
            assertFalse(recovered.active().get(key).forced());
            assertEquals(0, recovered.active().get(key).portals().get(0).remainingTicks());
        }
    }

    @Test
    void expiryBeforeFirstLoadOnlyChangesTheOldTicketColumn() throws Exception {
        try (var journal = new DurableChunkJournal(root)) {
            var old = terrain(false, 0);
            old.putLong("LastUpdate", 12345);
            old.getCompound(ChunkState.KEY).putString("other", "保留附属数据");
            append(journal, old);
            var entry = journal.latest(key).orElseThrow();
            assertTrue(IdleSimulation.correctTickets(entry, old.getCompound(ChunkState.KEY)).isEmpty());
            var updated = IdleSimulation.correctTickets(entry, new CompoundTag()).orElseThrow();
            assertFalse(updated.getCompound(ChunkState.KEY).contains("tickets"));
            assertEquals("保留附属数据", updated.getCompound(ChunkState.KEY).getString("other"));
            assertEquals(12345L, updated.getLong("LastUpdate"));
        }
    }

    @Test
    void malformedStateKeepsPreviousForcedDataUntilAValidReplacementArrives() throws Exception {
        saved.getChunks().add(packed);
        try (var journal = new DurableChunkJournal(root)) {
            var index = index(journal);
            var malformed = terrain(false, 23);
            malformed.putInt("xPos", key.x() + 1);
            append(journal, malformed);
            assertFalse(index.refresh());
            tasks.remove().run();
            assertFalse(index.refresh());
            assertTrue(saved.getChunks().contains(packed));
            assertTrue(index.active().get(key).forced());
            assertTrue(tasks.isEmpty());
            append(journal, terrain(false, null));
            assertFalse(index.refresh());
            tasks.remove().run();
            assertTrue(index.refresh());
            assertFalse(saved.getChunks().contains(packed));
            CompletableFuture.runAsync(() -> {
                assertThrows(IllegalStateException.class, index::refresh);
                assertThrows(IllegalStateException.class, index::active);
            }).join();
        }
    }
}
