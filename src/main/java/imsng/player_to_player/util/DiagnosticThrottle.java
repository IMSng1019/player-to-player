package imsng.player_to_player.util;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 同一类故障首次立即输出，持续发生时按间隔取样。只在发生事件时读取单调时钟，
 * 不启动定时任务，也不按区块、请求号等无界键存表。每个实例只统计一类事件。
 */
public final class DiagnosticThrottle {
    private final long intervalNanos;
    private final LongSupplier clock;
    private boolean started;
    private long previous;
    private long skipped;

    public DiagnosticThrottle(long seconds) {
        this(seconds, System::nanoTime);
    }

    DiagnosticThrottle(long seconds, LongSupplier clock) {
        if (seconds <= 0) throw new IllegalArgumentException("日志取样间隔必须为正数");
        this.intervalNanos = TimeUnit.SECONDS.toNanos(seconds);
        this.clock = clock;
    }

    /** 返回 -1 表示本次略过，否则为自上次输出以来略过的次数。锁外再格式化和写日志。 */
    public synchronized long sample() {
        long now = clock.getAsLong();
        if (started && now - previous < intervalNanos) {
            skipped++;
            return -1;
        }
        started = true;
        previous = now;
        long suppressed = skipped;
        skipped = 0;
        return suppressed;
    }
}
