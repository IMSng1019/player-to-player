package imsng.player_to_player.metadata;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SimulationClockTest {
    @Test
    void repeatedOrLateCheckpointsCannotIntroduceAnOffsetEveryTimeAChunkLoads() {
        SimulationClock clock = new SimulationClock();
        clock.sample(100000, 80000);
        assertEquals(20000, clock.offset());
        clock.sample(100000, 80080); // 离散命令复用了旧检查点的 Time
        clock.sample(99980, 80100);
        assertEquals(20000, clock.offset());
        clock.sample(100120, 80134); // 检查点发布有少量抖动
        assertEquals(20000, clock.offset());
        clock.sample(100520, 80140); // 断线、合并冻结后重新校准
        assertEquals(20380, clock.offset());
        clock.reset();
        assertEquals(0, clock.offset());
        clock.sample(4000, 4700);
        assertEquals(-700, clock.offset());
    }
}
