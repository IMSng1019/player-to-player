package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.server.PearlLedger.Decision;
import imsng.player_to_player.server.PearlLedger.Entry;
import imsng.player_to_player.server.PearlLedger.Flight;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 珍珠的 UUID 在各组保持不变，每次跨界另分配一个 transferId。只有当前一跳的
 * 持有者能继续交接或回报落点，抛出者身份取自第一次交接，经后续各跳保持不变。
 * 来自不同 Netty 线程的消息与超时在 IO 池串行处理，落盘不阻塞网络和 MC 主线程。
 */
public final class PearlHandlers implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/pearl");
    private static final int MAX_PENDING = 4096;

    /** 仅保留请求号，不在服务端积压实体 NBT。 */
    private record Pending(UUID pearl, Flight next, ChunkKey key, ControlConnection source,
                           ControlConnection target, long requestId) {}

    private final GroupTable groups;
    private final ChunkRegistry registry;
    private final Function<UUID, ControlConnection> connections;
    private final Executor timeouts;
    private final Executor io;
    private final PearlLedger ledger;
    private final Map<UUID, Pending> pending = new HashMap<>();
    private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
    private boolean closed;

    private PearlHandlers(GroupTable groups, ChunkRegistry registry, PearlLedger ledger,
                          Function<UUID, ControlConnection> connections, Executor timeouts, Executor io) {
        this.groups = groups;
        this.registry = registry;
        this.ledger = ledger;
        this.connections = connections;
        this.timeouts = timeouts;
        this.io = io;
    }

    public static PearlHandlers register(HandlerRegistry reg, GroupTable groups, ChunkRegistry registry,
                                         Path registryDir, UUID world) {
        return register(reg, groups, registry, new PearlLedger(registryDir, world), HelloHandler::connectionOf,
                CompletableFuture.delayedExecutor(Protocol.REQUEST_TIMEOUT_MILLIS * 2 / 3, TimeUnit.MILLISECONDS),
                ThreadPools.io());
    }

    static PearlHandlers register(HandlerRegistry reg, GroupTable groups, ChunkRegistry registry, PearlLedger ledger,
                                  Function<UUID, ControlConnection> connections, Executor timeouts, Executor io) {
        PearlHandlers handlers = new PearlHandlers(groups, registry, ledger, connections, timeouts, io);
        reg.on(MessageType.PEARL_HANDOFF, (c, m) -> handlers.enqueue(() -> handlers.handleHandoff(c, m)));
        reg.on(MessageType.PEARL_LANDED, (c, m) -> handlers.enqueue(() -> handlers.handleLanded(c, m)));
        return handlers;
    }

    @FunctionalInterface
    private interface Task {
        void run() throws IOException;
    }

    private synchronized void enqueue(Task task) {
        if (closed) {
            return;
        }
        tail = tail.thenRunAsync(() -> {
            try {
                task.run();
            } catch (IOException | RuntimeException failure) {
                // 落盘失败时结果可能未知，绝不伪造否定应答。Worker 保留冻结标记并回查原事务。
                LOGGER.error("珍珠记录处理失败，保留原裁决等待复核", failure);
            }
        }, io);
    }

    @Override
    public void close() {
        CompletableFuture<Void> last;
        synchronized (this) {
            closed = true;
            last = tail;
        }
        // 已入队的消息先完成，之后到达的旧世界计时器不能再写文件。
        last.join();
        pending.clear();
    }

    private void handleHandoff(ControlConnection conn, ControlMessage msg) throws IOException {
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
        Pending current = pending.get(id);
        if (current != null && current.next.hop().equals(hop)) {
            if ("prepared".equals(phase) && current.target == conn) {
                boolean commit = j.has("accepted") && j.get("accepted").isJsonPrimitive()
                        && j.getAsJsonPrimitive("accepted").isBoolean() && j.get("accepted").getAsBoolean()
                        && validRoute(current.source, conn, current.key);
                finish(current, commit);
                reply(conn, msg.rid(), hop, commit, false);
            }
            // begin 重发、准备期间查询等都不能越过目标服的实际入场回执。
            return;
        }
        Entry entry = ledger.read(id);
        Flight prior = entry.flight();
        Decision decision = entry.decisions().get(hop);
        if (decision != null) {
            boolean active = prior != null && hop.equals(prior.hop());
            boolean restored = "status".equals(phase) && activePrimary(conn);
            if (restored && active && JsonUtil.getBoolean(j, "incoming", false)) {
                // 区块卸载后可能由新主端重载。交接号随实体 NBT 保存，恢复还必须核验
                // 真实区块或直接相邻的缓冲区，不能仅凭旧主端 ID 接管另一份存档。
                ChunkKey key = key(j);
                if (!prior.dimension().equals(key.dimension()) || !controls(sender, key)
                        || registry.isExitFrozen(sender)) {
                    return;
                }
                if (!sender.equals(prior.holder())) {
                    ledger.save(entry.withFlight(prior.heldBy(sender)));
                }
            }
            if (restored || sender.equals(decision.source()) || sender.equals(decision.target())) {
                boolean obsolete = decision.committed() ? !active
                        : prior != null && !prior.hop().equals(decision.previousHop());
                reply(conn, msg.rid(), hop, decision.committed(), entry.consumed() || obsolete);
            }
            return;
        }
        if (!"begin".equals(phase) || current != null || entry.consumed()) {
            reply(conn, msg.rid(), hop, false, entry.consumed());
            return;
        }
        UUID targetGroup = uuid(j, "targetGroupId");
        ControlConnection target = targetGroup == null ? null : connections.apply(targetGroup);
        String dimension = JsonUtil.getString(j, "dimension", "");
        ChunkKey key = key(j);
        UUID thrower = prior == null ? uuid(j, "throwerUuid") : prior.thrower();
        UUID life = prior == null ? uuid(j, "life") : prior.life();
        boolean validOwner = prior == null
                ? !j.has("previousHop") && thrower != null && sender.equals(groups.groupOf(thrower))
                : sender.equals(prior.holder()) && prior.hop().equals(uuid(j, "previousHop"))
                        && dimension.equals(prior.dimension());
        if (!validOwner || pending.size() >= MAX_PENDING || msg.binary().length == 0
                || msg.binary().length > 64 * 1024 || dimension.isBlank() || dimension.length() > 256
                || Math.abs((long) key.x()) > 1_875_000 || Math.abs((long) key.z()) > 1_875_000
                || target == null || !validRoute(conn, target, key)) {
            reply(conn, msg.rid(), hop, false, false);
            return;
        }

        Flight next = new Flight(thrower, life, dimension, targetGroup, hop);
        Pending transfer = new Pending(id, next, key, conn, target, msg.rid());
        // 投递前先持久化保守裁决。若在目标入场后、正式提交前宕机，双方查询都得到
        // false，目标丢弃尚未 tick 的副本，源端恢复。只有持久化提交成功才允许反转。
        entry.decisions().put(hop, new Decision(sender, targetGroup, prior == null ? null : prior.hop(), false));
        ledger.save(entry);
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
        timeouts.execute(() -> enqueue(() -> finish(transfer, false)));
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
    private void finish(Pending p, boolean commit) throws IOException {
        if (pending.remove(p.pearl, p)) {
            UUID hop = p.next.hop();
            if (commit) {
                Entry entry = ledger.read(p.pearl);
                Decision decision = entry.decisions().get(hop);
                if (decision == null || decision.committed() || entry.consumed()) {
                    throw new IOException("珍珠准备记录异常 " + p.pearl);
                }
                entry.decisions().put(hop, new Decision(decision.source(), decision.target(),
                        decision.previousHop(), true));
                ledger.save(entry.withFlight(p.next));
            }
            reply(p.source, p.requestId, hop, commit, false);
        }
    }

    private static void reply(ControlConnection conn, long rid, UUID hop, boolean committed, boolean retired) {
        JsonObject out = new JsonObject();
        out.addProperty(Protocol.RID_FIELD, rid);
        out.addProperty("phase", "result");
        out.addProperty("transferId", hop.toString());
        out.addProperty("handedOff", committed);
        out.addProperty("retired", retired);
        conn.send(ControlMessage.of(MessageType.PEARL_HANDOFF, out));
    }

    private void handleLanded(ControlConnection conn, ControlMessage msg) throws IOException {
        JsonObject j = msg.json();
        UUID id = uuid(j, "pearlId");
        if (id == null || !activePrimary(conn)) {
            return;
        }
        Entry entry = ledger.read(id);
        Flight flight = entry.flight();
        if (flight == null || pending.containsKey(id)
                || !flight.holder().equals(conn.peerId()) || !flight.hop().equals(uuid(j, "transferId"))
                || !flight.dimension().equals(JsonUtil.getString(j, "dimension", ""))) {
            return;
        }
        double x = JsonUtil.getDouble(j, "x", Double.NaN);
        double y = JsonUtil.getDouble(j, "y", Double.NaN);
        double z = JsonUtil.getDouble(j, "z", Double.NaN);
        if (!(Math.abs(x) <= 30_000_000 && Math.abs(z) <= 30_000_000 && Math.abs(y) <= 20_000_000)) {
            return; // 同时排除 NaN、无穷大和世界外坐标
        }
        // 回报必须仍在该组占用区或直接相邻缓冲区。持有过一颗珍珠不代表能任意指定玩家坐标。
        ChunkKey hitKey = new ChunkKey(flight.dimension(), (int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
        if (!controls(flight.holder(), hitKey)) {
            return;
        }
        // 已下线或死亡的抛出者也消费落点，重新上线不补传。发送前先写终态，
        // 使重启后迟到的落点和旧区块副本都不能再次造成传送和伤害。
        ledger.save(entry.landed());
        UUID group = groups.groupOf(flight.thrower());
        ControlConnection target = group == null ? null : connections.apply(group);
        if (target == null || !activePrimary(target)) {
            return;
        }
        JsonObject hit = new JsonObject();
        hit.addProperty("throwerUuid", flight.thrower().toString());
        if (flight.life() != null) {
            hit.addProperty("life", flight.life().toString());
        }
        hit.addProperty("dimension", flight.dimension());
        hit.addProperty("x", x);
        hit.addProperty("y", y);
        hit.addProperty("z", z);
        target.send(ControlMessage.of(MessageType.PEARL_LANDED, hit));
    }

    private static ChunkKey key(JsonObject j) {
        return new ChunkKey(JsonUtil.getString(j, "dimension", ""), JsonUtil.getInt(j, "x", Integer.MIN_VALUE),
                JsonUtil.getInt(j, "z", Integer.MIN_VALUE));
    }

    private boolean controls(UUID group, ChunkKey key) {
        UUID owner = registry.ownerOf(key);
        return owner != null ? owner.equals(group)
                : key.neighbors4().stream().anyMatch(k -> group.equals(registry.ownerOf(k)));
    }

    private static UUID uuid(JsonObject j, String key) {
        try {
            return UUID.fromString(JsonUtil.getString(j, key, ""));
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
