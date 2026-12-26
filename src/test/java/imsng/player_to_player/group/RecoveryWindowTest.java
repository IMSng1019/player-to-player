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
