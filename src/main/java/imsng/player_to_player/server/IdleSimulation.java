package imsng.player_to_player.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ChunkTickets;
import imsng.player_to_player.group.ChunkUploadService;
import imsng.player_to_player.group.EntityColumnCache;
import imsng.player_to_player.group.IdleTicketClient;
import imsng.player_to_player.metadata.MetadataService;
import imsng.player_to_player.mixin.ChunkMapAccess;
import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import imsng.player_to_player.mixin.EntityManagerAccess;
import imsng.player_to_player.mixin.LevelStateAccess;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * 最后一组退出后才可运行的原版专用服模拟。中心没有伪造的玩家或组，所有维度共用
 * 一次独占许可，传送门可以在 tick 中自然产生另一维度的票据。恢复、冻结和撤票在
 * 主线程执行。压缩和刷盘移到 I/O 线程，提交完成前任何新组都拿不到写权限。
 */
public final class IdleSimulation {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/idle");
    private static volatile IdleSimulation current;

    private final MinecraftServer server;
    private final ChunkRegistry registry;
    private final PlayerTable players;
    private final GroupTable groups;
    private final DurableChunkJournal journal;
    private final ChunkDataHandlers data;
    private final IdleTicketIndex index;
    private final EnvironmentSnapshotManager environments;
    private final boolean simulateWhenEmpty;
    private boolean reportedMismatch;
    private final Map<String, ServerLevel> levels = new HashMap<>();
    private final List<ChunkTickets.Lease> leases = new ArrayList<>();
    private final Map<ChunkKey, CompoundTag> pending = new HashMap<>();
    private Map<ChunkKey, CompoundTag> writing = Map.of();
    private CompletableFuture<Void> write;
    // 对冻结时尚未完成生成的区块只记票据。等待原版卸载补齐地形，或修正已有 WAL 上的票据。
    private final Map<ChunkKey, CompoundTag> frozenTickets = new HashMap<>();
    private CompletableFuture<Void> ticketWrite;
    private final Set<ChunkKey> frozen = new HashSet<>();
    private enum Phase { INACTIVE, RUNNING, DRAINING }
    private volatile Phase phase = Phase.INACTIVE;
    private int ticks;
    private int retry;

    private IdleSimulation(MinecraftServer server, ChunkRegistry registry, PlayerTable players,
                           GroupTable groups, DurableChunkJournal journal, ChunkDataHandlers data,
                           EnvironmentSnapshotManager environments) {
        this.server = server;
        this.registry = registry;
        this.players = players;
        this.groups = groups;
        this.journal = journal;
        this.data = data;
        this.index = new IdleTicketIndex(server, journal);
        this.environments = environments;
        this.simulateWhenEmpty = NodeContext.get().config().simulateWhenEmpty;
        // 与 ServerLevelMixin 的挂起条件一致。只有实际初始化了中心接管服务的维度才绑定，
        // 原版服务端、代理和独立计算 JVM 都不会在加载模组时被全局拦截。
        var context = NodeContext.get();
        boolean suspended = context.isServer() && context.config() != null
                && (context.config().suspendWorldTick || MetadataService.isAuthorityActive(server));
        for (ServerLevel level : server.getAllLevels()) {
            levels.put(level.dimension().location().toString(), level);
            if (suspended) {
                ((EntityColumnCache) entities(level).player_to_player$storage()).player_to_player$bindCenter();
            }
        }
    }

    private static EntityManagerAccess entities(ServerLevel level) {
        return (EntityManagerAccess) ((LevelStateAccess) level).player_to_player$entityManager();
    }

    static void start(MinecraftServer server, ControlServer control, ChunkRegistry registry, PlayerTable players,
                      GroupTable groups, DurableChunkJournal journal, ChunkDataHandlers data,
                      EnvironmentSnapshotManager environments) {
        var idle = new IdleSimulation(server, registry, players, groups, journal, data, environments);
        current = idle;
        control.on(MessageType.IDLE_TICKETS, (conn, msg) -> server.execute(() -> idle.reply(conn, msg)));
    }

    public static boolean owns(ServerLevel level) {
        var idle = current;
        return idle != null && idle.server == level.getServer() && idle.phase != Phase.INACTIVE;
    }

    public static boolean isRunning(ServerLevel level) {
        var idle = current;
        return idle != null && idle.server == level.getServer() && idle.phase == Phase.RUNNING;
    }

    public static boolean advancesMetadata(ServerLevel level) {
        return isRunning(level) && MetadataService.isAuthorityActive(level.getServer());
    }

    /** 只在中心主线程调用。票据索引有尚未应用的更新时不提供残缺的查询结果。 */
    static Set<ChunkKey> forcedSnapshot(MinecraftServer server, String dimension) {
        var idle = current;
        if (idle == null || idle.server != server || !server.isSameThread()
                || idle.phase == Phase.DRAINING || !idle.index.refresh()) return null;
        var keys = new HashSet<ChunkKey>();
        idle.index.active().forEach((key, snapshot) -> {
            if (dimension.equals(key.dimension()) && snapshot.forced()) keys.add(key);
        });
        return keys;
    }

    /** 交回清单只是加载意向。接收端仍须逐块取得授权，由普通读链取得对应版本的 NBT。 */
    private void reply(ControlConnection conn, ControlMessage msg) {
        UUID peer = conn.peerId();
        var primaries = groups.primariesSnapshot();
        boolean authorized = peer != null && peer.equals(primaries.get(peer))
                && peer.toString().equals(JsonUtil.getString(msg.json(), "groupId", ""))
                && HelloHandler.withCurrentSession(conn, conn::isOpen);
        boolean ready = authorized && current == this && phase == Phase.INACTIVE && index.refresh();
        JsonArray chunks = new JsonArray();
        JsonArray forced = new JsonArray();
        if (ready) {
            var online = new HashSet<UUID>();
            primaries.forEach((group, primary) -> {
                var connection = HelloHandler.connectionOf(primary);
                if (group.equals(primary) && connection != null && connection.isOpen()) online.add(group);
            });
            UUID fallback = online.stream().min(UUID::compareTo).orElse(null);
            index.active().forEach((key, tickets) -> {
                if (!peer.equals(destination(key, registry::ownerOf, fallback))) return;
                chunks.add(key.asString());
                if (tickets.forced()) forced.add(key.asString());
            });
        }
        JsonObject body = new JsonObject();
        body.addProperty("retry", !ready);
        body.add("chunks", chunks);
        body.add("forced", forced);
        if (ready && msg.json().has("reviewInherited")) {
            // 只向已验证的当前主端确认仍属本组、且最新耐久快照可离线保留的列。
            // 这里不改变任何所有权，也不访问磁盘，最终释放仍逐项校验 owner 和 releaseId。
            body.add("idleTerrain", reviewInherited(msg.json(), peer, registry::ownerOf, index));
        }
        conn.send(msg.reply(MessageType.IDLE_TICKETS, body, null));
    }

    static JsonArray reviewInherited(JsonObject request, UUID peer,
                                     java.util.function.Function<ChunkKey, UUID> owner, IdleTicketIndex index) {
        JsonArray confirmed = new JsonArray();
        if (peer == null || !(request.get("reviewInherited") instanceof JsonArray review)
                || review.size() > IdleTicketClient.REVIEW_LIMIT) return confirmed;
        for (var value : review) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) continue;
            String raw = value.getAsString();
            if (raw.length() > 1024) continue;
            try {
                ChunkKey key = ChunkKey.parse(raw);
                if (raw.equals(key.asString()) && peer.equals(owner.apply(key)) && index.canReleaseTerrain(key)) {
                    confirmed.add(raw);
                }
            } catch (IllegalArgumentException ignored) {
                // 附加的回收询问无效不影响原始票据清单。
            }
        }
        return confirmed;
    }

    /** 先交给现有占用组，其次交给相邻组。无主孤岛按稳定顺序分给一个在线主端。 */
    static UUID destination(ChunkKey key, java.util.function.Function<ChunkKey, UUID> owner, UUID fallback) {
        UUID currentOwner = owner.apply(key);
        if (currentOwner != null) return currentOwner;
        return key.neighbors4().stream().map(owner).filter(java.util.Objects::nonNull)
                .min(UUID::compareTo).orElse(fallback);
    }

    private static ChunkKey key(ServerLevel level, ChunkPos pos) {
        return new ChunkKey(level.dimension().location().toString(), pos.x, pos.z);
    }

    /** 刚卸载又重新获得票据时，尚未压缩的主线程快照领先于 WAL。绝不从陈旧 MCA 回滚。 */
    public static CompletableFuture<Optional<CompoundTag>> read(ServerLevel level, ChunkPos pos, Executor main) {
        var idle = current;
        ChunkKey key = key(level, pos);
        CompoundTag cached = idle.pending.getOrDefault(key, idle.writing.get(key));
        var source = cached == null ? idle.data.readAuthoritative(level, key, pos)
                : CompletableFuture.completedFuture(Optional.of(cached.copy()));
        return source.thenApplyAsync(raw -> {
            if (raw.isEmpty() && idle.registry.hasServerData(key)) {
                throw new IllegalStateException("中心已知区块读取失败 " + key);
            }
            return raw.map(tag -> {
                var upgraded = ((ChunkMapAccess) level.getChunkSource().chunkMap).player_to_player$upgradeChunkTag(tag);
                if (!upgraded.contains("xPos", 3) || !upgraded.contains("zPos", 3)
                        || upgraded.getInt("xPos") != pos.x || upgraded.getInt("zPos") != pos.z
                        || upgraded.getString("Status").isBlank()) {
                    throw new IllegalStateException("中心区块坐标或状态错误 " + key);
                }
                return upgraded;
            });
        }, ThreadPools.compute()).thenApplyAsync(terrain -> {
            if (current != idle || !owns(level)) throw new IllegalStateException("中心已交回 " + key);
            ChunkState.install(level, pos, terrain);
            return terrain;
        }, main);
    }

    public static void unloading(ServerLevel level, ChunkAccess chunk) {
        var idle = current;
        if (owns(level) && !idle.frozen.contains(key(level, chunk.getPos())))
            idle.capture(level, chunk, idle.phase == Phase.DRAINING);
    }

    private void capture(ServerLevel level, ChunkAccess chunk, boolean continuous) {
        if (chunk instanceof ImposterProtoChunk imposter) chunk = imposter.getWrapped();
        if (!(chunk instanceof LevelChunk) && (!chunk.isUnsaved() || chunk.getStatus() == ChunkStatus.EMPTY)) return;
        ChunkKey key = key(level, chunk.getPos());
        CompoundTag snapshot = continuous ? ChunkState.snapshot(level, chunk) : ChunkState.unloadSnapshot(level, chunk);
        CompoundTag tickets = frozenTickets.remove(key);
        if (tickets != null) ChunkTickets.preserve(tickets, snapshot.getCompound(ChunkState.KEY));
        pending.put(key, snapshot);
    }

    /** 不调用 getChunk，防止存盘动作生成区块或递归等待原版区块线程。生成中的列由最终卸载处理。 */
    private void checkpoint() {
        for (ServerLevel level : levels.values()) {
            var access = (ChunkMapSplitAccess) level.getChunkSource().chunkMap;
            var holders = new ArrayList<>(access.player_to_player$updatingChunks().values());
            holders.addAll(access.player_to_player$pendingUnloads().values());
            for (ChunkHolder holder : holders) {
                ChunkAccess chunk = holder.getChunkToSave().getNow(null);
                if (chunk == null && holder.getLastAvailable() instanceof LevelChunk full) chunk = full;
                if (chunk != null) capture(level, chunk, true);
            }
        }
    }

    private boolean empty() {
        return players.size() == 0 && groups.primariesSnapshot().isEmpty() && server.getPlayerCount() == 0;
    }

    private boolean unloaded() {
        for (ServerLevel level : levels.values()) {
            var access = (ChunkMapSplitAccess) level.getChunkSource().chunkMap;
            if (!access.player_to_player$updatingChunks().isEmpty()
                    || !access.player_to_player$pendingUnloads().isEmpty()) return false;
            // 地形 holder 先卸完时，实体管理器仍可能持有临时登录的 PENDING / LOADED 空列。
            // 同坐标重新可见时原版只对 FRESH 发起读取。必须等 processChunkUnload 移除旧状态，
            // 否则即便权威 NBT 已安装，原版也会跳过读取，并在下次存盘时把实体覆盖为空。
            if (!entities(level).player_to_player$columnStatuses().isEmpty()) return false;
        }
        return true;
    }

    /**
     * 此处只读发布线程计算好的结果，不在世界线程扫描 JAR。开服时首份环境清单可能尚未生成，
     * 此时必须等候。即使禁止中心演算，也继续刷新票据索引并在玩家回来后正常下发。
     */
    private boolean canSimulate() {
        if (!simulateWhenEmpty) return false;
        var snapshot = environments.current();
        if (snapshot == null) return false;
        boolean compatible = snapshot.canSimulateAtCenter();
        if (!compatible && !reportedMismatch) {
            LOGGER.warn("[idle-paused] 中心与计算服的模组清单不一致，保留票据等待玩家返回。详见 environment-report.json");
        }
        reportedMismatch = !compatible;
        return compatible;
    }

    private void begin() {
        if (index.active().isEmpty() || !empty() || !canSimulate() || !unloaded() || !registry.beginIdleSimulation()) return;
        // 组表与区块表有不同的锁，取得独占权后复核。最后一个退出批次可能恰好在两次检查间落盘。
        if (!empty() || !canSimulate() || !index.refresh() || index.active().isEmpty()) {
            registry.endIdleSimulation();
            return;
        }
        phase = Phase.RUNNING;
        ticks = 0;
        try {
            index.active().forEach((key, tickets) -> {
                ServerLevel level = levels.get(key.dimension());
                if (level != null) leases.add(ChunkTickets.install(level, new ChunkPos(key.x(), key.z()), tickets));
            });
            LOGGER.info("[idle-start] 中心服已接管无人区块，票据列数={}", leases.size());
        } catch (RuntimeException error) {
            releaseTickets();
            registry.endIdleSimulation();
            phase = Phase.INACTIVE;
            throw error;
        }
    }

    private void releaseTickets() {
        for (ServerLevel level : levels.values()) {
            for (ChunkPos pos : ChunkTickets.activePositions(level)) {
                var state = new CompoundTag();
                ChunkTickets.capture(level, pos, state);
                var snapshot = ChunkTickets.read(pos, state);
                ChunkTickets.removePortals(level, pos, snapshot);
                // 仅撤回中心运行态，不修改原版 chunks.dat 中仍然有效的命令记录。
                if (snapshot.forced()) level.getChunkSource().updateChunkForced(pos, false);
            }
        }
        leases.forEach(ChunkTickets.Lease::close);
        leases.clear();
    }

    private void freeze() {
        checkpoint();
        // 先拍下真实剩余时长，再撤掉运行时票据。原版延迟卸载不应把刚保存的票据擦掉。
        frozen.addAll(pending.keySet());
        // 票据可在原版第一次异步读取完成前过期，旧 WAL 此时仍含未过期的票据。
        // 同时查看接管时的键以及机器运行中产生的键，空状态表示应当删除原有票据。
        var keys = new HashSet<>(index.active().keySet());
        for (ServerLevel level : levels.values()) {
            for (var pos : ChunkTickets.activePositions(level)) keys.add(key(level, pos));
        }
        for (ChunkKey key : keys) {
            ServerLevel level = levels.get(key.dimension());
            if (level == null || frozen.contains(key)) continue;
            var state = new CompoundTag();
            ChunkTickets.capture(level, new ChunkPos(key.x(), key.z()), state);
            frozenTickets.put(key, state);
        }
        phase = Phase.DRAINING;
        releaseTickets();
    }

    /** 保留一个在途批次。刷盘失败把旧样本放回队列，新样本在同坐标始终优先。 */
    private void flush(boolean wait) {
        if (write != null) {
            if (!wait && !write.isDone()) return;
            try {
                write.join();
            } catch (RuntimeException error) {
                writing.forEach(pending::putIfAbsent);
                throw error;
            } finally {
                write = null;
                writing = Map.of();
            }
        }
        if (pending.isEmpty()) return;
        var batch = Map.copyOf(pending);
        if (wait) persist(batch);
        else {
            write = CompletableFuture.runAsync(() -> persist(batch), ThreadPools.io());
            writing = batch;
        }
        pending.clear();
    }

    private void persist(Map<ChunkKey, CompoundTag> batch) {
        List<ChunkDelta> deltas = new ArrayList<>(batch.size());
        batch.forEach((key, tag) -> deltas.add(ChunkDelta.of(key, 0, ChunkUploadService.compress(tag))));
        registry.invalidateIdleClaims(batch.keySet());
        for (var part : ChunkDeltaBatch.split(UUID.randomUUID(), 0, deltas, Protocol.MAX_FRAME_BYTES)) {
            journal.append(part);
            data.materializeDurableBatch(part.deltas());
        }
    }

    /** 未加载成功时只更新已有区块的票据字段，不创建空地形，不触发递归生成。 */
    static Optional<CompoundTag> correctTickets(DurableChunkJournal.Entry entry, CompoundTag tickets) {
        try {
            CompoundTag terrain = NbtIo.readCompressed(new ByteArrayInputStream(entry.payload()),
                    NbtAccounter.create(64L * 1024 * 1024));
            if (!terrain.contains(ChunkState.KEY)) return Optional.empty();
            CompoundTag state = terrain.getCompound(ChunkState.KEY);
            ChunkPos pos = new ChunkPos(entry.key().x(), entry.key().z());
            if (ChunkTickets.read(pos, state).equals(ChunkTickets.read(pos, tickets))) return Optional.empty();
            ChunkTickets.preserve(tickets, state);
            return Optional.of(terrain);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    // 在途写入和已确认卸载都已结束，只剩没有可用 holder 的少量旧记录。
    private boolean finishTickets(boolean wait) {
        if (frozenTickets.isEmpty() && ticketWrite == null) return true;
        if (ticketWrite == null) {
            // 交回无人模拟时可能读取已封存的区块。快照由冻结线程固定，IO 线程不读取世界。
            var tickets = Map.copyOf(frozenTickets);
            ticketWrite = CompletableFuture.runAsync(() -> {
                var corrected = new HashMap<ChunkKey, CompoundTag>();
                tickets.forEach((key, state) -> journal.latest(key)
                        .flatMap(entry -> correctTickets(entry, state)).ifPresent(tag -> corrected.put(key, tag)));
                if (!corrected.isEmpty()) persist(corrected);
            }, ThreadPools.io());
        }
        if (!wait && !ticketWrite.isDone()) return false;
        try {
            ticketWrite.join();
            frozenTickets.clear();
            return true;
        } finally {
            ticketWrite = null;
        }
    }

    public static void tick(MinecraftServer server) {
        var idle = current;
        if (idle == null || idle.server != server) return;
        try {
            idle.advance();
        } catch (RuntimeException error) {
            idle.retry = 20;
            LOGGER.error("无人区块交接失败，保留当前归属并重试", error);
        }
    }

    private void advance() {
        if (retry > 0) { retry--; return; }
        if (phase == Phase.INACTIVE) {
            if (index.refresh()) begin();
            return;
        }
        if (phase == Phase.RUNNING) {
            ticks++;
            // 在线发布改变了计算服清单时先完成当前整刻，再按原有交回流程写盘和撤票。
            if (!empty() || registry.idleRequestedStop() || !canSimulate()
                    || levels.values().stream().allMatch(level -> ChunkTickets.activePositions(level).isEmpty())) {
                freeze();
            } else if (ticks % 6000 == 0) {
                checkpoint();
            }
        }
        if (phase == Phase.DRAINING || ticks % 20 == 0) flush(false);
        if (phase != Phase.DRAINING || write != null || !pending.isEmpty() || !unloaded()) return;
        if (!finishTickets(false)) return;
        if (!index.refresh()) return;
        frozen.clear();
        phase = Phase.INACTIVE;
        registry.endIdleSimulation();
        LOGGER.info("[idle-return] 中心服已交回无人区块，累计模拟 {} tick", ticks);
    }

    static void stop() {
        var idle = current;
        if (idle == null) return;
        try {
            if (idle.phase == Phase.RUNNING) idle.freeze();
            if (idle.phase == Phase.DRAINING) {
                idle.flush(true);
                idle.finishTickets(true);
            }
        } finally {
            current = null;
        }
    }
}
