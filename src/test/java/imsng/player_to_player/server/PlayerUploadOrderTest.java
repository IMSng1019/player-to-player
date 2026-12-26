package imsng.player_to_player.server;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PlayerUploadOrderTest {
    private final PlayerUploadOrder uploads = new PlayerUploadOrder();
    private final Object connection = new Object();
    private final UUID player = UUID.randomUUID();

    @Test
    void newPrimaryOnTheSameControlConnectionCanStartOverAfterMergeAndSplit() {
        UUID host = UUID.randomUUID();
        GroupTable groups = new GroupTable();
        groups.createGroup(player);
        groups.createGroup(host);
        var original = groups.playerUploads(player, player);
        var continuing = groups.playerUploads(host, host);
        AtomicInteger stored = new AtomicInteger();
        assertTrue(original.write(connection, player, 1000, "old",
                () -> groups.playerUploads(player, player) == original, () -> {
            stored.set(10);
            return true;
        }));
        assertNotNull(groups.mergeGroups(player, host, host));
        assertNull(groups.playerUploads(player, player));
        var interim = groups.playerUploads(host, player);
        assertNotNull(interim);
        assertSame(continuing, groups.playerUploads(host, host));
        assertNotNull(groups.splitGroup(host, java.util.Set.of(player), player));
        var current = groups.playerUploads(player, player);
        assertSame(continuing, groups.playerUploads(host, host));
        assertTrue(current.write(connection, player, 1, "new",
                () -> groups.playerUploads(player, player) == current, () -> {
            stored.set(41);
            return true;
        }));
        assertEquals(41, stored.get(), "跨进程再次升主的第一帧必须实际落盘");
        assertFalse(original.write(connection, player, 1001, "late",
                () -> groups.playerUploads(player, player) == original, () -> {
            stored.set(-1);
            return true;
        }));
        assertEquals(41, stored.get());
        groups.mergeGroups(player, host, host);
        assertNotSame(interim, groups.playerUploads(host, player), "副端再次加入同组不能复用旧写授权");
    }

    @Test
    void queuedOldFrameCannotOverwriteConfirmedFinalSnapshot() {
        AtomicReference<String> file = new AtomicReference<>("initial");
        assertTrue(uploads.write(connection, player, 9, "new", () -> true,
                () -> { file.set("final"); return true; }));
        assertTrue(uploads.write(connection, player, 8, "old", () -> true,
                () -> { file.set("stale"); return true; }));
        assertEquals("final", file.get());
    }

    @Test
    void retryIsIdempotentAndSameSequenceDifferentContentIsRejected() {
        AtomicInteger writes = new AtomicInteger();
        assertTrue(uploads.write(connection, player, 4, "payload", () -> true,
                () -> { writes.incrementAndGet(); return true; }));
        assertTrue(uploads.write(connection, player, 4, "payload", () -> true,
                () -> { writes.incrementAndGet(); return true; }));
        assertFalse(uploads.write(connection, player, 4, "different", () -> true,
                () -> { writes.incrementAndGet(); return true; }));
        assertEquals(1, writes.get());
    }

    @Test
    void failedDiskWriteDoesNotAcknowledgeOrConsumeItsRetry() {
        assertFalse(uploads.write(connection, player, 5, "data", () -> true, () -> false));
        AtomicBoolean retried = new AtomicBoolean();
        assertTrue(uploads.write(connection, player, 5, "data", () -> true,
                () -> { retried.set(true); return true; }));
        assertTrue(retried.get());
    }

    @Test
    void authorityIsRecheckedEvenForAlreadyAcknowledgedSequence() {
        assertTrue(uploads.write(connection, player, 5, "data", () -> true, () -> true));
        AtomicBoolean wrote = new AtomicBoolean();
        assertFalse(uploads.write(connection, player, 5, "data", () -> false,
                () -> { wrote.set(true); return true; }));
        assertFalse(wrote.get());
    }

    @Test
    void newControlConnectionGetsIndependentSequenceSpace() {
        assertTrue(uploads.write(connection, player, 999, "data", () -> true, () -> true));
        AtomicBoolean wrote = new AtomicBoolean();
        assertTrue(uploads.write(new Object(), player, 1, "fresh", () -> true,
                () -> { wrote.set(true); return true; }));
        assertTrue(wrote.get());
    }

    @Test
    void formerPrimaryCannotUploadSelfAfterBecomingSecondary() {
        UUID previous = UUID.randomUUID(), next = UUID.randomUUID();
        GroupTable groups = new GroupTable();
        groups.createGroup(previous);
        groups.createGroup(next);
        assertTrue(PlayerUploadOrder.isAuthorized(groups, previous, previous));
        groups.addSecondary(next, previous);
        assertFalse(PlayerUploadOrder.isAuthorized(groups, previous, previous));
        assertTrue(PlayerUploadOrder.isAuthorized(groups, next, previous));
    }
}
