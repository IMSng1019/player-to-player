package imsng.player_to_player.registry;

import imsng.player_to_player.registry.ChunkRegistry.ClaimInfo;
import imsng.player_to_player.registry.SimulationLinks.Edge;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 仅在中心的 claimLock 内操作。依赖是短期观察证据，不能当作占用、写权或持久化票据。
 * 计算端消失后不依赖最后一封撤销包。会话、组、两端任意一次释放重领都会使旧证据失效。
 */
final class DependencyEvidence {
    static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_GROUPS = 1024;
    private static final int MAX_EDGES = 16_384;
    private record Pair(ClaimInfo source, ClaimInfo target) {
        boolean current(Edge edge, Map<ChunkKey, ClaimInfo> claims) {
            return claims.get(edge.source()) == source && claims.get(edge.target()) == target;
        }
    }

    private record Report(BooleanSupplier authority, long received, Map<Edge, Pair> pairs, boolean saturated) {
        boolean current(long now) { return now - received < TTL_NANOS && authority.getAsBoolean(); }
    }

    private final Map<UUID, Report> reports = new HashMap<>();
    private int count;
    private long lastPurge;

    /** 全组交权或完成退出即解除引用，不等待下一个在线组的心跳。 */
    void discard(UUID group) {
        Report removed = reports.remove(group);
        if (removed != null) count -= removed.pairs().size();
    }

    /** 以完整新清单替换旧清单。只保留两端已有真实占用且源确属本组的记录，绝不隐式加载。 */
    Map<UUID, MergeContact> update(UUID group, SimulationLinks links, BooleanSupplier authority,
                                   Map<ChunkKey, ClaimInfo> claims, long now) {
        if (!authority.getAsBoolean()) throw new IllegalStateException("计算组或会话已过期");
        if (lastPurge == 0 || now - lastPurge >= TimeUnit.SECONDS.toNanos(5) || reports.size() >= MAX_GROUPS) {
            reports.values().removeIf(report -> !report.current(now));
            count = reports.values().stream().mapToInt(r -> r.pairs().size()).sum();
            lastPurge = now;
        }
        discard(group);
        if (links.edges().isEmpty() && !links.saturated()) return Map.of();
        if (reports.size() >= MAX_GROUPS) throw new IllegalStateException("计算依赖组数达到上限");
        Map<Edge, Pair> pairs = new HashMap<>();
        Map<UUID, MergeContact> contacts = new LinkedHashMap<>();
        boolean full = links.saturated();
        for (Edge edge : links.edges()) {
            ClaimInfo source = claims.get(edge.source()), target = claims.get(edge.target());
            if (source == null || !group.equals(source.groupId()) || target == null) continue;
            if (count + pairs.size() >= MAX_EDGES) {
                full = true; // 宁可保留原组，也不能把不完整的报告解读为没有依赖。
                break;
            }
            pairs.put(edge, new Pair(source, target));
            if (!target.groupId().equals(group) && contacts.size() < MergeContact.MAX_CONTACTS)
                contacts.putIfAbsent(target.groupId(), edge.contact());
        }
        if (full || !pairs.isEmpty()) {
            count += pairs.size();
            reports.put(group, new Report(authority, now, pairs, full));
        }
        return contacts;
    }

    boolean verifies(UUID from, UUID other, MergeContact contact, Map<ChunkKey, ClaimInfo> claims, long now) {
        Report report = reports.get(from);
        if (report == null || !report.current(now) || !contact.requested().equals(contact.blocker())) return false;
        var edge = new Edge(contact.dependencyFrom(), contact.requested());
        Pair pair = report.pairs().get(edge);
        return pair != null && other.equals(pair.target().groupId()) && pair.current(edge, claims);
    }

    boolean preventsSplit(UUID group, List<SplitRegion> regions, boolean reloadSource,
                          Map<ChunkKey, ClaimInfo> claims, long now) {
        Report report = reports.get(group);
        if (report == null || !report.current(now)) return false;
        if (report.saturated()) return true;
        for (var entry : report.pairs().entrySet()) {
            Pair pair = entry.getValue();
            // 全组重新登录时两侧都在预约内，无法用预约矩形证明重载后仍在同一侧。
            if (group.equals(pair.target().groupId()) && pair.current(entry.getKey(), claims)
                    && (reloadSource || entry.getKey().crosses(regions))) return true;
        }
        return false;
    }
}
