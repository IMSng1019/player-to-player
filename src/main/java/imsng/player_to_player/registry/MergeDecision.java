package imsng.player_to_player.registry;

import java.util.Objects;
import java.util.UUID;

/**
 * 中心服对一次归属交接的耐久决定。只记录主客户端及尾部摘要，查询结果不授予写权。
 * 区块与玩家的完整数据在世界 WAL 内，不能在查询时重新发布旧缓存。
 */
public record MergeDecision(UUID mergeId, UUID sourceId, UUID targetId, State state, String tailDigest) {
    public enum State { PENDING, COMMITTED, ABORTED }

    public MergeDecision {
        Objects.requireNonNull(mergeId);
        Objects.requireNonNull(sourceId);
        Objects.requireNonNull(targetId);
        Objects.requireNonNull(state);
        Objects.requireNonNull(tailDigest);
        if (sourceId.equals(targetId) || (state == State.COMMITTED
                ? !tailDigest.matches("[0-9a-f]{64}") : !tailDigest.isEmpty())) {
            throw new IllegalArgumentException("合并决定的主客户端或摘要无效");
        }
    }

    public static MergeDecision pending(UUID id, UUID source, UUID target) {
        return new MergeDecision(id, source, target, State.PENDING, "");
    }

    public MergeDecision commit(String digest) {
        return new MergeDecision(mergeId, sourceId, targetId, State.COMMITTED, digest);
    }

    public MergeDecision abort() {
        return new MergeDecision(mergeId, sourceId, targetId, State.ABORTED, "");
    }

    public boolean samePlan(MergeDecision other) {
        return other != null && mergeId.equals(other.mergeId)
                && sourceId.equals(other.sourceId) && targetId.equals(other.targetId);
    }
}
