package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.util.JsonUtil;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 珍珠的 UUID 在各组保持不变，每次跨界另分配一个 transferId。只有当前一跳的
 * 持有者能继续交接或回报落点，抛出者身份取自第一次交接，经后续各跳保持不变。
 * 所有状态转换在同一把锁内完成。锁内只查表、向异步队列写消息，不等网络或 MC 主线程。
 */
public final class PearlHandlers {
    private static final int MAX_PENDING = 4096;
    private static final int MAX_HISTORY = 32768;

    private record Flight(UUID thrower, UUID life, String dimension, UUID holder, UUID hop) {}

    /** 仅保留请求号，不在服务端积压实体 NBT。 */
    private record Pending(UUID pearl, Flight next, ChunkKey key, ControlConnection source,
                           ControlConnection target, long requestId) {}

    private record Decision(UUID pearl, UUID source, UUID target, boolean committed) {}

    private final GroupTable groups;
    private final ChunkRegistry registry;
    private final Function<UUID, ControlConnection> connections;
    private final Executor timeouts;
    private final Map<UUID, Pending> pending = new HashMap<>();
    private final Map<UUID, Flight> flights = new LinkedHashMap<>();
    private final Map<UUID, Decision> decisions = new LinkedHashMap<>();

    private PearlHandlers(GroupTable groups, ChunkRegistry registry,
                          Function<UUID, ControlConnection> connections, Executor timeouts) {
        this.groups = groups;
        this.registry = registry;
        this.connections = connections;
        this.timeouts = timeouts;
    }

    public static void register(HandlerRegistry reg, GroupTable groups, ChunkRegistry registry) {
        register(reg, groups, registry, HelloHandler::connectionOf,
                CompletableFuture.delayedExecutor(Protocol.REQUEST_TIMEOUT_MILLIS * 2 / 3, TimeUnit.MILLISECONDS));
    }

    static void register(HandlerRegistry reg, GroupTable groups, ChunkRegistry registry,
                         Function<UUID, ControlConnection> connections, Executor timeouts) {
        PearlHandlers handlers = new PearlHandlers(groups, registry, connections, timeouts);
        reg.on(MessageType.PEARL_HANDOFF, handlers::handleHandoff);
        reg.on(MessageType.PEARL_LANDED, handlers::handleLanded);
    }

    private synchronized void handleHandoff(ControlConnection conn, ControlMessage msg) {
        JsonObject j = msg.json();
        String phase = JsonUtil.getString(j, "phase", "");
        if (!msg.hasRid() || "result".equals(phase)) {
            return; // 迟到的应答不能再当作请求转发
        }
        UUID sender = conn.peerId();
        UUID id = uuid(j, "pearlId");
        UUID hop = uuid(j, "transferId");
        if (sender == null || connections.apply(sender) != conn || id == null || hop == null) {
            return;
        }
        Decision decision = decisions.get(hop);
        if (decision != null) {
            if (id.equals(decision.pearl)
                    && (sender.equals(decision.source) || sender.equals(decision.target))) {
                reply(conn, msg.rid(), hop, decision.committed);
            }
            return;
        }
        Pending current = pending.get(id);
        if ("prepared".equals(phase)) {
            // 目标 Worker 只有在其 MC 主线程 addFreshEntity 成功后才会答 true。
            // 再查一次会话与区块归属，阻止旧主端、已退出组或过期探测越过切换边界。
            if (current != null && current.target == conn && current.next.hop.equals(hop)) {
                boolean commit = j.has("accepted") && j.get("accepted").isJsonPrimitive()
                        && j.getAsJsonPrimitive("accepted").isBoolean() && j.get("accepted").getAsBoolean()
                        && validRoute(current.source, conn, current.key);
                finish(current, commit);
                reply(conn, msg.rid(), hop, commit);
            } else {
                reply(conn, msg.rid(), hop, false);
            }
            return;
        }
        if ("status".equals(phase)) {
            // 超时只查询原事务，绝不重新生成珍珠。仍在准备中的事务由超时回调裁决。
            if (current == null || !current.next.hop.equals(hop)) {
                Flight active = flights.get(id);
                reply(conn, msg.rid(), hop, active != null && hop.equals(active.hop));
            }
            return;
        }
        if (!"begin".equals(phase)) {
            return;
        }
        if (current != null) {
            if (!current.next.hop.equals(hop)) {
                reply(conn, msg.rid(), hop, false);
            }
            return; // 同一次 begin 重送时，不能再次投递或提前答复
        }
        UUID targetGroup = uuid(j, "targetGroupId");
        ControlConnection target = targetGroup == null ? null : connections.apply(targetGroup);
        String dimension = JsonUtil.getString(j, "dimension", "");
        ChunkKey key = new ChunkKey(dimension, JsonUtil.getInt(j, "x", Integer.MIN_VALUE),
                JsonUtil.getInt(j, "z", Integer.MIN_VALUE));
        Flight prior = flights.get(id);
        UUID thrower = prior == null ? uuid(j, "throwerUuid") : prior.thrower;
        UUID life = prior == null ? uuid(j, "life") : prior.life;
        boolean validOwner = prior == null
                ? !j.has("previousHop") && thrower != null && sender.equals(groups.groupOf(thrower))
                : sender.equals(prior.holder) && prior.hop.equals(uuid(j, "previousHop"))
                        && dimension.equals(prior.dimension);
        if (!validOwner || pending.size() >= MAX_PENDING || msg.binary().length == 0
                || msg.binary().length > 64 * 1024 || dimension.isBlank() || dimension.length() > 256
                || Math.abs((long) key.x()) > 1_875_000 || Math.abs((long) key.z()) > 1_875_000
                || target == null || !validRoute(conn, target, key)) {
            reply(conn, msg.rid(), hop, false);
            return;
        }

        Flight next = new Flight(thrower, life, dimension, targetGroup, hop);
        Pending transfer = new Pending(id, next, key, conn, target, msg.rid());
        pending.put(id, transfer);
        // 两条控制连接的 _rid 各自独立。只转交白名单字段，目标通过独立的 prepared 请求回执。
        JsonObject offer = new JsonObject();
        offer.addProperty("phase", "offer");
        offer.addProperty("pearlId", id.toString());
        offer.addProperty("transferId", hop.toString());
        offer.addProperty("targetGroupId", targetGroup.toString());
        offer.addProperty("dimension", dimension);
        offer.addProperty("x", key.x());
        offer.addProperty("z", key.z());
        timeouts.execute(() -> finish(transfer, false));
        target.send(ControlMessage.of(MessageType.PEARL_HANDOFF, offer, msg.binary()));
    }

    private boolean validRoute(ControlConnection source, ControlConnection target, ChunkKey key) {
        UUID from = source.peerId();
        UUID to = target.peerId();
        return activePrimary(source) && activePrimary(target) && !from.equals(to)
                && !registry.isExitFrozen(from) && !registry.isExitFrozen(to)
                && to.equals(registry.probe(key, from).blockingGroup());
    }

    private boolean activePrimary(ControlConnection conn) {
        UUID id = conn.peerId();
        return id != null && conn.isOpen() && connections.apply(id) == conn
                && id.equals(groups.primaryOf(id));
    }

    /** 超时与实际回执竞争时，只有首先摘掉 pending 的一方可以裁决。 */
    private synchronized void finish(Pending p, boolean commit) {
        if (pending.get(p.pearl) != p) {
            return;
        }
        pending.remove(p.pearl);
        if (commit) {
            remember(flights, p.pearl, p.next);
        }
        remember(decisions, p.next.hop, new Decision(p.pearl, p.source.peerId(), p.next.holder, commit));
        reply(p.source, p.requestId, p.next.hop, commit);
    }

    private static <T> void remember(Map<UUID, T> history, UUID id, T value) {
        history.remove(id);
        history.put(id, value);
        if (history.size() > MAX_HISTORY) {
            history.remove(history.keySet().iterator().next());
        }
    }

    private static void reply(ControlConnection conn, long rid, UUID hop, boolean committed) {
        JsonObject out = new JsonObject();
        out.addProperty(Protocol.RID_FIELD, rid);
        out.addProperty("phase", "result");
        out.addProperty("transferId", hop.toString());
        out.addProperty("handedOff", committed);
        conn.send(ControlMessage.of(MessageType.PEARL_HANDOFF, out));
    }

    private synchronized void handleLanded(ControlConnection conn, ControlMessage msg) {
        JsonObject j = msg.json();
        UUID id = uuid(j, "pearlId");
        Flight flight = flights.get(id);
        if (flight == null || pending.containsKey(id) || !activePrimary(conn)
                || !flight.holder.equals(conn.peerId()) || !flight.hop.equals(uuid(j, "transferId"))
                || !flight.dimension.equals(JsonUtil.getString(j, "dimension", ""))) {
            return;
        }
        double x = JsonUtil.getDouble(j, "x", Double.NaN);
        double y = JsonUtil.getDouble(j, "y", Double.NaN);
        double z = JsonUtil.getDouble(j, "z", Double.NaN);
        if (!(Math.abs(x) <= 30_000_000 && Math.abs(z) <= 30_000_000 && Math.abs(y) <= 20_000_000)) {
            return; // 同时排除 NaN、无穷大和世界外坐标
        }
        // 回报必须仍在该组占用区或直接相邻缓冲区。持有过一颗珍珠不代表能任意指定玩家坐标。
        ChunkKey hitKey = new ChunkKey(flight.dimension, (int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
        UUID owner = registry.ownerOf(hitKey);
        if (owner != null ? !owner.equals(flight.holder)
                : hitKey.neighbors4().stream().noneMatch(k -> flight.holder.equals(registry.ownerOf(k)))) {
            return;
        }
        flights.remove(id); // 落点只消费一次，重复帧不能二次扣血或传送
        UUID group = groups.groupOf(flight.thrower);
        ControlConnection target = group == null ? null : connections.apply(group);
        if (target == null || !activePrimary(target)) {
            return;
        }
        JsonObject hit = new JsonObject();
        hit.addProperty("throwerUuid", flight.thrower.toString());
        if (flight.life != null) {
            hit.addProperty("life", flight.life.toString());
        }
        hit.addProperty("dimension", flight.dimension);
        hit.addProperty("x", x);
        hit.addProperty("y", y);
        hit.addProperty("z", z);
        target.send(ControlMessage.of(MessageType.PEARL_LANDED, hit));
    }

    private static UUID uuid(JsonObject j, String key) {
        try {
            return UUID.fromString(JsonUtil.getString(j, key, ""));
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
