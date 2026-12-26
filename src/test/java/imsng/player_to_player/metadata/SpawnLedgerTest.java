package imsng.player_to_player.metadata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.MobCategory;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SpawnLedgerTest {
    private final SpawnLedger ledger = new SpawnLedger();
    private final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
    private final Set<UUID> players = Set.of(a, b);
    private static final String DIM = "minecraft:overworld", NETHER = "minecraft:the_nether";
    private static final MobCategory HOSTILE = MobCategory.MONSTER;
    private static final MobCategory PASSIVE = MobCategory.CREATURE;

    private static SpawnLedger.Sample count(int chunks, int monsters) {
        return new SpawnLedger.Sample(chunks, Map.of(HOSTILE, monsters));
    }

    private SpawnLedger.Grant report(UUID group, long now, int monsters) {
        return ledger.allocate(group, players, 8, now, Map.of(DIM, count(289, monsters)));
    }

    @Test void overpopulationConsumesOnlyTheCorrespondingDimensionAndCategory() {
        assertEquals(0, report(a, 10, 110).limit(DIM, HOSTILE), "尚未收到另一组报告");
        var next = ledger.allocate(b, players, 8, 11, Map.of(DIM, count(289, 1), NETHER, count(289, 2)));
        assertEquals(30, next.limit(DIM, HOSTILE));
        assertEquals(10, next.limit(DIM, PASSIVE));
        assertEquals(70, next.limit(NETHER, HOSTILE));
        assertEquals(0, next.limit("mod:missing", HOSTILE));
        assertTrue(next.allows(DIM, HOSTILE, 29));
        assertFalse(next.allows(DIM, HOSTILE, 30));
        assertEquals(next, SpawnLedger.Grant.decode(next.encode()));
        assertEquals(70, report(a, 12, 110).limit(DIM, HOSTILE));
    }

    @Test void overlappingLeasesDoNotIssueTheSameLastSlotsTwice() {
        Set<UUID> groups = Set.of(a, b, c);
        ledger.allocate(a, groups, 4, 0, Map.of(DIM, count(289, 190)));
        ledger.allocate(b, groups, 4, 1, Map.of(DIM, count(289, 0)));
        var last = ledger.allocate(c, groups, 4, 2, Map.of(DIM, count(289, 0)));
        var second = ledger.allocate(b, groups, 4, 3, Map.of(DIM, count(289, 0)));
        assertEquals(10, last.limit(DIM, HOSTILE));
        assertEquals(10, second.limit(DIM, HOSTILE));
        // c 已获 10 个名额却尚未上报消费，b 连续报告也不能拿走 c 的名额。
        assertEquals(10, ledger.allocate(b, groups, 4, 4, Map.of(DIM, count(289, 10))).limit(DIM, HOSTILE));
        assertEquals(0, ledger.allocate(c, groups, 4, 5, Map.of(DIM, count(289, 10)))
                .limit(DIM, HOSTILE) - 10);
        assertEquals(0, ledger.allocate(a, groups, 3, 6, Map.of(DIM, count(289, 0))).limit(DIM, HOSTILE));
    }

    @Test void staleSamplesAndGroupChangeNeverLeakPermit() {
        report(a, 0, 0);
        assertEquals(70, report(b, 10, 0).limit(DIM, HOSTILE));
        long late = TimeUnit.SECONDS.toNanos(5);
        assertEquals(0, report(a, late, 1).limit(DIM, HOSTILE));
        assertEquals(70, report(b, late + 1, 0).limit(DIM, HOSTILE));
        assertEquals(0, ledger.allocate(a, players, 9, late + 2, Map.of(DIM, count(289, 0))).limit(DIM, HOSTILE));
        assertFalse(ledger.allocate(a, Set.of(a), 10, late + 3, Map.of(DIM, count(289, 0))).coordinated());
        assertThrows(IllegalArgumentException.class, () -> ledger.allocate(c, players, 12, 0, Map.of()));
    }

    @Test void inputIsBoundedAndTheWholeReportHasToBeValid() {
        assertEquals(1, SpawnLedger.localLimit(5, HOSTILE));
        assertEquals(0, SpawnLedger.localLimit(4, HOSTILE));
        assertThrows(IllegalArgumentException.class, () -> count(289, -1));
        assertThrows(IllegalArgumentException.class, () -> count(Integer.MAX_VALUE, 0));
        var samples = Map.of(DIM, count(289, 7));
        assertEquals(samples, SpawnLedger.read(SpawnLedger.write(samples)));
        var bad = SpawnLedger.write(samples);
        bad.getCompound(DIM).putInt("chunks", -1);
        assertThrows(IllegalArgumentException.class, () -> SpawnLedger.read(bad));
        assertThrows(IllegalArgumentException.class, () -> SpawnLedger.Grant.decode(new CompoundTag()));
    }
}
