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
    void malformedAdapterPayloadCannotEnterTheWorldJournal() {
        var chunk = terrain(null, null);
        var adapters = new CompoundTag();
        var envelope = new CompoundTag();
        envelope.putInt("version", 1);
        envelope.put("data", new CompoundTag());
        adapters.put("test:machines", envelope);
        chunk.getCompound(ChunkState.KEY).put("adapters", adapters);
        assertDoesNotThrow(() -> ChunkState.validate(pos, chunk));
        envelope.putInt("version", 0);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, chunk));
        envelope.putInt("version", 1);
        envelope.putString("data", "broken");
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, chunk));
        envelope.put("data", new CompoundTag());
        adapters.put("Bad Prefix", envelope.copy());
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, chunk));
    }

    @Test
    void delayedFullChunkKeepsItsOwnPendingDataWithoutConsumingOrSharingIt() {
        var source = new CompoundTag();
        source.put("block_entities", list(chest(-17, "未加载")));
        source.put("entities", list(entity()));
        int[] calls = {0};
        net.minecraft.world.level.chunk.LevelChunk.PostLoadProcessor original = ignored -> calls[0]++;
        var pending = ChunkState.retainPostLoad(original, source);
        var first = new CompoundTag();
        ChunkState.restorePostLoad(pending, first);
        assertEquals(source, first);
        first.getList("block_entities", 10).getCompound(0).putString("CustomName", "另一个快照");
        first.getList("entities", 10).clear();
        var retry = new CompoundTag();
        ChunkState.restorePostLoad(pending, retry);
        assertEquals(source, retry);
        assertEquals("未加载", retry.getList("block_entities", 10).getCompound(0).getString("CustomName"));
        assertEquals(1, retry.getList("entities", 10).size());
        assertEquals(0, calls[0]);
        pending.run(null);
        assertEquals(1, calls[0]);
        // 同坐标的另一个原版回调、以及 runPostLoad 后的 null 字段都不能取回旧记录。
        var next = new CompoundTag();
        assertSame(original, ChunkState.retainPostLoad(original, next));
        ChunkState.restorePostLoad(original, next);
        ChunkState.restorePostLoad(null, next);
        assertTrue(next.isEmpty());
    }

    @Test
    void deferredMergeKeepsLiveRecordsAndFillsOnlyMissingCoordinatesAndIdentities() {
        var old = entity();
        var moved = old.copy();
        moved.putInt("Age", 25);
        var other = entity();
        var source = new CompoundTag();
        source.put("block_entities", list(chest(-18, "旧"), chest(-17, "相邻")));
        source.put("entities", list(old, other));
        var pending = ChunkState.retainPostLoad(ignored -> fail("保存不应触发实体加载"), source);
        var saved = new CompoundTag();
        saved.put("block_entities", list(chest(-18, "新")));
        saved.put("entities", list(moved));
        ChunkState.restorePostLoad(pending, saved);
        ChunkState.restorePostLoad(pending, saved);
        assertEquals(list(chest(-18, "新"), chest(-17, "相邻")), saved.get("block_entities"));
        assertEquals(list(moved, other), saved.get("entities"));
    }

    @Test
    void missingLightLayerRequiresRelightingWithoutReplacingNewerValues() {
        var terrain = new CompoundTag();
        var low = new CompoundTag();
        low.putByte("Y", (byte) -5);
        low.putByteArray("BlockLight", new byte[2048]);
        var high = new CompoundTag();
        high.putByte("Y", (byte) 19);
        high.putByteArray("SkyLight", new byte[2048]);
        terrain.put("sections", list(low, high));
        terrain.putBoolean("isLightOn", true);
        var pending = ChunkState.retainPostLoad(null, terrain);
        var incomplete = terrain.copy();
        incomplete.getList("sections", 10).getCompound(0).remove("BlockLight");
        ChunkState.restorePostLoad(pending, incomplete);
        assertFalse(incomplete.contains("isLightOn"));
        assertFalse(incomplete.getList("sections", 10).getCompound(0).contains("BlockLight"));
        // 交换顺序后按 Y 比较。已经实际写入的新光照不能被旧值覆盖，也不必重算。
        var complete = terrain.copy();
        var newer = high.copy();
        newer.getByteArray("SkyLight")[0] = 7;
        complete.put("sections", list(newer, low.copy()));
        ChunkState.restorePostLoad(pending, complete);
        assertTrue(complete.getBoolean("isLightOn"));
        assertEquals(7, complete.getList("sections", 10).getCompound(0).getByteArray("SkyLight")[0]);
        assertDoesNotThrow(() -> pending.run(null));
    }

    private static CompoundTag chest(int x, String name) {
        var tag = new CompoundTag();
        tag.putInt("x", x);
        tag.putInt("y", 70);
        tag.putInt("z", 25);
        tag.putString("id", "minecraft:chest");
        tag.putString("CustomName", name);
        return tag;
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
    void sleepingMountCannotDuplicatePassengerNowLivingIndependently() {
        var child = entity();
        var other = entity();
        var mount = entity();
        mount.put("Passengers", list(child, other));
        var sleeping = ChunkState.mergeEntities(pos, list(mount), null);
        var merged = ChunkState.mergeEntities(pos, list(child.copy()), sleeping);
        var retained = merged.getList("Entities", 10).getCompound(1);
        assertEquals(list(other), retained.get("Passengers"));
        assertEquals(2, mount.getList("Passengers", 10).size(), "不能改写已提交的快照");
    }

    @Test
    void newestSleepingColumnWinsRegardlessOfArrivalOrderAndForgetCannotReviveGhost() {
        var sheep = entity();
        var next = new ChunkPos(-3, 1);
        var moved = sheep.copy();
        moved.getList("Pos", 6).set(0, net.minecraft.nbt.DoubleTag.valueOf(-34.0));
        var older = ChunkState.mergeEntities(pos, list(sheep), null);
        var newer = ChunkState.mergeEntities(next, list(moved), null);
        for (boolean newestFirst : new boolean[]{true, false}) {
            var index = new EntityColumnIndex();
            if (newestFirst) index.put(next.toLong(), newer, 55, id -> false);
            index.put(pos.toLong(), older, 50, id -> false);
            if (!newestFirst) index.put(next.toLong(), newer, 55, id -> false);
            assertNull(index.read(pos.toLong(), id -> false));
            assertEquals(newer, index.read(next.toLong(), id -> false));
            assertFalse(index.accepts(pos.toLong(), sheep.getUUID("UUID")));
            index.remove(next.toLong());
            assertNull(index.read(pos.toLong(), id -> false));
            assertEquals(1, older.getList("Entities", 10).size());
        }
    }

    @Test
    void liveIdentityBeatsSleepingCopyAndARealReturnCanUseSameColumn() {
        var index = new EntityColumnIndex();
        var sleeping = ChunkState.mergeEntities(pos, list(entity()), null);
        index.put(pos.toLong(), sleeping, 58, id -> true);
        assertNull(index.read(pos.toLong(), id -> false));
        index.put(pos.toLong(), sleeping, 60, id -> false);
        assertEquals(sleeping, index.read(pos.toLong(), id -> false));
        index.put(pos.toLong(), null, 61, id -> false);
        assertTrue(index.containsKey(pos.toLong()));
        assertNull(index.read(pos.toLong(), id -> false));
    }

    @Test
    void duplicateVehicleCannotOrphanItsOnlySleepingPassengerAcrossBorder() {
        var vehicle = entity();
        var old = vehicle.copy();
        var rider = entity();
        rider.getList("Pos", 6).set(0, net.minecraft.nbt.DoubleTag.valueOf(-15.9));
        old.put("Passengers", list(rider));
        var sleeping = ChunkState.mergeEntities(pos, list(old), null);
        var merged = ChunkState.mergeEntities(pos, list(vehicle), sleeping);
        assertEquals(2, merged.getList("Entities", 10).size());
        assertEquals(rider.getUUID("UUID"), merged.getList("Entities", 10).getCompound(1).getUUID("UUID"));
        assertDoesNotThrow(() -> ChunkState.validate(pos, terrain(merged, null)));
        assertEquals(-15.9, rider.getList("Pos", 6).getDouble(0));
    }

    @Test
    void missingLegacyUuidMayBeAssignedByVanillaButExpiredColumnsCannotPublish() {
        var legacy = entity();
        legacy.remove("UUID");
        var index = new EntityColumnIndex();
        index.put(pos.toLong(), ChunkState.mergeEntities(pos, list(legacy), null), 55, id -> false);
        UUID generated = UUID.randomUUID();
        assertTrue(index.accepts(pos.toLong(), generated));
        index.remove(pos.toLong());
        assertFalse(index.accepts(pos.toLong(), generated));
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
    void entityClocksAndPortalContactBelongToTheSerializedMachine() {
        var cart = entity();
        var item = entity();
        item.putString("id", "minecraft:item");
        var data = terrain(ChunkState.mergeEntities(pos, list(cart, item), null), null);
        var timing = new CompoundTag();
        timing.putUUID("origin", UUID.randomUUID());
        timing.putLong("tick", 35);
        // 旧 v15 只接受带原版时序表的 live 标记。纯机器实体列使用独立的可选标记。
        timing.putBoolean("extraLive", true);
        var first = new CompoundTag();
        first.putUUID("uuid", cart.getUUID("UUID"));
        first.putInt("rank", 21);
        first.putInt("ticks", 39);
        var second = first.copy();
        second.putUUID("uuid", item.getUUID("UUID"));
        second.putInt("rank", 20);
        second.putLong("portal", new BlockPos(-17, 64, 31).asLong());
        second.putInt("wait", 0);
        second.putByte("groundPhase", (byte) 3);
        timing.put("actors", list(first, second));
        data.getCompound(ChunkState.KEY).put("timing", timing);
        assertDoesNotThrow(() -> ChunkState.validate(pos, data));
        timing.putBoolean("live", true);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        timing.remove("live");
        second.putByte("groundPhase", (byte) 4);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.putInt("groundPhase", 0);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.remove("groundPhase");
        assertDoesNotThrow(() -> ChunkState.validate(pos, data));
        second.putBoolean("heldExit", true);
        assertDoesNotThrow(() -> ChunkState.validate(pos, data));
        second.putByte("heldExit", (byte) 2);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.putBoolean("heldExit", true);
        second.remove("portal");
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.putLong("portal", new BlockPos(-17, 64, 31).asLong());
        second.remove("heldExit");
        second.putLong("endDoor", BlockPos.ZERO.asLong());
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.remove("endDoor");
        second.putLong("portal", BlockPos.ZERO.asLong());
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.putLong("portal", new BlockPos(-17, 64, 31).asLong());
        second.putInt("wait", -1);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.putInt("wait", 0);
        first.putInt("rank", 20);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        first.putInt("rank", 21);
        first.putUUID("uuid", UUID.randomUUID());
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        first.putUUID("uuid", item.getUUID("UUID"));
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        first.putUUID("uuid", cart.getUUID("UUID"));
        second.remove("ticks");
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
        second.putInt("ticks", 39);
        timing.remove("extraLive");
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, data));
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
