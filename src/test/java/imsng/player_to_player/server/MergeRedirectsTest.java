package imsng.player_to_player.server;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static imsng.player_to_player.server.MergeRedirects.Step.*;
import static org.junit.jupiter.api.Assertions.*;

class MergeRedirectsTest {
    private final UUID source = UUID.randomUUID(), one = UUID.randomUUID(), two = UUID.randomUUID();

    @Test void releaseAfterAllOldConnectionsCloseButKeepTheGroupBusyUntilEveryoneLands() {
        var progress = new MergeRedirects(source, Set.of(source, one, two));
        assertFalse(progress.report(source, "redirected", true), "发送停服许可前的旧主回执无效");
        assertFalse(progress.report(source, "source_left", true));
        assertFalse(progress.report(UUID.randomUUID(), "source_left", true));
        assertFalse(progress.report(one, "source_left", false));
        assertFalse(progress.report(one, "transport_ready", true));
        assertTrue(progress.report(one, "source_left", true));
        assertFalse(progress.report(one, "source_left", true));
        assertEquals(WAIT, progress.next(true, false));
        assertTrue(progress.report(two, "source_left", true));
        assertEquals(RELEASE_SOURCE, progress.next(true, false));
        assertEquals(2, progress.pendingFollowers());
        assertEquals(WAIT, progress.next(true, false), "停服许可只能发送一次");
        assertTrue(progress.report(source, "redirected", true));
        assertFalse(progress.report(source, "redirected", true));
        assertTrue(progress.report(one, "redirected", true));
        assertEquals(WAIT, progress.next(true, false), "旧主先落地也必须等待最后一名成员");
        assertTrue(progress.report(two, "redirected", true));
        assertEquals(COMPLETE, progress.next(true, false));
    }

    @Test void olderClientsCanConfirmBothStagesTogether() {
        var progress = new MergeRedirects(source, Set.of(source, one, two));
        assertTrue(progress.report(one, "source_left", true));
        assertTrue(progress.report(one, "redirected", true));
        assertEquals(WAIT, progress.next(true, false));
        assertTrue(progress.report(two, "redirected", true));
        assertFalse(progress.report(two, "source_left", true));
        assertEquals(RELEASE_SOURCE, progress.next(true, false));
        assertEquals(0, progress.pendingFollowers());
        assertEquals(WAIT, progress.next(true, false));
        assertFalse(progress.report(source, "redirected", false));
        assertTrue(progress.report(source, "redirected", true));
        assertEquals(COMPLETE, progress.next(true, false));
    }

    @Test void soloSourceCanCloseImmediatelyAndMissingSourceCannotReceivePermission() {
        var solo = new MergeRedirects(source, Set.of(source));
        assertEquals(RELEASE_SOURCE, solo.next(true, false));
        assertEquals(WAIT, solo.next(true, false));
        assertTrue(solo.report(source, "redirected", true));
        assertEquals(COMPLETE, solo.next(true, false));
        var disconnected = new MergeRedirects(source, Set.of(source, one));
        assertTrue(disconnected.report(one, "source_left", true));
        assertEquals(WAIT, disconnected.next(false, false));
        assertTrue(disconnected.report(one, "redirected", true));
        assertEquals(INCOMPLETE, disconnected.next(false, false));
        assertFalse(disconnected.released());
    }

    @Test void disconnectedFollowerCannotStrandEitherStageOrImpersonateTheSource() {
        var progress = new MergeRedirects(source, Set.of(source, one, two));
        progress.discardFollower(source);
        progress.discardFollower(one);
        assertFalse(progress.report(one, "redirected", true));
        assertEquals(WAIT, progress.next(true, false));
        assertTrue(progress.report(two, "source_left", true));
        assertEquals(RELEASE_SOURCE, progress.next(true, false));
        progress.discardFollower(two);
        assertEquals(WAIT, progress.next(true, false));
        assertTrue(progress.report(source, "redirected", true));
        assertEquals(COMPLETE, progress.next(true, false));
    }

    @Test void timeoutDoesNotPretendToHaveReceivedTheMissingLanding() {
        var progress = new MergeRedirects(source, Set.of(source, one));
        assertEquals(RELEASE_SOURCE, progress.next(true, true));
        assertEquals(1, progress.pendingFollowers());
        assertTrue(progress.report(source, "redirected", true));
        assertEquals(WAIT, progress.next(true, false));
        assertEquals(INCOMPLETE, progress.next(true, true));
        assertEquals(INCOMPLETE, new MergeRedirects(source, Set.of(source, two)).next(false, true));
    }
}
