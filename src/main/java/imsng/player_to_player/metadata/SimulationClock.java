package imsng.player_to_player.metadata;

/**
 * 只估算中心 Time 与本组 Time 的差。即使组暂停或 TPS 不同也绝不改动运行中的
 * gameTime，否则已经插入本地队列的方块、流体计划刻将提前执行或被推迟。
 * 以同一份已应用快照的两端 tick 为采样点，不依赖玩家电脑的系统时间。
 */
final class SimulationClock {
    private static final long SAMPLE_INTERVAL = 20;
    private long lastCenter = -1;
    private volatile long offset;

    void reset() {
        lastCenter = -1;
        offset = 0;
    }

    /** 只有中心逻辑时钟真正推进才重新采样。离散提交经常重用上次采样的 Time。 */
    void sample(long center, long local) {
        if (center <= lastCenter || local < 0) return;
        lastCenter = center;
        long candidate = center - local;
        // 保留一个自然检查点周期的容差。短期队列延迟不能每秒给反复装卸的实体加减几 tick。
        long drift = candidate - offset;
        if (drift > SAMPLE_INTERVAL || drift < -SAMPLE_INTERVAL) offset = candidate;
    }

    long offset() {
        return offset;
    }
}
