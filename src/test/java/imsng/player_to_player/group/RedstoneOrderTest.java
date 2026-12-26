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
}
