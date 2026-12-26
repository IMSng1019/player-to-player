package imsng.player_to_player.compute;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeElectionTest {
    private final UUID faster = new UUID(0, 1), stable = new UUID(0, 2);
    private static final long GIB = 1L << 30;
    private final List<UUID> members = List.of(faster, stable);

    private static ComputeScore cpu(int score, long free) {
        return new ComputeScore("fixture", score, 0, "unknown", free, GIB * 8);
    }

    @Test
    void slowerButHealthyClientCanWinWhenTheOtherIsOverloaded() {
        var table = new ComputeTable();
        table.report(faster, cpu(1200, 3 * GIB));
        table.report(stable, cpu(1000, 3 * GIB));
        assertEquals(faster, table.selectPrimary(members, GIB));
        table.update(faster, cpu(1200, 3 * GIB), sample(85000, 230, 80));
        table.update(stable, cpu(1000, 3 * GIB), sample(25000, 30, 0));
        assertEquals(stable, table.selectPrimary(members, GIB));
        assertEquals(stable, table.selectPrimary(List.of(stable, faster), GIB));
    }

    private RuntimeLoad sample(int micros, int rtt, int backlog) {
        return new RuntimeLoad(micros, backlog, rtt, 1, 0, false, faster, true, false, 0, 0);
    }

    @Test
    void freshMemoryReplacesStartupObservationAndOldLoadCannotTriggerTakeover() {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var table = new ComputeTable(clock::get);
        table.report(faster, cpu(2000, 4 * GIB));
        table.update(stable, cpu(1000, GIB), sample(20000, 20, 0));
        table.update(faster, cpu(2000, 100), sample(20000, 5, 0));
        assertEquals(stable, table.selectPrimary(members, GIB));
        assertFalse(table.shouldReplace(faster, stable, GIB, 15));
        table.update(faster, cpu(2000, 2 * GIB), sample(20000, 5, 0));
        assertTrue(table.shouldReplace(faster, stable, GIB, 15));
        assertNotNull(table.loadOf(faster));
        clock.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(25));
        assertNull(table.loadOf(faster));
        table.update(stable, cpu(1000, 2 * GIB), sample(20000, 10, 0));
        assertFalse(table.shouldReplace(faster, stable, GIB, 15));
        assertEquals(stable, table.selectPrimary(members, GIB));
        table.remove(stable);
        assertNull(table.loadOf(stable));
        assertNull(table.get(stable));
    }

    @Test
    void reportsAreBoundedAndRoundTripWithoutSendingAnyEndpoints() {
        var value = sample(41000, 65, 2);
        assertEquals(value, RuntimeLoad.parse(value.toJson()));
        var invalid = value.toJson();
        invalid.addProperty("groupId", "broken");
        invalid.addProperty("rttMillis", -999);
        invalid.addProperty("direct", Integer.MAX_VALUE);
        RuntimeLoad checked = RuntimeLoad.parse(invalid);
        assertNull(checked.groupId());
        assertEquals(-1, checked.rttMillis());
        assertTrue(checked.direct() <= 4096);
        assertFalse(checked.recoveryReady());
    }

    @Test
    void joinMarginDoesNotOverrideTheMemoryGateOrForceAWeakPromotion() {
        var table = new ComputeTable();
        table.report(faster, cpu(1100, GIB));
        table.report(stable, cpu(1000, GIB));
        assertFalse(table.shouldReplace(faster, stable, GIB, 15));
        assertTrue(table.shouldReplace(faster, stable, GIB, 0));
        table.report(stable, cpu(1000, 100));
        assertTrue(table.shouldReplace(faster, stable, GIB, 50));
        table.report(faster, cpu(1100, 100));
        assertFalse(table.shouldReplace(faster, stable, GIB, 0));
    }
}
