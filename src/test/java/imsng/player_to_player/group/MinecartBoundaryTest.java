package imsng.player_to_player.group;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class MinecartBoundaryTest {
    private static final MovementBoundary.Ready BLOCKED = (x, z) -> false;

    private static boolean rail(double x, double z, double railX, double railZ, double vx, double vz,
                                boolean occupied, double cap, MovementBoundary.Ready ready) {
        // 原版普通矿车宽 0.98，碰撞箱会比车中心提前接触邻块。
        AABB box = new AABB(x - 0.49, 0, z - 0.49, x + 0.49, 0.7, z + 0.49);
        return MovementBoundary.canFollowRail(box, x, z, railX, railZ, new Vec3(vx, 0, vz), occupied, cap, ready);
    }

    @Test
    void bendProjectionCannotClipNeighborEvenIfFinalPositionWouldBeSafe() {
        assertFalse(rail(15.4, 8.3, 15.8, 8.7, 0, 0, false, 0.4, BLOCKED));
        assertFalse(rail(15.4, 8.3, 15.8, 8.7, -0.35, 0.35, false, 0.4, BLOCKED));
    }

    @Test
    void secondStepUsesProjectedBoxAndResumesWhenNeighborBecomesReady() {
        assertFalse(rail(15.2, 8.7, 15.5, 9.0, 0.2, -0.2, false, 0.4, BLOCKED));
        assertTrue(rail(15.2, 8.7, 15.5, 9.0, 0.2, -0.2, false, 0.4, (x, z) -> x == 1 && z == 0));
    }

    @Test
    void passengerAndWaterSpeedLimitsAvoidPrematureStops() {
        assertFalse(rail(15.2, 8.5, 15.2, 8.5, 0.4, 0, false, 0.4, BLOCKED));
        assertTrue(rail(15.2, 8.5, 15.2, 8.5, 0.4, 0, true, 0.4, BLOCKED));
        assertTrue(rail(15.2, 8.5, 15.2, 8.5, 1.8, 0, false, 0.2, BLOCKED));
    }

    @Test
    void diagonalMotionAcrossNegativeCornerRequiresAllTouchedNeighbors() {
        assertFalse(rail(-15.4, -15.4, -15.4, -15.4, -0.3, -0.3, false, 0.4,
                (x, z) -> x != -2 || z != -2));
        assertTrue(rail(-15.4, -15.4, -15.4, -15.4, -0.3, -0.3, false, 0.4,
                (x, z) -> x == -2 || z == -2));
    }

    @Test
    void interiorAndRetreatDoNotQueryNeighbor() {
        MovementBoundary.Ready never = (x, z) -> fail("矿车不应查询区块 " + x + "," + z);
        assertTrue(rail(8.0, 8.2, 8.0, 8.5, 0.4, 0, false, 0.4, never));
        assertTrue(rail(-0.3, -8.5, -0.3, -8.5, -0.4, 0, false, 0.4, never));
    }
}
