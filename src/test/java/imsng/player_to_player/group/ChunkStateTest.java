package imsng.player_to_player.group;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ChunkStateTest {
    private final ChunkPos pos = new ChunkPos(-2, 1);

    @BeforeAll
    static void initialize() {
        SharedConstants.tryDetectVersion();
    }

    @Test
    void pendingLoadIncludesLivePassengersOnlyOnceAndRetainsSleepingEntities() {
        var child = entity();
        var mount = entity();
        mount.put("Passengers", list(child));
        var other = entity();
        var sleeping = ChunkState.mergeEntities(pos, list(child.copy(), other), null);
        var column = ChunkState.mergeEntities(pos, list(mount), sleeping);
        assertEquals(list(mount, other), column.get("Entities"));
        assertArrayEquals(new int[]{-2, 1}, column.getIntArray("Position"));
        assertEquals(2, sleeping.getList("Entities", 10).size());
        assertDoesNotThrow(() -> ChunkState.validate(pos, terrain(column, null)));
    }

    @Test
    void oldTerrainAndAnExplicitlyClearedColumnRemainDistinct() {
        var legacy = new CompoundTag();
        assertDoesNotThrow(() -> ChunkState.validate(pos, legacy));
        var cleared = terrain(null, null);
        assertFalse(legacy.contains(ChunkState.KEY));
        assertTrue(cleared.contains(ChunkState.KEY));
        assertNull(ChunkState.mergeEntities(pos, new ListTag(), null));
        assertDoesNotThrow(() -> ChunkState.validate(pos, cleared));
        cleared.getCompound(ChunkState.KEY).putInt("version", 99);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, cleared));
    }

    @Test
    void duplicatedEntitiesAndColumnsFromAnotherChunkCannotReplaceExistingState() {
        var entity = entity();
        var column = ChunkState.mergeEntities(pos, list(entity, entity.copy()), null);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain(column, null)));
        column.put("Entities", list(entity));
        entity.getList("Pos", 6).set(0, net.minecraft.nbt.DoubleTag.valueOf(-16.0));
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain(column, null)));
        entity.getList("Pos", 6).set(0, net.minecraft.nbt.DoubleTag.valueOf(-16.5));
        column.putIntArray("Position", new int[]{-1, 1});
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain(column, null)));
    }

    @Test
    void poiAndBlockEventsAreBoundToTheSignedChunkCoordinates() {
        var record = new CompoundTag();
        record.putIntArray("pos", new int[]{-17, -1, 16});
        var section = new CompoundTag();
        section.put("Records", list(record));
        var sections = new CompoundTag();
        sections.put("-1", section);
        var poi = new CompoundTag();
        poi.put("Sections", sections);
        var tag = terrain(null, poi);
        var event = new CompoundTag();
        event.putLong("pos", new BlockPos(-32, 80, 31).asLong());
        event.putString("block", "minecraft:piston");
        event.putInt("a", 0);
        event.putInt("b", 1);
        tag.getCompound(ChunkState.KEY).put("events", list(event));
        assertDoesNotThrow(() -> ChunkState.validate(pos, tag));
        record.putIntArray("pos", new int[]{-16, -1, 16});
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, tag));
        record.putIntArray("pos", new int[]{-17, -1, 16});
        event.putLong("pos", new BlockPos(-33, 80, 31).asLong());
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, tag));
    }

    private static CompoundTag terrain(CompoundTag entities, CompoundTag poi) {
        var tag = new CompoundTag();
        tag.put(ChunkState.KEY, ChunkState.columns(entities, poi));
        return tag;
    }

    private static CompoundTag entity() {
        var tag = new CompoundTag();
        tag.putUUID("UUID", UUID.randomUUID());
        tag.putString("id", "minecraft:minecart");
        ListTag xyz = new ListTag();
        for (double point : new double[]{-16.5, 64, 31.5}) xyz.add(net.minecraft.nbt.DoubleTag.valueOf(point));
        tag.put("Pos", xyz);
        return tag;
    }

    private static ListTag list(CompoundTag... tags) {
        ListTag result = new ListTag();
        for (var tag : tags) result.add(tag);
        return result;
    }
}
