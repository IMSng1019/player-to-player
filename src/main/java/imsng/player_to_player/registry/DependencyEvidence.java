package imsng.player_to_player.registry;

import imsng.player_to_player.registry.ChunkRegistry.ClaimInfo;
import imsng.player_to_player.registry.SimulationLinks.Edge;
import imsng.player_to_player.registry.SimulationLinks.Endpoint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

    /** 仅连续持有同一列且从未撤销的设备保留对象身份，不能用同名重建的设备回答旧挑战。 */
    private record Member(ClaimInfo claim) { }

    private record Report(BooleanSupplier authority, long received, Map<Edge, Pair> pairs,
                          Map<Endpoint, Member> members, Map<String, List<ChunkKey>> byNetwork, boolean saturated) {
        boolean current(long now) { return now - received < TTL_NANOS && authority.getAsBoolean(); }
        int size() { return pairs.size() + members.size(); }

        boolean stillOwns(ChunkKey key, String network, Map<ChunkKey, ClaimInfo> claims) {
            Member saved = members.get(new Endpoint(key, network));
            return saved != null && saved.claim() == claims.get(key);
        }
    }

    private final Map<UUID, Report> reports = new HashMap<>();
    /** 摘要只在当前世界的短期索引中出现。中心不把跨组端点全表广播给任一计算端。 */
    private final Map<String, LinkedHashSet<UUID>> participants = new HashMap<>();
    private int count;
    private long lastPurge;

    /** 全组交权或完成退出即解除引用，不等待下一个在线组的心跳。 */
    void discard(UUID group) {
        Report removed = reports.remove(group);
        if (removed == null) return;
        count -= removed.size();
        for (String network : removed.byNetwork().keySet()) {
            var owners = participants.get(network);
            owners.remove(group);
            if (owners.isEmpty()) participants.remove(network);
        }
    }

    /** 以完整新清单替换旧清单。只保留两端已有真实占用且源确属本组的记录，绝不隐式加载。 */
    Map<UUID, MergeContact> update(UUID group, SimulationLinks links, BooleanSupplier authority,
                                   Map<ChunkKey, ClaimInfo> claims, long now) {
        if (!authority.getAsBoolean()) throw new IllegalStateException("计算组或会话已过期");
        if (lastPurge == 0 || now - lastPurge >= TimeUnit.SECONDS.toNanos(5) || reports.size() >= MAX_GROUPS) {
            reports.entrySet().stream().filter(entry -> !entry.getValue().current(now))
                    .map(Map.Entry::getKey).toList().forEach(this::discard);
            lastPurge = now;
        }
        Report previous = reports.get(group);
        if (previous != null && !previous.current(now)) previous = null;
        discard(group);
        if (links.edges().isEmpty() && links.networks().isEmpty() && !links.saturated()) return Map.of();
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
        var members = new LinkedHashMap<Endpoint, Member>();
        var byNetwork = new LinkedHashMap<String, List<ChunkKey>>();
        for (Endpoint endpoint : links.networks()) {
            var source = claims.get(endpoint.source());
            if (source == null || !group.equals(source.groupId())) continue;
            if (count + pairs.size() + members.size() >= MAX_EDGES) {
                full = true;
                break;
            }
            var saved = previous == null ? null : previous.members().get(endpoint);
            members.put(endpoint, saved != null && saved.claim() == source ? saved : new Member(source));
            byNetwork.computeIfAbsent(endpoint.network(), ignored -> new ArrayList<>()).add(endpoint.source());
        }
        if (full || !pairs.isEmpty() || !members.isEmpty()) {
            var report = new Report(authority, now, pairs, members, byNetwork, full);
            count += report.size();
            reports.put(group, report);
            for (var entry : byNetwork.entrySet()) {
                String network = entry.getKey();
                var owners = participants.computeIfAbsent(network, ignored -> new LinkedHashSet<>());
                // 每个网络每次只建议一条边。三组以上逐对汇合，避免 k 台同时向其余 k-1 台发起迁移。
                if (contacts.size() < MergeContact.MAX_CONTACTS) {
                    for (UUID other : owners) {
                        Report remote = reports.get(other);
                        if (remote == null || !remote.current(now)) continue;
                        ChunkKey target = remote.byNetwork().get(network).stream()
                                .filter(key -> remote.stillOwns(key, network, claims)).findFirst().orElse(null);
                        if (target == null) continue;
                        contacts.putIfAbsent(other, new MergeContact(target, target, entry.getValue().get(0), network));
                        break;
                    }
                }
                owners.add(group);
            }
        }
        return contacts;
    }

    /** 生成仅在 claimLock 内使用的复核条件。只引用两个小对象，不延长整份报告和连接的寿命。 */
    BooleanSupplier continuous(UUID from, UUID other, MergeContact contact) {
        var local = new Endpoint(contact.dependencyFrom(), contact.network());
        var remote = new Endpoint(contact.requested(), contact.network());
        Member initialLocal = member(from, local), initialRemote = member(other, remote);
        return () -> initialLocal != null && initialRemote != null && member(from, local) == initialLocal
                && member(other, remote) == initialRemote;
    }

    private Member member(UUID group, Endpoint endpoint) {
        var report = reports.get(group);
        return report == null ? null : report.members().get(endpoint);
    }

    boolean verifies(UUID from, UUID other, MergeContact contact, Map<ChunkKey, ClaimInfo> claims, long now) {
        Report report = reports.get(from);
        if (report == null || !report.current(now) || !contact.requested().equals(contact.blocker())) return false;
        if (contact.network() != null) {
            Report remote = reports.get(other);
            return remote != null && remote.current(now)
                    && report.stillOwns(contact.dependencyFrom(), contact.network(), claims)
                    && remote.stillOwns(contact.requested(), contact.network(), claims);
        }
        var edge = new Edge(contact.dependencyFrom(), contact.requested());
        Pair pair = report.pairs().get(edge);
        return pair != null && other.equals(pair.target().groupId()) && pair.current(edge, claims);
    }

    boolean preventsSplit(UUID group, List<SplitRegion> regions, boolean reloadSource,
                          Map<ChunkKey, ClaimInfo> claims, long now) {
        Report report = reports.get(group);
        if (report == null || !report.current(now)) return false;
        if (report.saturated()) return true;
        for (var network : report.byNetwork().entrySet()) {
            ChunkKey first = null;
            for (var key : network.getValue()) {
                if (!report.stillOwns(key, network.getKey(), claims)) continue;
                if (first == null) first = key;
                else if (reloadSource || new Edge(first, key).crosses(regions)) return true;
            }
        }
        for (var entry : report.pairs().entrySet()) {
            Pair pair = entry.getValue();
            // 全组重新登录时两侧都在预约内，无法用预约矩形证明重载后仍在同一侧。
            if (group.equals(pair.target().groupId()) && pair.current(entry.getKey(), claims)
                    && (reloadSource || entry.getKey().crosses(regions))) return true;
        }
        return false;
    }
}
