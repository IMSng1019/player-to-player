package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import imsng.player_to_player.mixin.DistanceManagerAccess;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * 组端接管中心临时演算的强加载列。清单只是对坐标的调度提示，区块仍经 ChunkMap 的
 * 申请、数据读取、身份校验链。只在本世界、该次移交、新鲜的权威 NBT 三者匹配后才还原票据。
 * 除了后台发布的已提交合并键，其余状态仅在服务器线程修改，不会跨世界残留。
 */
public final class IdleTicketClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/idle-tickets");
    private static final TicketType<ChunkPos> START_LOADING = TicketType.create(
            "player_to_player:idle_loading", Comparator.comparingLong((ChunkPos p) -> p.toLong()));
    private static final int MAX_LOADING = 32;
    /** 每轮只附加坐标，不发 NBT，不新增网络请求。 */
    public static final int REVIEW_LIMIT = 128;
    private static volatile IdleTicketClient current;
    private final MinecraftServer server;
    private final Map<String, ServerLevel> levels = new HashMap<>();
    private final ConcurrentLinkedQueue<ChunkKey> committed = new ConcurrentLinkedQueue<>();
    private final Assignments assignments = new Assignments();
    private final Set<ChunkKey> loading = new HashSet<>();
    private final Set<ChunkKey> observed = new HashSet<>();
    private final Map<ChunkKey, ChunkTickets.Snapshot> candidates = new HashMap<>();
    private final Map<ChunkKey, CompoundTag> closing = new HashMap<>();
    /** 仅在末位玩家离开、原版即将清除票据时填写，其他交接不改变连续性。 */
    private Set<ChunkKey> continuingAtExit;
    private CompletableFuture<ControlMessage> request;
    private ChunkClaimClient.InheritedReview reviewing;
    private int delay;
    private boolean initialList;
    private boolean stopping;

    private IdleTicketClient(MinecraftServer server) {
        this.server = server;
        for (ServerLevel level : server.getAllLevels()) {
            levels.put(level.dimension().location().toString(), level);
            // 组端跳过 prepareLevels，本机 data/chunks.dat 可能仍是上次退出前的副本。
            // 仅清理受管计算世界的旧引用，原版单人与中心世界从不进入这个入口。
            for (long packed : level.getForcedChunks().toLongArray()) {
                ChunkPos pos = new ChunkPos(packed);
                level.setChunkForced(pos.x, pos.z, false);
            }
        }
    }

    static void start(MinecraftServer server) {
        current = new IdleTicketClient(server);
    }

    static void stop(MinecraftServer server) {
        if (current != null && current.server == server) current = null;
    }

    /** 在计算世界主线程读取原版实时集合，不通过 getChunk 加载或补发任何票据。 */
    public static void registerQueries(imsng.player_to_player.netproto.HandlerRegistry handlers) {
        handlers.on(MessageType.FORCELOAD_QUERY, (conn, message) -> {
            var client = current;
            if (client == null) {
                conn.send(message.reply(MessageType.FORCELOAD_QUERY, new JsonObject(), null));
                return;
            }
            client.server.execute(() -> {
                String dimension = JsonUtil.getString(message.json(), "dimension", "");
                String group = JsonUtil.getString(message.json(), "groupId", "");
                var level = client.levels.get(dimension);
                var claims = GroupRuntime.claims();
                boolean ready = current == client && !client.stopping && client.initialList
                        && GroupRuntime.canSimulate() && !GroupRuntime.isExitDraining()
                        && level != null && claims != null && group.equals(String.valueOf(GroupRuntime.activeGroupId()))
                        && client.committed.isEmpty() && client.assignments.settled(dimension);
                var positions = new JsonArray();
                if (ready) {
                    var forced = level.getForcedChunks();
                    if (forced.size() > 65_536) ready = false;
                    else for (long packed : forced) {
                        if (!claims.isClaimed(key(level, new ChunkPos(packed)))) {
                            ready = false;
                            break;
                        }
                        positions.add(Long.toString(packed));
                    }
                }
                var out = new JsonObject();
                out.addProperty("ready", ready);
                if (ready) {
                    out.addProperty("dimension", dimension);
                    out.addProperty("groupId", group);
                    out.add("positions", positions);
                }
                conn.send(message.reply(MessageType.FORCELOAD_QUERY, out, null));
            });
        });
    }

    /** 重复轮询不会把传送门的剩余寿命一次次重置。新提交的 P2P 移交有独立的授权。 */
    static final class Assignments {
        private final Set<ChunkKey> pending = new LinkedHashSet<>();
        private final Set<ChunkKey> transferred = new HashSet<>();
        private final Set<ChunkKey> consumed = new HashSet<>();
        private Set<ChunkKey> forced = Set.of();

        void receive(Reply reply) {
            Set<ChunkKey> keys = reply.chunks();
            forced = reply.forced();
            consumed.retainAll(keys);
            pending.retainAll(keys);
            pending.addAll(transferred);
            for (ChunkKey key : keys) if (!consumed.contains(key)) pending.add(key);
        }

        void handoff(ChunkKey key) {
            transferred.add(key);
            consumed.remove(key);
            pending.add(key);
        }

        void complete(ChunkKey key) {
            pending.remove(key);
            transferred.remove(key);
            consumed.add(key);
        }

        boolean needs(ChunkKey key) { return pending.contains(key); }

        boolean settled(String dimension) {
            return pending.stream().noneMatch(key -> dimension.equals(key.dimension())
                    && (forced.contains(key) || transferred.contains(key)));
        }

        /** 旧世界的 data/chunks.dat 可能先于地形存在。这时只有中心显式授权的键能补强制票。 */
        ChunkTickets.Snapshot resolve(ChunkKey key, ChunkTickets.Snapshot snapshot) {
            if (!needs(key) || !forced.contains(key) || transferred.contains(key)) return snapshot;
            return new ChunkTickets.Snapshot(true, snapshot == null ? List.of() : snapshot.portals());
        }
    }

    private static ChunkKey key(ServerLevel level, ChunkPos pos) {
        return new ChunkKey(level.dimension().location().toString(), pos.x, pos.z);
    }

    /** 由已通过摘要校验的 COMMIT 调用。此处不访问维度或原版距离管理器。 */
    static void transferred(ChunkKey key, CompoundTag terrain) {
        IdleTicketClient client = current;
        if (client != null && ChunkTickets.read(new ChunkPos(key.x(), key.z()),
                terrain.getCompound(ChunkState.KEY)).active()) client.committed.add(key);
    }

    /** 区块可能先于清单抵达。只保留小型票据值，绝不持有整份地形或无条件重放。 */
    public static void install(ServerLevel level, ChunkPos pos, CompoundTag state) {
        IdleTicketClient client = current;
        if (client == null || client.server != level.getServer() || client.stopping) return;
        ChunkKey key = key(level, pos);
        ChunkTickets.Snapshot snapshot = ChunkTickets.read(pos, state);
        if (snapshot.active()) {
            client.observed.add(key);
            client.candidates.put(key, snapshot);
        } else {
            client.candidates.remove(key);
        }
    }

    public static void forget(ServerLevel level, long packed) {
        IdleTicketClient client = current;
        if (client == null || client.server != level.getServer()) return;
        ChunkKey key = key(level, new ChunkPos(packed));
        client.candidates.remove(key);
        client.observed.remove(key);
    }

    static void tick(MinecraftServer server) {
        IdleTicketClient client = current;
        if (client == null || client.server != server || client.stopping
                || GroupRuntime.isExitDraining() || GroupRuntime.isTickFrozen()) return;
        client.poll();
        for (ChunkKey key; (key = client.committed.poll()) != null; ) client.assignments.handoff(key);
        client.advance();
        ChunkClaimClient claims = GroupRuntime.claims();
        if (claims != null && GroupRuntime.canSimulate() && !LoginLoadGuard.isLoginPhase()
                && !server.getPlayerList().getPlayers().isEmpty()) {
            claims.reclaimUnusedInherited(client::unusedTerrain);
        }
    }

    /**
     * 只在维度 tick 结束后读现有表。任一 holder、原版/模组直接票据、交接中的预约或未确认写回
     * 都意味着该列可能继续被使用。这里绝不能调用 getChunk，否则清理本身会重新制造加载需求。
     */
    private boolean unusedTerrain(ChunkKey key) {
        ServerLevel level = levels.get(key.dimension());
        if (level == null || assignments.needs(key) || loading.contains(key)
                || observed.contains(key) || candidates.containsKey(key)) return false;
        long pos = ChunkPos.asLong(key.x(), key.z());
        var map = level.getChunkSource().chunkMap;
        var chunks = (ChunkMapSplitAccess) map;
        var tickets = (DistanceManagerAccess) map.getDistanceManager();
        if (chunks.player_to_player$updatingChunks().containsKey(pos)
                || chunks.player_to_player$pendingUnloads().containsKey(pos)
                || tickets.player_to_player$tickets().containsKey(pos)
                || level.getForcedChunks().contains(pos)) return false;
        var uploads = GroupRuntime.uploads();
        var unloads = GroupRuntime.preUnloads();
        return uploads != null && !uploads.hasUnacknowledged(key) && unloads != null && !unloads.isReleasing(key);
    }

    record Reply(Set<ChunkKey> chunks, Set<ChunkKey> forced) { }

    static Reply parse(ControlMessage reply) {
        if (reply.type() != MessageType.IDLE_TICKETS || JsonUtil.getBoolean(reply.json(), "retry", false))
            return null;
        Set<ChunkKey> chunks = keys(reply.json(), "chunks");
        Set<ChunkKey> forced = reply.json().has("forced") ? keys(reply.json(), "forced") : Set.of();
        if (!chunks.containsAll(forced)) throw new IllegalArgumentException("强加载票据不属于本次交回清单");
        return new Reply(chunks, forced);
    }

    private static Set<ChunkKey> keys(JsonObject json, String field) {
        Set<ChunkKey> result = new LinkedHashSet<>();
        for (var value : json.getAsJsonArray(field)) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
                throw new IllegalArgumentException("交回坐标必须为字符串");
            ChunkKey key = ChunkKey.parse(value.getAsString());
            if (!key.asString().equals(value.getAsString()) || Math.abs((long) key.x()) > 1_875_000
                    || Math.abs((long) key.z()) > 1_875_000)
                throw new IllegalArgumentException("交回坐标越界或格式不正确");
            result.add(key);
        }
        return result;
    }

    private void poll() {
        if (delay > 0) { delay--; return; }
        try {
            if (request == null) {
                var conn = GroupRuntime.conn();
                if (conn == null || !conn.isOpen()) return;
                JsonObject body = new JsonObject();
                body.addProperty("groupId", GroupRuntime.activeGroupId().toString());
                reviewing = GroupRuntime.claims().reviewInherited();
                if (reviewing != null) {
                    JsonArray keys = new JsonArray();
                    for (ChunkKey key : reviewing.keys()) keys.add(key.asString());
                    body.add("reviewInherited", keys);
                }
                request = conn.request(ControlMessage.of(MessageType.IDLE_TICKETS, body))
                        .copy().orTimeout(Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            }
            // 包括旧中心未注册该可选请求、网络超时的情况，永远不阻塞启动或世界 tick。
            if (!request.isDone()) return;
            ControlMessage reply = request.join();
            var keys = parse(reply);
            if (keys != null) {
                assignments.receive(keys);
                initialList = true;
                if (reviewing != null) {
                    // 老中心不会返回此字段，缺省空集将继续保留原占用且不重复询问。
                    Set<ChunkKey> confirmed = reply.json().has("idleTerrain")
                            ? keys(reply.json(), "idleTerrain") : Set.of();
                    if (java.util.Collections.disjoint(confirmed, keys.chunks())) {
                        GroupRuntime.claims().acceptInheritedReview(reviewing, confirmed);
                    }
                }
            }
            delay = reply.type() != MessageType.IDLE_TICKETS ? 200 : keys == null ? 10 : 40;
        } catch (RuntimeException error) {
            delay = 100;
            LOGGER.debug("中心票据清单暂不可用，稍后重试", error);
        } finally {
            if (delay != 0) {
                request = null;
                reviewing = null;
            }
        }
    }

    private void advance() {
        for (var it = loading.iterator(); it.hasNext(); ) {
            ChunkKey key = it.next();
            ServerLevel level = levels.get(key.dimension());
            ChunkPos pos = new ChunkPos(key.x(), key.z());
            var source = level.getChunkSource();
            if (assignments.needs(key)) {
                // 半径 0 只把中心列推进 FULL，不能在归属回复前启动实体演算或同步 getChunk。
                if (!GroupRuntime.claims().isClaimed(key) || source.getChunkNow(pos.x, pos.z) == null) continue;
                ChunkTickets.Snapshot snapshot = assignments.resolve(key, candidates.remove(key));
                if (snapshot != null) {
                    ChunkTickets.restore(level, pos, snapshot);
                    observed.add(key);
                }
                assignments.complete(key);
            }
            source.removeRegionTicket(START_LOADING, pos, 0, pos);
            it.remove();
        }
        for (ChunkKey key : assignments.pending) {
            if (loading.size() >= MAX_LOADING) break;
            ServerLevel level = levels.get(key.dimension());
            if (level == null || !loading.add(key)) continue;
            ChunkPos pos = new ChunkPos(key.x(), key.z());
            level.getChunkSource().addRegionTicket(START_LOADING, pos, 0, pos);
        }
    }

    /**
     * 必须早于原版 removeTicketsOnClosing。同一列的地形可能从未变脏，也要保存票据变动；
     * 已移除的 /forceload 和已到期的 PORTAL 也要送空状态，以清掉中心上一次存盘的标记。
     */
    static void captureExit(MinecraftServer server, ExitManifest manifest) {
        IdleTicketClient client = current;
        if (client == null || client.server != server || client.stopping) return;
        client.stopping = true;
        for (ServerLevel level : server.getAllLevels()) {
            for (ChunkPos pos : ChunkTickets.activePositions(level)) client.observed.add(key(level, pos));
        }
        client.observed.addAll(client.loading);
        for (ChunkKey key : client.observed) {
            if (!GroupRuntime.claims().isClaimed(key)) continue;
            ServerLevel level = client.levels.get(key.dimension());
            ChunkPos pos = new ChunkPos(key.x(), key.z());
            CompoundTag state = new CompoundTag();
            ChunkTickets.capture(level, pos, state);
            ChunkTickets.Snapshot pending = client.assignments.resolve(key, client.candidates.get(key));
            if (pending != null && !ChunkTickets.read(pos, state).active()) ChunkTickets.write(pos, state, pending);
            client.closing.put(key, state);
        }
        // 先汇齐各维度的票据，才能决定另一列是否属于仍在运行的机器。
        if (manifest.playerIds().size() == 1) client.continuingAtExit = retainedColumns(client.closing);
        for (var entry : client.closing.entrySet()) {
            ChunkKey key = entry.getKey();
            ServerLevel level = client.levels.get(key.dimension());
            ChunkPos pos = new ChunkPos(key.x(), key.z());
            CompoundTag state = entry.getValue();
            var chunk = level.getChunkSource().getChunkNow(pos.x, pos.z);
            if (chunk != null) {
                GroupRuntime.recordExitChunk(key, ChunkState.snapshot(level, chunk));
            } else {
                // 距离变化时 FULL holder 可能已撤出可见表，退出队列内仍有其最后一次快照。
                // 只在内存副本上修正票据，不同步 getChunk，也不为尚未生成的列伪造空区块。
                CompoundTag queued = GroupRuntime.uploads().latestUnacknowledged(key);
                if (queued != null && queued.contains(ChunkState.KEY, net.minecraft.nbt.Tag.TAG_COMPOUND)) {
                    ChunkTickets.preserve(state, queued.getCompound(ChunkState.KEY));
                    GroupRuntime.recordExitChunk(key, queued);
                }
            }
        }
    }

    /**
     * 原版 FORCED 是 ENTITY_TICKING 级，距 FULL 两层，PORTAL 为三层。票据按棋盘距离
     * 传播，包含对角线。仅判断哪些已有区块保留内存状态，不创建新票据也不扩大占用。
     */
    static Set<ChunkKey> retainedColumns(Map<ChunkKey, CompoundTag> tickets) {
        Set<ChunkKey> result = new HashSet<>();
        tickets.forEach((key, state) -> {
            var snapshot = ChunkTickets.read(new ChunkPos(key.x(), key.z()), state);
            if (!snapshot.active()) return;
            int radius = snapshot.portals().isEmpty() ? 2 : snapshot.portals().get(0).radius();
            for (int dx = -radius; dx <= radius; ++dx)
                for (int dz = -radius; dz <= radius; ++dz)
                    result.add(new ChunkKey(key.dimension(), key.x() + dx, key.z() + dz));
        });
        return result;
    }

    static boolean continues(ServerLevel level, ChunkPos pos) {
        var client = current;
        return client == null || client.server != level.getServer() || client.continuingAtExit == null
                || client.continuingAtExit.contains(key(level, pos));
    }

    /** 每一次保存都只替换票据子字段，保留停服末尾最新的实体、地形、POI 等变化。 */
    public static void preserve(ServerLevel level, ChunkPos pos, CompoundTag state) {
        IdleTicketClient client = current;
        if (client == null || client.server != level.getServer()) return;
        ChunkKey key = key(level, pos);
        CompoundTag before = client.closing.get(key);
        if (before != null) ChunkTickets.preserve(before, state);
        else if (ChunkTickets.read(pos, state).active()) client.observed.add(key);
        else {
            ChunkTickets.Snapshot pending = client.assignments.resolve(key, client.candidates.get(key));
            if (pending != null) ChunkTickets.write(pos, state, pending);
        }
    }
}
