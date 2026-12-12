package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MovementForecastTest {
    private static final UUID HOST = UUID.randomUUID();
    private static final String OVERWORLD = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";
    private final MovementForecast forecast = new MovementForecast();

    @Test
    void needsTwoConsistentMovementsAndStopsOnTurnOrStandingStill() {
        tick(7, 8);
        tick(7.5, 8);
        assertFalse(forecast.active());
        tick(8, 8);
        assertEquals(Boolean.TRUE, forecast.priority(key(3, 0)));
        assertEquals(Boolean.FALSE, forecast.priority(key(-3, 0)));
        assertEquals(Boolean.FALSE, forecast.priority(key(3, 3)), "侧面不能挤到前方");
        assertNull(forecast.priority(key(0, 0)), "脚下不进入可重排队列");
        assertNull(forecast.priority(key(200, 0)), "远端机器保持原路径");
        assertNull(forecast.priority(new ChunkKey(NETHER, 3, 0)));
        tick(7.5, 8);
        assertFalse(forecast.active());
        tick(7, 8);
        assertEquals(Boolean.TRUE, forecast.priority(key(-3, 0)));
        tick(7, 8);
        assertFalse(forecast.active());
    }

    @Test
    void flyingExtendsReachWithoutPromotingAnUnboundedLine() {
        tick(-9, -8);
        tick(-8.5, -8);
        tick(-8, -8);
        assertNull(forecast.priority(key(6, -1)));
        tick(-6, -8);
        tick(-4, -8);
        assertEquals(Boolean.TRUE, forecast.priority(key(6, -1)));
        assertNull(forecast.priority(key(8, -1)), "即使高速也应限定在视野边缘附近");
        tick(500, -8);
        assertFalse(forecast.active(), "瞬移后不能保留旧方向");
        tick(500.5, -8);
        assertFalse(forecast.active());
        tick(501, -8);
        assertTrue(forecast.active());
    }

    @Test
    void disconnectedRespawnedAndDimensionChangedPlayersStartFresh() {
        tick(1, 8);
        tick(2, 8);
        forecast.sample(HOST, 2, OVERWORLD, 3, 8, 4);
        forecast.publish();
        assertFalse(forecast.active());
        forecast.sample(HOST, 2, OVERWORLD, 4, 8, 4);
        forecast.publish();
        forecast.sample(HOST, 2, NETHER, 5, 8, 4);
        forecast.publish();
        assertFalse(forecast.active());
        forecast.sample(HOST, 2, NETHER, 6, 8, 4);
        forecast.publish();
        forecast.publish();
        forecast.sample(HOST, 2, NETHER, 7, 8, 4);
        forecast.publish();
        assertFalse(forecast.active(), "断开后相同 UUID 重入也不能沿用上次的轨迹");
    }

    @Test
    void groupMembersCanApproachDifferentDiagonalChunksAtTheSameTime() {
        UUID member = UUID.randomUUID();
        for (int i = 0; i <= 2; i++) {
            forecast.sample(HOST, 1, OVERWORLD, 8 + i, 8 + i, 4);
            forecast.sample(member, 2, OVERWORLD, 8 - i, 8 - i, 4);
            forecast.publish();
        }
        assertEquals(Boolean.TRUE, forecast.priority(key(3, 3)));
        assertEquals(Boolean.TRUE, forecast.priority(key(5, 5)), "方形传播的对角前缘也要参与排序");
        assertEquals(Boolean.TRUE, forecast.priority(key(-3, -3)));
        assertEquals(Boolean.FALSE, forecast.priority(key(3, -3)));
        tick(11, 11);
        assertEquals(Boolean.FALSE, forecast.priority(key(-3, -3)), "离开的副客户端不再影响次序");
    }

    private void tick(double x, double z) {
        forecast.sample(HOST, 1, OVERWORLD, x, z, 4);
        forecast.publish();
    }

    private static ChunkKey key(int x, int z) {
        return new ChunkKey(OVERWORLD, x, z);
    }
}
