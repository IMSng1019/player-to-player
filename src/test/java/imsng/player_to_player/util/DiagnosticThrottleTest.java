package imsng.player_to_player.util;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DiagnosticThrottleTest {
    @Test
    void reportsFirstEventAndCountsConcurrentRetriesUntilNextSample() {
        // nanoTime 起点可以是负数，不能把 0 当作上次已经输出的时间。
        AtomicLong clock = new AtomicLong(-1_000_000_000L);
        var throttle = new DiagnosticThrottle(1, clock::get);
        assertEquals(1, IntStream.range(0, 1000).parallel().filter(i -> throttle.sample() == 0).count());
        clock.set(-1);
        assertEquals(-1, throttle.sample());
        clock.set(0);
        assertEquals(1000, throttle.sample());
        clock.addAndGet(2_000_000_000L);
        assertEquals(0, throttle.sample());
    }
}
