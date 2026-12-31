package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.registry.SimulationLinks;
import imsng.player_to_player.registry.SimulationLinks.Edge;
import imsng.player_to_player.registry.SimulationLinks.Endpoint;
import imsng.player_to_player.registry.SplitRegion;
import imsng.player_to_player.util.JsonUtil;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 每次计算实例独立的依赖表。只在机器实际运行时续期，使用已演算刻计时，断网和冻结不
 * 消费宽限期。同步块只保护内存，不读取地形、不等待网络。占用检查只查并发集合。
 */
final class MachineLinks {
    static final int HOLD_TICKS = 100;
    private static final int HEARTBEAT = 20;
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger("player_to_player/machines");

    private static final class Observation {
        long lastTick = -1;
        UUID remote;
        boolean active;
    }
    /** 自动扫描的设备直到解绑才消失。显式 API 由模组续期，同一列并用两种来源时分别撤销。 */
    private static final class Membership {
        long expires;
        boolean bound;
    }
    private final Map<Edge, Observation> seen = new LinkedHashMap<>();
    private final Map<Endpoint, Membership> members = new LinkedHashMap<>();
    private boolean incomplete;
    private final UUID group;
    private final Predicate<ChunkKey> owned;
    private final Function<ControlMessage, CompletableFuture<ControlMessage>> send;
    private final BiConsumer<UUID, MergeContact> propose;
    private long tick, fullUntil, nextReport;
    private boolean inFlight, published, closed;

    MachineLinks(UUID group, Predicate<ChunkKey> owned,
                 Function<ControlMessage, CompletableFuture<ControlMessage>> send,
                 BiConsumer<UUID, MergeContact> propose) {
        this.group = group;
        this.owned = owned;
        this.send = send;
        this.propose = propose;
    }

    void observe(ChunkKey source, ChunkKey target) { record(source, target, true); }
    void sample(ChunkKey source, ChunkKey target) { record(source, target, false); }

    /** 单次查询是否加载并不能证明存在计算依赖。非直接访问需要不同演算刻重复命中。 */
    private synchronized void record(ChunkKey source, ChunkKey target, boolean actual) {
        if (closed || source.equals(target) || !owned.test(source)) return;
        var edge = new Edge(source, target);
        Observation usage = seen.get(edge);
        if (usage == null) {
            if (seen.size() >= SimulationLinks.LIMIT) {
                if (tick >= fullUntil) LOGGER.warn("[P2P-DIAG] event=dependency_overflow limit={} 暂停分离",
                        SimulationLinks.LIMIT);
                fullUntil = tick + HOLD_TICKS;
                return;
            }
            usage = new Observation();
            seen.put(edge, usage);
        }
        if (!usage.active && (actual || usage.lastTick >= 0 && usage.lastTick != tick)) {
            usage.active = true;
            if (seen.size() == 1) LOGGER.info("[P2P-DIAG] event=dependency_active from={} to={}",
                    source.asString(), target.asString());
        }
        usage.lastTick = tick;
    }

    /** 只处理此计算实例已经拥有的列。失去占用的成员不能复用旧身份。 */
    private Membership membership(Endpoint endpoint) {
        if (closed || !owned.test(endpoint.source())) return null;
        var entry = members.get(endpoint);
        if (entry == null && members.size() >= SimulationLinks.LIMIT) {
            if (tick >= fullUntil) LOGGER.warn("[P2P-DIAG] event=network_overflow limit={} 暂停分离", SimulationLinks.LIMIT);
            fullUntil = tick + HOLD_TICKS;
            return null;
        }
        return entry != null ? entry : members.computeIfAbsent(endpoint, ignored -> new Membership());
    }

    synchronized void observe(Endpoint endpoint) {
        var member = membership(endpoint);
        if (member != null) member.expires = tick + HOLD_TICKS;
    }

    /** 同一列可能有多台同频设备。先由扫描器去重后整体替换，避免一台卸载就拆散整条网络。 */
    synchronized void synchronizeNetworks(Set<Endpoint> current, boolean partial) {
        if (closed) return;
        incomplete = partial;
        members.entrySet().removeIf(entry -> {
            var item = entry.getValue();
            if (!current.contains(entry.getKey())) item.bound = false;
            return !item.bound && tick >= item.expires || !owned.test(entry.getKey().source());
        });
        for (var endpoint : current) {
            var member = membership(endpoint);
            if (member != null) member.bound = true;
        }
    }

    /** 仅确认被询问的这一端。挑战本身不能新增成员，也不会续期。 */
    synchronized boolean confirm(MergeContact check) {
        return !closed && check != null && check.network() != null
                && members.containsKey(new Endpoint(check.dependencyFrom(), check.network()))
                && owned.test(check.dependencyFrom()) && !owned.test(check.requested());
    }

    /** 生命周期回调先撤销本地证据。晚到的回包还会比较 Observation 对象身份，防止同坐标重领。 */
    synchronized void forget(ChunkKey key) {
        if (!members.isEmpty()) members.keySet().removeIf(endpoint -> endpoint.source().equals(key));
        if (!seen.isEmpty()) seen.keySet().removeIf(edge -> edge.source().equals(key) || edge.target().equals(key));
    }

    synchronized void close() {
        closed = true;
        seen.clear();
        members.clear();
        incomplete = false;
        fullUntil = 0;
    }

    private boolean bothOwned(Edge edge) {
        return seen.get(edge).active && owned.test(edge.source()) && owned.test(edge.target());
    }

    synchronized SimulationLinks local() {
        if (seen.isEmpty() && members.isEmpty() && !incomplete && tick >= fullUntil) return SimulationLinks.EMPTY;
        return new SimulationLinks(seen.keySet().stream().filter(this::bothOwned).toList(), incomplete || tick < fullUntil,
                members.keySet().stream().filter(member -> owned.test(member.source())).toList());
    }

    synchronized boolean preventsSplit(List<SplitRegion> regions, boolean reload) {
        if (incomplete || tick < fullUntil) return true;
        for (Edge edge : local().connections()) if (reload || edge.crosses(regions)) return true;
        return false;
    }

    /** 只交回仍待汇合的活跃边。当前端已经读到目标、源列已卸载或已停服时，拒绝沿用原建议。 */
    synchronized List<MergeContact> contacts(UUID owner) {
        return seen.entrySet().stream().filter(item -> owner.equals(item.getValue().remote)
                && owned.test(item.getKey().source()) && !owned.test(item.getKey().target()))
                .limit(MergeContact.MAX_CONTACTS).map(item -> item.getKey().contact()).toList();
    }

    void tick() {
        Map<Edge, Observation> sent;
        Map<Endpoint, Membership> reported;
        boolean full;
        synchronized (this) {
            if (closed) return;
            ++tick;
            if (!seen.isEmpty()) {
                seen.values().removeIf(item -> tick - item.lastTick >= HOLD_TICKS);
                if (seen.isEmpty()) LOGGER.info("[P2P-DIAG] event=dependency_idle group={}", group);
            }
            if (!members.isEmpty()) members.entrySet().removeIf(entry ->
                    !entry.getValue().bound && tick >= entry.getValue().expires || !owned.test(entry.getKey().source()));
            full = incomplete || tick < fullUntil;
            if (inFlight || tick < nextReport || seen.isEmpty() && members.isEmpty() && !full && !published) return;
            sent = new LinkedHashMap<>();
            seen.forEach((edge, item) -> { if (item.active) sent.put(edge, item); });
            if (sent.isEmpty() && members.isEmpty() && !full && !published) return;
            reported = new LinkedHashMap<>(members);
            inFlight = true;
            published = true;
            nextReport = tick + HEARTBEAT;
        }
        try {
            var body = new SimulationLinks(List.copyOf(sent.keySet()), full, List.copyOf(reported.keySet())).encode();
            send.apply(ControlMessage.of(MessageType.SIMULATION_LINKS, body))
                    .orTimeout(Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    .whenComplete((reply, failure) -> receive(sent, reported, full, reply, failure));
        } catch (RuntimeException failure) {
            receive(sent, reported, full, null, failure);
        }
    }

    private void receive(Map<Edge, Observation> sent, Map<Endpoint, Membership> reported, boolean full,
                         ControlMessage reply, Throwable failure) {
        var candidates = new LinkedHashMap<UUID, MergeContact>();
        try {
            if (failure != null || reply == null || reply.type() != MessageType.SIMULATION_LINKS
                    || !(reply.json().get("contacts") instanceof JsonArray rows) || rows.size() > MergeContact.MAX_CONTACTS)
                throw new IllegalArgumentException("中心未确认本次依赖报告");
            for (var row : rows) {
                var data = row.getAsJsonObject();
                var id = UUID.fromString(JsonUtil.getString(data, "targetGroupId", ""));
                var contact = MergeContact.fromRequest(data);
                if (id.equals(group) || contact.dependencyFrom() == null
                        || (contact.network() == null
                            ? !sent.containsKey(new Edge(contact.dependencyFrom(), contact.requested()))
                            : !reported.containsKey(new Endpoint(contact.dependencyFrom(), contact.network()))))
                    throw new IllegalArgumentException("未上报的依赖端点");
                candidates.putIfAbsent(id, contact);
            }
        } catch (RuntimeException invalid) {
            synchronized (this) {
                inFlight = false;
                seen.values().forEach(item -> item.remote = null);
            }
            LOGGER.debug("本次计算依赖没有有效确认，下轮重报", invalid);
            return;
        }
        synchronized (this) {
            if (closed) return;
            inFlight = false;
            published = full || !sent.isEmpty() || !reported.isEmpty();
            seen.values().forEach(item -> item.remote = null);
            candidates.entrySet().removeIf(item -> {
                MergeContact contact = item.getValue();
                if (contact.network() != null) {
                    var member = new Endpoint(contact.dependencyFrom(), contact.network());
                    return reported.get(member) != members.get(member) || !confirm(contact);
                }
                Edge edge = new Edge(contact.dependencyFrom(), contact.requested());
                Observation observation = sent.get(edge);
                if (seen.get(edge) != observation || !owned.test(edge.source()) || owned.test(edge.target())) return true;
                observation.remote = item.getKey();
                return false;
            });
        }
        // 连接切换和合并计划仍走原有双端准备、即时复核、预同步和耐久提交。
        candidates.forEach(propose);
    }
}
