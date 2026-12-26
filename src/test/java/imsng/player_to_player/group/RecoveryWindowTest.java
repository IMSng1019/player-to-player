package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryWindowTest {
    private final UUID source = UUID.randomUUID();
    private final Object game = new Object(), control = new Object();

    @Test
    void abruptLossAllowsOnlyTheOriginalSessionAndExpiresWithoutExtendingOnDuplicateCallbacks() {
        var clock = new AtomicLong();
        var window = new SecondaryRecoveryWindow<>(clock::get);
        window.joined(control, game, source);
        assertTrue(window.eligible(control, source));
        assertFalse(window.lost(new Object()));
        assertFalse(window.eligible(new Object(), source));
        assertFalse(window.eligible(control, UUID.randomUUID()));
        assertTrue(window.lost(game));
        clock.set(TimeUnit.SECONDS.toNanos(25));
        assertTrue(window.lost(game));
        assertTrue(window.eligible(control, source));
        assertNull(window.dismiss(false));
        clock.set(TimeUnit.SECONDS.toNanos(35));
        assertFalse(window.eligible(control, source));
        assertSame(control, window.dismiss(false));
        assertNull(window.dismiss(false));
    }

    @Test
    void explicitLeaveAndChangingScreensCannotPullThePlayerBackIntoAWorld() {
        var window = new SecondaryRecoveryWindow<>(System::nanoTime);
        window.joined(control, game, source);
        window.clear();
        assertFalse(window.lost(game));
        assertFalse(window.eligible(control, source));
        window.joined(control, game, source);
        assertTrue(window.lost(game));
        assertSame(control, window.dismiss(true));
        assertFalse(window.eligible(control, source));
    }

    @Test
    void standbyNeverCreatesClaimsOrDisplacesTheAnchorBudget() {
        var pump = new RecoveryAnchorSampler();
        var a = new ChunkKey("minecraft:overworld", 8, -3);
        var b = new ChunkKey("minecraft:the_end", 8, -3);
        var keys = List.of(a, b);
        var east = new ChunkKey(a.dimension(), 9, -3);
        var west = new ChunkKey(b.dimension(), 7, -3);
        assertEquals(a, pump.next(1, keys, k -> true, true));
        assertEquals(b, pump.next(5, keys, k -> true, true));
        assertNull(pump.next(9, keys, k -> false, true));
        assertNull(pump.next(13, keys, k -> true, false), "备用连接断开时不额外采集邻区");
        assertEquals(east, pump.next(17, keys, east::equals, true));
        assertNull(pump.next(21, keys, west::equals, true), "额外邻区采样每秒至多一格");
        assertEquals(west, pump.next(37, keys, west::equals, true));
        assertEquals(a, pump.next(81, keys, k -> true, true));
    }

    @Test
    void samplerBoundsMainThreadWorkDeduplicatesSharedAnchorsAndRotatesPlayers() {
        var pump = new RecoveryAnchorSampler();
        var a = new ChunkKey("minecraft:overworld", 0, 0);
        var b = new ChunkKey("minecraft:the_nether", 0, 0);
        var shared = List.of(a, a, b);
        assertNull(pump.next(1, List.of(a), k -> true));
        assertEquals(a, pump.next(5, shared, k -> true));
        assertNull(pump.next(6, shared, k -> true));
        assertEquals(b, pump.next(9, shared, k -> true));
        assertNull(pump.next(13, shared, k -> true));
        assertEquals(b, pump.next(100, shared, b::equals));
        assertEquals(a, pump.next(104, shared, k -> true));
    }
}
