package imsng.player_to_player.group;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MergeLandingTest {
    @Test
    void waitsForMatchingLoginAndTerrainEvenWhenAnOldWorldIsStillVisible() {
        MergeLanding landing = new MergeLanding();
        landing.listen(5001);
        assertFalse(landing.confirm(5001, true));
        landing.joined(5000);
        assertFalse(landing.confirm(5001, true));
        landing.joined(5001);
        assertFalse(landing.confirm(5001, false));
        assertFalse(landing.confirm(5000, true));
        assertTrue(landing.confirm(5001, true));
        assertFalse(landing.confirm(5001, true));
    }

    @Test
    void retryDoesNotExtendTheLandingDeadlineAndCancellationCannotConfirm() {
        var landing = new MergeLanding();
        landing.listen(5001, 1);
        landing.joined(5001);
        landing.cancel();
        assertFalse(landing.confirm(5001, true));
        landing.listen(5002, java.util.concurrent.TimeUnit.SECONDS.toNanos(40));
        assertFalse(landing.expired(java.util.concurrent.TimeUnit.SECONDS.toNanos(44)));
        assertTrue(landing.expired(java.util.concurrent.TimeUnit.SECONDS.toNanos(46)));
    }

    @Test
    void replacementCannotUseTheFailedLogin() {
        MergeLanding landing = new MergeLanding();
        landing.listen(5001);
        landing.joined(5001);
        landing.listen(5002);
        assertFalse(landing.confirm(5002, true));
        assertFalse(landing.confirm(5001, true));
        landing.joined(5002);
        assertTrue(landing.confirm(5002, true));
    }
}
