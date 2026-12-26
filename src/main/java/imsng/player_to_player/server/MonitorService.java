package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.monitor.MonitorSnapshot;
import imsng.player_to_player.monitor.MonitorSnapshot.Phase;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import imsng.player_to_player.util.TokenBucket;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 管理员按需拉取地图。普通玩家和未打开面板的玩家不订阅全服数据。控制入口校验物理
 * 登录与当前会话，服务器线程复核 OP，聚合和编码转后台，回复前再次复核。
 */
final class MonitorService {
    private static final class Limits {
        final TokenBucket rate = new TokenBucket(3, TimeUnit.MILLISECONDS.toNanos(300));
        boolean busy;
    }

    private MonitorService() { }

    static void register(HandlerRegistry handlers, MinecraftServer server, GroupTable groups,
                         PlayerTable players, ChunkRegistry chunks, ComputeTable computes,
                         DurableChunkJournal journal, MergeCoordinator merges,
                          Function<UUID, MonitorSnapshot.FrameStatus> progress) {
        Map<ControlConnection, Limits> limits = new WeakHashMap<>();
        List<String> dimensions = new ArrayList<>();
        for (var level : server.getAllLevels()) {
            var name = level.dimension().location().toString();
            if (name.length() <= 256 && dimensions.size() < 128) dimensions.add(name);
        }
        handlers.on(MessageType.MONITOR_SNAPSHOT, (conn, request) -> {
            if (!request.hasRid()) return;
            if (conn.peerId() == null || HelloHandler.connectionOf(conn.peerId()) != conn
                    || MonitorAccess.SERVER.profile(conn) == null) {
                reject(conn, request, "denied");
                return;
            }
            Limits limit;
            synchronized (limits) {
                limit = limits.computeIfAbsent(conn, ignored -> new Limits());
                if (limit.busy || !limit.rate.tryAcquire()) {
                    reject(conn, request, "busy");
                    return;
                }
                limit.busy = true;
            }
            server.execute(() -> {
                if (!allowed(server, conn)) {
                    synchronized (limits) { limit.busy = false; }
                    reject(conn, request, "denied");
                    return;
                }
                CompletableFuture.supplyAsync(() -> {
                    var view = JsonUtil.GSON.fromJson(request.json(), MonitorSnapshot.View.class);
                    if (!dimensions.contains(view.dimension())) throw new IllegalArgumentException("未知维度");
                    return snapshot(view, dimensions, groups, players, chunks, computes, journal, merges::phase, progress)
                            .reply(request);
                }, ThreadPools.io()).whenComplete((reply, failure) -> server.execute(() -> {
                    synchronized (limits) { limit.busy = false; }
                    if (!conn.isOpen()) return;
                    if (!allowed(server, conn)) reject(conn, request, "denied");
                    else if (failure != null) reject(conn, request, "unavailable");
                    else conn.send(reply);
                }));
            });
        });
    }

    private static boolean allowed(MinecraftServer server, ControlConnection conn) {
        return server.isSameThread() && conn.isOpen() && HelloHandler.connectionOf(conn.peerId()) == conn
                && MonitorAccess.SERVER.allowed(conn, server::getProfilePermissions);
    }

    private static void reject(ControlConnection conn, ControlMessage request, String code) {
        JsonObject out = new JsonObject();
        out.addProperty("accepted", false);
        out.addProperty("code", code);
        conn.send(request.reply(MessageType.MONITOR_SNAPSHOT, out, null));
    }

    /** 诊断允许读到相邻两次变更，绝不能反过来用本快照判断归属或驱动 Tick。 */
    static MonitorSnapshot snapshot(MonitorSnapshot.View view, List<String> dimensions, GroupTable groups,
                                    PlayerTable players, ChunkRegistry chunks, ComputeTable computes,
                                    DurableChunkJournal journal, Function<UUID, Phase> activity,
                                    Function<UUID, MonitorSnapshot.FrameStatus> progress) {
        var roster = players.snapshot();
        var nodes = groups.groupsSnapshot();
        var order = nodes.keySet().stream().sorted().toList();
        var numbers = new HashMap<UUID, Integer>();
        for (int i = 0; i < Math.min(order.size(), MonitorSnapshot.MAX_GROUPS); ++i)
            numbers.put(order.get(i), i + 1);
        var grid = new MonitorSnapshot.Grid();
        var counts = new HashMap<UUID, Integer>();
        chunks.visitClaims((key, group) -> {
            counts.merge(group, 1, Integer::sum);
            if (view.dimension().equals(key.dimension()))
                grid.owner(view.index(key.x(), key.z()), numbers.getOrDefault(group, MonitorSnapshot.OTHER));
        });
        for (var key : chunks.recentConflicts(view.dimension())) grid.conflict(view.index(key.x(), key.z()));
        var rows = new ArrayList<MonitorSnapshot.Group>();
        var markers = new ArrayList<MonitorSnapshot.Marker>();
        int connections = 0, relays = 0, pending = 0, transitions = 0;
        for (UUID id : order) {
            var info = nodes.get(id);
            var primary = roster.get(id);
            var load = computes.loadOf(id);
            if (load != null && !id.equals(load.groupId())) load = null;
            var score = computes.get(id);
            int direct = load == null ? 0 : load.direct();
            int relayed = load == null ? 0 : load.relayed();
            int waiting = load == null ? 0 : load.pendingChunks();
            if (load != null) for (var key : load.writes()) {
                if (view.dimension().equals(key.dimension()) && id.equals(chunks.ownerOf(key)))
                    grid.writing(view.index(key.x(), key.z()));
            }
            connections += direct;
            relays += relayed;
            pending += waiting;
            Phase phase = chunks.isExitFrozen(id) || load != null && load.frozen() ? Phase.FROZEN : activity.apply(id);
            if (phase != Phase.ACTIVE) ++transitions;
            Integer number = numbers.get(id);
            if (number == null) continue;
            int replicas = 0, warm = 0;
            for (UUID member : info.members()) {
                RuntimeLoad state = computes.loadOf(member);
                if (state != null && id.equals(state.groupId()) && !member.equals(id)) {
                    if (state.prewarmed()) ++warm;
                    replicas += state.replicaChunks();
                }
                var row = roster.get(member);
                if (row != null && row.positionKnown() && id.equals(row.groupId())
                        && view.dimension().equals(row.dimension()) && markers.size() < MonitorSnapshot.MAX_MARKERS) {
                    markers.add(new MonitorSnapshot.Marker(name(row), number, chunk(row.x()), chunk(row.z()), member.equals(id)));
                }
            }
            boolean located = primary != null && primary.positionKnown() && dimensions.contains(primary.dimension());
            rows.add(new MonitorSnapshot.Group(name(primary), info.members().size(), counts.getOrDefault(id, 0),
                    load == null ? -1 : load.tickMicros(), waiting, load == null ? -1 : load.rttMillis(),
                    score == null ? -1 : (int) Math.min(Integer.MAX_VALUE, Math.max(0, score.freeMemoryBytes() >> 20)),
                    direct, relayed, replicas, warm, Math.max(0, computes.rankOf(id)),
                    located ? primary.dimension() : null, located ? chunk(primary.x()) : 0,
                    located ? chunk(primary.z()) : 0, phase, progress.apply(id)));
        }
        var storage = journal.storageStats();
        var summary = new MonitorSnapshot.Summary(view, dimensions, roster.size(), nodes.size(), chunks.size(),
                connections, relays, pending, transitions, storage.segments(), storage.hotChunks(), storage.segmentBytes(),
                storage.outstandingExits() + storage.outstandingMerges(), rows, markers);
        return new MonitorSnapshot(summary, grid);
    }

    private static String name(PlayerTable.PlayerEntry entry) {
        String name = entry == null ? null : entry.playerName();
        return name != null && name.matches("[A-Za-z0-9_]{1,16}") ? name : "?";
    }

    private static int chunk(double value) {
        return Math.max(-MonitorSnapshot.MAX_COORD, Math.min(MonitorSnapshot.MAX_COORD, (int) Math.floor(value / 16)));
    }
}
