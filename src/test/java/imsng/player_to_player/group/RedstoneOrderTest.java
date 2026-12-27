package imsng.player_to_player.group;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RedstoneOrderTest {
    private final ChunkPos pos = new ChunkPos(0, 0);
    private final BlockPos one = new BlockPos(15, 80, 4);
    private final BlockPos two = new BlockPos(12, 80, 4);
    private final UUID a = UUID.randomUUID();

    private CompoundTag task(BlockPos p, String id) {
        CompoundTag item = new CompoundTag();
        item.putString("i", id);
        item.putInt("x", p.getX());
        item.putInt("y", p.getY());
        item.putInt("z", p.getZ());
        item.putInt("t", 12);
        item.putInt("p", 0);
        return item;
    }

    @Test void orderIsBoundToPositionAndTypeInsteadOfHeapIterationOrder() {
        var ticks = new LevelChunkTicks<String>();
        ticks.schedule(new ScheduledTick<>("stone", one, 150L, TickPriority.NORMAL, 441L));
        ticks.schedule(new ScheduledTick<>("water", two, 150L, TickPriority.NORMAL, 140L));
        var list = new ListTag();
        list.add(task(one, "stone"));
        list.add(task(two, "water"));
        var orders = RedstoneOrder.orders(list, ticks, s -> s);
        assertArrayEquals(new long[]{441, 140}, orders);
        var indexed = RedstoneOrder.index(pos, list, orders);
        assertEquals(441, indexed.get(new RedstoneOrder.Key(one, "stone")));
        assertNull(indexed.get(new RedstoneOrder.Key(one, "water")));
        assertEquals(12, list.getCompound(0).getInt("t"));
        assertThrows(IllegalArgumentException.class, () -> RedstoneOrder.index(pos, list, new long[]{4}));
        assertThrows(IllegalArgumentException.class, () -> RedstoneOrder.index(pos, list, new long[]{4, Long.MAX_VALUE}));
        assertThrows(IllegalArgumentException.class, () -> RedstoneOrder.index(new ChunkPos(1, 0), list, orders));
    }

    @Test void neighboringChunksShareOneTimeBaseEvenWhenLoadedInReverseOrder() {
        var timeline = new RedstoneOrder.Timeline<String>();
        var cycle = new RedstoneOrder.Cycle(a, 123);
        assertEquals(1400, timeline.basis(cycle, 1400));
        assertEquals(1400, timeline.basis(cycle, 1406));
        assertEquals(1406, timeline.basis(new RedstoneOrder.Cycle(UUID.randomUUID(), 123), 1406));
        assertEquals(1500, timeline.basis(cycle, 1500), "晚得多的普通卸载重载不能继承早已结束的时间基准");
        assertEquals(100, timeline.basis(cycle, 100), "世界时间不允许倒挂");
    }

    @Test void arrivingColumnsPreserveABACrossChunkPistonOrderAndUnrelatedLocalEvents() {
        var order = new RedstoneOrder.Timeline<String>();
        var queue = new ObjectLinkedOpenHashSet<String>();
        var cycle = new RedstoneOrder.Cycle(a, 91);
        queue.add("local");
        order.merge(queue, cycle, List.of("B"), new int[]{1});
        queue.add("local-after");
        order.merge(queue, cycle, List.of("A-1", "A-2"), new int[]{0, 2});
        assertEquals(List.of("local", "A-1", "local-after", "B", "A-2"), List.copyOf(queue));
        order.merge(queue, new RedstoneOrder.Cycle(a, 92), List.of("next"), new int[]{0});
        assertEquals("next", queue.last());
        queue.remove("B");
        order.merge(queue, null, List.of("legacy"), null);
        assertEquals("legacy", queue.last());
        assertFalse(queue.contains("B"));
    }

    @Test void malformedSideDataCannotChangeExistingQueueOrMoveTheClock() {
        var queue = new ObjectLinkedOpenHashSet<String>();
        queue.add("existing");
        var timeline = new RedstoneOrder.Timeline<String>();
        var cycle = new RedstoneOrder.Cycle(a, 1);
        assertThrows(IllegalArgumentException.class, () -> timeline.merge(queue, cycle, List.of("a","b"), new int[]{3,1}));
        assertEquals(List.of("existing"), List.copyOf(queue));
        CompoundTag state = new CompoundTag();
        CompoundTag terrain = new CompoundTag();
        state.putInt("version", 1);
        state.putString("timing", "broken");
        terrain.put(ChunkState.KEY, state);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
    }

    @Test void liveBlockEntityStateMustMatchOneRealBlockEntityInTheSameColumn() {
        var terrain = new CompoundTag();
        var blocks = new ListTag();
        var piston = task(one, "ignored");
        piston.putString("id", "minecraft:piston");
        piston.putFloat("progress", 0.5F);
        blocks.add(piston);
        var hopper = task(two, "ignored");
        hopper.putString("id", "minecraft:hopper");
        blocks.add(hopper);
        terrain.put("block_entities", blocks);
        var state = ChunkState.columns(null, null);
        var timing = new CompoundTag();
        timing.putUUID("origin", a);
        timing.putLong("tick", 90);
        var entries = new ListTag();
        var moving = new CompoundTag();
        moving.putLong("pos", one.asLong());
        moving.putInt("rank", 51);
        moving.putFloat("motion", 1);
        moving.putBoolean("ticked", true);
        entries.add(moving);
        var other = new CompoundTag();
        other.putLong("pos", two.asLong());
        other.putInt("rank", 42);
        entries.add(other);
        timing.put("tickers", entries);
        state.put("timing", timing);
        terrain.put(ChunkState.KEY, state);
        assertDoesNotThrow(() -> ChunkState.validate(pos, terrain));
        for (float invalid : new float[]{Float.NaN, Float.POSITIVE_INFINITY, -1, 0, 1.1F}) {
            moving.putFloat("motion", invalid);
            assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
        }
        moving.putFloat("motion", 1);
        other.putInt("rank", 51);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
        other.putInt("rank", 42);
        for (BlockPos invalid : List.of(one, one.above(), one.east())) {
            other.putLong("pos", invalid.asLong());
            assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
        }
        other.putLong("pos", two.asLong());
        piston.putString("id", "minecraft:hopper");
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
    }

    @Test void torchHistoryIsBoundedByVanillaWindowAndSortedOldestFirst() {
        var terrain = new CompoundTag();
        var state = ChunkState.columns(null, null);
        var timing = new CompoundTag();
        timing.putUUID("origin", a);
        timing.putLong("tick", 150L);
        timing.putLongArray("torches", new long[]{one.asLong(), two.asLong(), one.asLong()});
        timing.putByteArray("ages", new byte[]{60, 4, 0});
        state.put("timing", timing);
        terrain.put(ChunkState.KEY, state);
        assertDoesNotThrow(() -> ChunkState.validate(pos, terrain));
        for (var invalid : List.of(new byte[]{61, 4, 0}, new byte[]{60, 0, 4},
                new byte[]{60, 4, -1}, new byte[]{60, 4})) {
            timing.putByteArray("ages", invalid);
            assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
        }
        timing.putByteArray("ages", new byte[]{60, 4, 0});
        timing.putLongArray("torches", new long[]{one.east().asLong(), two.asLong(), one.asLong()});
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
        timing.remove("torches");
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
    }

    @Test void ordinaryUnloadAgesEvenAtTheLastTickOfTheBurnoutWindow() {
        assertEquals(0, RedstoneTorchHistory.elapsed(1, 3));
        assertEquals(60, RedstoneTorchHistory.elapsed(101, 41));
        assertEquals(61, RedstoneTorchHistory.elapsed(102, 41));
        assertEquals(61, RedstoneTorchHistory.elapsed(Long.MAX_VALUE, Long.MIN_VALUE));
    }

    @Test void invalidActivationCannotHoldUnrelatedChunks() {
        var terrain = new CompoundTag();
        var state = ChunkState.columns(null, null);
        var timing = new CompoundTag();
        timing.putUUID("origin", a);
        timing.putLong("tick", 2);
        timing.putBoolean("live", true);
        state.put("timing", timing);
        terrain.put(ChunkState.KEY, state);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain),
                "空运行态不应让接管端延迟正常世界");
        timing.putLongArray("torches", new long[]{one.asLong()});
        timing.putByteArray("ages", new byte[]{1});
        assertDoesNotThrow(() -> ChunkState.validate(pos, terrain));
        timing.putBoolean("ageWhileUnloaded", true);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
        timing.remove("live");
        timing.putByte("ageWhileUnloaded", (byte) 2);
        assertThrows(IllegalArgumentException.class, () -> ChunkState.validate(pos, terrain));
    }
}
