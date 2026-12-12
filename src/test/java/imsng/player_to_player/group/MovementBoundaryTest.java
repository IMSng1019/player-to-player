package imsng.player_to_player.group;

import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MovementBoundaryTest {
    private static final MovementBoundary.Ready UNLOADED = (x, z) -> false;

    private static boolean move(double halfWidth, double x, double z, double toX, double toZ,
                                MovementBoundary.Ready ready) {
        return MovementBoundary.canCross(new AABB(x - halfWidth, 64, z - halfWidth,
                x + halfWidth, 66, z + halfWidth), x, z, toX, toZ, ready);
    }

    @Test
    void movementInsideChunkOrAlongItsEdgeDoesNotProbeOwnership() {
        MovementBoundary.Ready never = (x, z) -> fail("不应查询区块 " + x + "," + z);
        assertTrue(move(0.5, 8, 8, 15.5, 0.5, never));
        assertTrue(move(0.5, -8, -8, -0.5, -15.5, never));
        assertTrue(move(0.5, -0.5, 8, -0.5, 10, never));
    }

    @Test
    void movingIntoNegativeCoordinatesRequiresWestAndNorthClaims() {
        assertFalse(move(0.5, 2, 8, 0.49, 8, UNLOADED));
        assertTrue(move(0.5, 2, 8, -1, 8, (x, z) -> x == -1 && z == 0));
        assertFalse(move(0.5, -6, -13, -6, -17, (x, z) -> x != -1 || z != -2));
    }

    @Test
    void aFastPacketCannotSkipOverAnUnreadyChunkInEitherDirection() {
        MovementBoundary.Ready gap = (x, z) -> x != 2 || z != 0;
        assertFalse(move(0.3, 8, 8, 88, 8, gap));
        assertFalse(move(0.3, 88, 8, 8, 8, gap));
        assertTrue(move(0.3, 8, 8, 88, 8, (x, z) -> true));
    }

    @Test
    void diagonalChecksBothSidesOfTheCornerAndSkipsUnrelatedColumns() {
        Set<String> seen = new HashSet<>();
        assertTrue(move(0.3, 8, 8, 40, 40, (x, z) -> seen.add(x + "," + z)));
        assertEquals(Set.of("1,0", "0,1", "1,1", "2,1", "1,2", "2,2"), seen);
        assertFalse(move(0.3, 40, 40, 8, 8, (x, z) -> x != 2 || z != 1));
        assertFalse(move(0.3, 40, 8, 8, 40, (x, z) -> x != 1 || z != 0));
    }

    @Test
    void vehicleFootprintMattersEvenWhenItsCenterNeverCrosses() {
        assertTrue(move(0.3, 14, 8, 15.5, 8, UNLOADED));
        assertFalse(move(0.7, 14, 8, 15.5, 8, UNLOADED));
        assertTrue(move(0.7, 14, 8, 15.5, 8, (x, z) -> x == 1 && z == 0));
    }

    @Test
    void aSpawnBoxStraddlingTheBoundaryCanRetreatButCannotAdvance() {
        assertTrue(move(0.5, 15.8, 8, 15.7, 8, UNLOADED));
        assertTrue(move(0.5, 15.8, 8, 15.8, 10, UNLOADED));
        assertFalse(move(0.5, 15.8, 8, 15.9, 8, UNLOADED));
        assertFalse(move(0.5, 15.8, 8, 16.1, 8, UNLOADED));
    }
}
