package imsng.player_to_player.compute;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端算力表：汇总所有在线客户端上报的 {@link ComputeScore}，选主时据此排序。
 * <p>
 * 规范出处：player_to_player-prompt.txt "算力表：显示符合剩余内存大小的玩家电脑的算力
 * 取决于CPU的单核能力"、"算力分配：……算力最高的为主客户端……同时成为主客户段还有一个
 * 条件为目前剩余的内存大小 服务端可以设定剩余的内存大小 默认为0.5GB"；
 * DESIGN.md 第 6 节 "服务端 ComputeTable 汇总所有在线客户端评分，合并/加入世界时据此选主"。
 * <p>
 * <b>线程模型</b>：条目上报来自 Netty 事件循环（{@link ComputeHandlers}），
 * 选主查询可能来自任意后台线程 —— 全部操作基于 ConcurrentHashMap 单键原子读写，无需外部锁。
 * selectPrimary 遍历期间的并发修改是可接受的弱一致（选主本身就是基于"当时快照"的决策）。
 */
public final class ComputeTable {

    private static final long STALE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
    private record Row(ComputeScore score, RuntimeLoad load, long reported) {
        boolean stale(long now) { return load != null && now - reported > STALE_NANOS; }
        long rank() { return load == null ? score.rankScore() : load.adjusted(score.rankScore()); }
    }

    // 初始 HELLO 可以只有静态分。接到动态报告后将内存、负载和时间一次性发布，
    // 同一轮选举不能先使用旧内存过滤再用新负载排序。
    private final Map<UUID, Row> scores = new ConcurrentHashMap<>();
    private final java.util.function.LongSupplier clock;

    public ComputeTable() { this(System::nanoTime); }

    ComputeTable(java.util.function.LongSupplier clock) { this.clock = clock; }

    public void report(UUID clientId, ComputeScore score) { update(clientId, score, null); }

    public void update(UUID clientId, ComputeScore score, RuntimeLoad load) {
        if (clientId != null && score != null) scores.put(clientId, new Row(score, load, clock.getAsLong()));
    }

    public ComputeScore get(UUID clientId) {
        Row row = clientId == null ? null : scores.get(clientId);
        return row == null ? null : row.score();
    }

    /** 超过四个上报周期即过期，管理界面和异常接管不得沿用上一次的就绪状态。 */
    public RuntimeLoad loadOf(UUID clientId) {
        Row row = clientId == null ? null : scores.get(clientId);
        return row == null || row.stale(clock.getAsLong()) ? null : row.load();
    }

    public long rankOf(UUID clientId) {
        Row row = clientId == null ? null : scores.get(clientId);
        return row == null ? Long.MIN_VALUE : row.rank();
    }

    public void remove(UUID clientId) {
        if (clientId != null) scores.remove(clientId);
    }

    /** 主动抢主比强制交接更保守，接近的跑分不足以让整个稳定组重新登录。 */
    public boolean shouldReplace(UUID challenger, UUID incumbent, long minFree, int marginPercent) {
        long now = clock.getAsLong();
        Row next = scores.get(challenger);
        if (next == null || next.stale(now) || !next.score().meetsMemoryRequirement(minFree)) return false;
        Row current = scores.get(incumbent);
        if (current == null || current.stale(now) || !current.score().meetsMemoryRequirement(minFree)) return true;
        return better(next, challenger, current, incumbent, now)
                && (marginPercent <= 0 || exceedsMargin(next.rank(), current.rank(), marginPercent));
    }

    /** 比较非负整数分数。拆开商和余数避免长整型溢出，恰好达到门槛不能算作超过。 */
    private static boolean exceedsMargin(long challenger, long incumbent, int marginPercent) {
        int percent = Math.min(100, Math.max(0, marginPercent));
        return challenger - incumbent > incumbent / 100 * percent + incumbent % 100 * percent / 100;
    }

    /**
     * 选定预取接收者和异常接管者共用这一排序。只选同组仍有实时采样、允许接管且内存达标的副端。
     * 先取得本轮最高分，再统一比较差距，避免逐对比较产生非传递的结果。门槛内依次偏好已启动
     * 的 JVM、有本组快照的副端和当前复制接收者。关闭优势门槛后，沿用分数和 UUID 决胜。
     * 这里只决定准备顺序，成员、写入任期和存档检查仍由实际交接事务负责。
     */
    public UUID selectRecovery(UUID source, Collection<UUID> candidates, long minFree,
                               int marginPercent, UUID incumbent) {
        if (source == null || candidates == null || candidates.isEmpty()) return null;
        long now = clock.getAsLong();
        Map<UUID, Row> eligible = new java.util.HashMap<>();
        long highest = 0;
        for (UUID id : candidates) {
            if (id == null || source.equals(id)) continue;
            Row row = scores.get(id);
            if (row == null || row.stale(now) || !row.score().meetsMemoryRequirement(minFree)) continue;
            RuntimeLoad load = row.load();
            if (load == null || !source.equals(load.groupId()) || load.frozen() || !load.recoveryReady()) continue;
            eligible.put(id, row);
            highest = Math.max(highest, row.rank());
        }
        UUID best = null;
        Row bestRow = null;
        int bestReadiness = -1;
        for (var entry : eligible.entrySet()) {
            Row row = entry.getValue();
            if (exceedsMargin(highest, row.rank(), marginPercent)) continue;
            UUID id = entry.getKey();
            RuntimeLoad load = row.load();
            int readiness = 0;
            if (marginPercent > 0) {
                if (load.prewarmed()) readiness += 4;
                if (load.replication() && load.replicaChunks() > 0 && load.replicaBytes() > 0) readiness += 2;
                if (id.equals(incumbent)) ++readiness;
            }
            if (readiness > bestReadiness || readiness == bestReadiness && better(row, id, bestRow, best, now)) {
                best = id;
                bestRow = row;
                bestReadiness = readiness;
            }
        }
        return best;
    }

    /**
     * 选主结果（把"选出了谁"与"是不是降级选出"分开表达，调用方据此决定日志与后续策略）。
     *
     * @param clientId      选中的客户端（必然非 null）
     * @param memoryRelaxed true = 候选里<b>没有任何人</b>达到内存门槛，属于放宽门槛的
     *                      "降级选出"：规范"同时成为主客户段还有一个条件为目前剩余的内存大小"
     *                      在此让位于"算力最高的为主客户端" —— 宁可让内存吃紧的机器当主，
     *                      也不能让区块无人 tick；调用方应记 warn 并在策略上区别对待
     *                      （例如加入世界的"更强才接管"比较不应把降级结果当作"更强"）。
     */
    public record Selection(UUID clientId, boolean memoryRelaxed) {
        public Selection {
            if (clientId == null) {
                throw new IllegalArgumentException("clientId 不能为 null");
            }
        }
    }

    /**
     * 正常候选必须有算力报告、足够内存且未失去动态采样。必须交接而全员不满足时，
     * 优先选择仍在上报的候选，最后按 UUID 稳定决胜。异常接管不能使用放宽结果。
     */
    public Selection selectPrimaryOrRelaxed(Collection<UUID> candidates, long minFreeMemoryBytes) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        long now = clock.getAsLong();
        UUID bestAny = null;
        Row bestAnyScore = null;
        UUID bestEligible = null;
        Row bestEligibleScore = null;
        for (UUID candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            Row score = scores.get(candidate);
            if (score == null) {
                continue; // 未上报算力：无资格（没有可比的分，不参与降级）
            }
            if (better(score, candidate, bestAnyScore, bestAny, now)) {
                bestAny = candidate;
                bestAnyScore = score;
            }
            if (!score.stale(now) && score.score().meetsMemoryRequirement(minFreeMemoryBytes)
                    && better(score, candidate, bestEligibleScore, bestEligible, now)) {
                bestEligible = candidate;
                bestEligibleScore = score;
            }
        }
        if (bestEligible != null) {
            return new Selection(bestEligible, false);
        }
        // 无人达标：降级选出算力最高者（规范"算力最高的为主客户端"优先于内存门槛）
        return bestAny != null ? new Selection(bestAny, true) : null;
    }

    /**
     * 兼容入口：只关心"选出谁"、不关心是否降级的调用方使用
     * （等价于 {@code selectPrimaryOrRelaxed(...).clientId()}，语义与降级兜底前不同：
     * 内存全员不达标时不再返回 null，而是返回算力最高者）。
     */
    public UUID selectPrimary(Collection<UUID> candidates, long minFreeMemoryBytes) {
        Selection selection = selectPrimaryOrRelaxed(candidates, minFreeMemoryBytes);
        return selection != null ? selection.clientId() : null;
    }

    private static boolean better(Row score, UUID clientId, Row current, UUID incumbent, long now) {
        if (current == null || incumbent == null) return true;
        if (score.stale(now) != current.stale(now)) return !score.stale(now);
        if (score.rank() != current.rank()) return score.rank() > current.rank();
        return clientId.compareTo(incumbent) < 0;
    }

    public Map<UUID, ComputeScore> snapshot() {
        Map<UUID, ComputeScore> result = new java.util.HashMap<>();
        scores.forEach((key, row) -> result.put(key, row.score()));
        return Map.copyOf(result);
    }
}
