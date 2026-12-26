package imsng.player_to_player.server;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PrimaryRevisionTest {
    @Test void aNewGroupWithSameNamesCannotInheritPreviousSafetyAndSpawnReports() {
        var table = new GroupTable();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        table.createGroup(a);
        table.createGroup(b);
        var old = table.primariesSnapshot();
        var oldAuthority = table.primaryAuthority(a);
        long revision = table.primaryRevision();
        table.removeClient(a);
        table.createGroup(a);
        assertEquals(old, table.primariesSnapshot(), "仅比对 UUID 集合无法看到两次心跳之间的重建");
        assertNotEquals(revision, table.primaryRevision());
        assertFalse(oldAuthority.getAsBoolean());
        assertThrows(IllegalStateException.class, () -> table.commitAsPrimary(oldAuthority,
                () -> fail("旧写者的排队报告不能在新组上执行")));
    }

    @Test void mergeSplitAndClearInvalidateTheViewAndSimpleRosterEditsKeepItStable() {
        var table = new GroupTable();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        long empty = table.primaryRevision();
        table.createGroup(a);
        long initial = table.primaryRevision();
        assertNotEquals(empty, initial);
        assertTrue(table.addSecondary(a, b));
        assertTrue(table.addSecondary(a, c));
        table.removeClient(c);
        assertNull(table.splitGroup(a, Set.of(c), c));
        assertEquals(initial, table.primaryRevision(), "副端进出不需要使所有组的元数据任期变化");
        assertNotNull(table.splitGroup(a, Set.of(b), b));
        long split = table.primaryRevision();
        assertNotEquals(initial, split);
        assertNotNull(table.mergeGroups(a, b, a));
        long merged = table.primaryRevision();
        assertNotEquals(split, merged);
        table.clear();
        assertNotEquals(merged, table.primaryRevision());
    }
}
