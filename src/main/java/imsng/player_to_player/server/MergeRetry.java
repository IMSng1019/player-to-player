package imsng.player_to_player.server;

/**
 * 同一对组的连续失败历史，不保存旧连接、占用或检查点。只有实际开始过预同步才值得尝试
 * 双端冻结。连续失败期间最多冻结双方一次，之后以有上限的退避等待条件变化。
 */
record MergeRetry(long failedAt, int failures, boolean presyncFailed, boolean boundaryTried) {
    static MergeRetry after(MergeRetry previous, long now, boolean syncing, boolean boundary) {
        if (previous == null || previous.expired(now)) return new MergeRetry(now, 1, syncing, boundary);
        return new MergeRetry(now, Math.min(6, previous.failures + 1),
                syncing || previous.presyncFailed, boundary || previous.boundaryTried);
    }

    boolean useBoundary(boolean sourceSupports, boolean targetSupports) {
        return presyncFailed && !boundaryTried && sourceSupports && targetSupports;
    }

    long delayMillis() {
        return Math.min(60_000L, 3_000L << (failures - 1));
    }

    boolean cooling(long now) {
        return !expired(now) && now - failedAt < delayMillis();
    }

    boolean expired(long now) {
        return now < failedAt || now - failedAt >= 120_000L;
    }
}
