package imsng.player_to_player.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MergeRetryTest {
    @Test
    void onlyFailedPresyncCanEscalateAndBothPrimariesMustSupportIt() {
        MergeRetry transport = MergeRetry.after(null, 100, false, false);
        assertFalse(transport.useBoundary(true, true));
        assertTrue(transport.cooling(3099));
        assertFalse(transport.cooling(3100));
        MergeRetry presync = MergeRetry.after(transport, 4000, true, false);
        assertTrue(presync.useBoundary(true, true));
        assertFalse(presync.useBoundary(false, true));
        assertFalse(presync.useBoundary(true, false));
        // 中途掉线不能把尚未执行的降级丢掉。
        MergeRetry disconnected = MergeRetry.after(presync, 15000, false, false);
        assertTrue(disconnected.useBoundary(true, true));
    }

    @Test
    void persistentFailureCannotKeepFreezingBothWorlds() {
        MergeRetry failure = MergeRetry.after(null, 0, true, false);
        assertTrue(failure.useBoundary(true, true));
        failure = MergeRetry.after(failure, 10000, true, true);
        for (int i = 0; i < 100; i++) {
            assertFalse(failure.useBoundary(true, true));
            assertTrue(failure.delayMillis() > 3000 && failure.delayMillis() <= 60000);
            failure = MergeRetry.after(failure, 10001 + i, true, false);
        }
        assertTrue(failure.expired(300000));
        assertFalse(MergeRetry.after(failure, 300000, false, false).useBoundary(true, true));
    }
}
