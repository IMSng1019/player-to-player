package imsng.player_to_player.saveddata;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 地图号段须先持久化再交付。重复应答不得把同一号段投放两次。 */
class MapRangesTest {
    @Test void aRestartSkipsTheEntirePreviouslyGrantedRangeAndExistingMapFiles() {
        var first = MapRanges.after(8, 90);
        assertEquals(91, first.start());
        var second = MapRanges.after(first.last(), 90);
        assertEquals(first.last() + 1, second.start());
        assertThrows(IllegalStateException.class, () -> MapRanges.after(Integer.MAX_VALUE - 2, 0));
    }

    @Test void retriesNeverRecycleAnAlreadyConsumedMapNumber() {
        var pool = new MapRanges.Pool();
        UUID world = UUID.randomUUID();
        assertTrue(pool.needsMore());
        var batch = MapRanges.after(-1, -1);
        pool.offer(world, batch);
        assertEquals(0, pool.take());
        pool.offer(world, batch);
        assertEquals(1, pool.take());
        assertFalse(pool.needsMore());
        assertThrows(IllegalStateException.class, () -> pool.offer(UUID.randomUUID(), batch));
        for (int id = 2; id <= batch.last(); id++) assertEquals(id, pool.take());
        assertTrue(pool.needsMore());
        assertThrows(IllegalStateException.class, pool::take);
        pool.offer(world, batch);
        assertThrows(IllegalStateException.class, pool::take);
        pool.offer(world, MapRanges.after(batch.last() + 17, -1));
        assertEquals(batch.last() + 18, pool.take());
    }
}
