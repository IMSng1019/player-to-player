package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.metadata.MetadataService;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.registry.SplitRegion;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 两阶段分离：先预约边界并让全部离组成员退出旧游戏连接，源主经原版卸载与
 * 耐久 release 排空，再提交组表并启动新主。准备阶段绝不迁移仍在加载的区块。
 * 事务状态均由本对象锁保护；已完成结果保留一段时间，供丢 ACK 的源查询。
 */
final class SplitCoordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/split-coordinator");
    private final GlobalConfig config;
    private final ChunkRegistry registry;
    private final GroupTable groups;
    private final ComputeTable computes;
    private final PlayerTable players;
    private final Function<UUID, ControlConnection> connections;
    private final Consumer<UUID> permissionPush;
    private final BiConsumer<UUID, Set<UUID>> redirectFollowers;
    private final Function<UUID, MetadataFence> metadataFence;
    private final Map<UUID, Transaction> transactions = new HashMap<>();

    /** 准备阶段固定的世界/任期/最低版本；自然计时可以继续，任期变化则必须重新准备。 */
    record MetadataFence(String worldId, long term, long version, boolean transferable) {
        boolean enabled() { return term > 0; }
    }

    private static final class MetadataFenceChanged extends IllegalStateException {
        MetadataFenceChanged() { super("元数据版本、任期或接管状态已变化，必须取消本次分离"); }
    }

    private static final class Transaction {
        final UUID id, source, newPrimary;
        // 预约成功后才开始计时。提交后若还要恢复旧组，沿用本轮起点直至 source_ready。
        final long startedNanos = System.nanoTime();
        long elapsedMillis() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos); }
        final ControlConnection sourceConnection;
        final Set<UUID> members, departing;
        final MetadataFence metadata;
        /** 世代外圈相连时全部成员退出游戏连接，但源控制连接与worker继续排空。 */
        final boolean reloadSource;
        boolean sourceResumed;
        /** 正常退出接替或源会话断开后，迟到source_ready绝不能复活旧源。 */
        boolean resumeSuppressed;
        String phase = "prepared";
        ScheduledFuture<?> timeout;
        Transaction(UUID id, UUID source, UUID newPrimary, ControlConnection sourceConnection,
                    Set<UUID> members, Set<UUID> departing, MetadataFence metadata, boolean reloadSource) {
            this.id = id; this.source = source; this.newPrimary = newPrimary;
            this.sourceConnection = sourceConnection;
            this.members = Set.copyOf(members); this.departing = Set.copyOf(departing);
            this.metadata = metadata;
            this.reloadSource = reloadSource;
        }
        boolean active() { return phase.equals("prepared") || phase.equals("cancel_requested"); }
        Set<UUID> pausedMembers() { return reloadSource ? members : departing; }
        boolean waitingForSource() { return reloadSource && !sourceResumed && !resumeSuppressed && !active(); }
    }

    SplitCoordinator(GlobalConfig config, ChunkRegistry registry, GroupTable groups,
                     ComputeTable computes, PlayerTable players,
                     Function<UUID, ControlConnection> connections, Consumer<UUID> permissionPush,
                     BiConsumer<UUID, Set<UUID>> redirectFollowers) {
        this(config, registry, groups, computes, players, connections, permissionPush, redirectFollowers,
                SplitCoordinator::currentMetadataFence);
    }

    SplitCoordinator(GlobalConfig config, ChunkRegistry registry, GroupTable groups,
                     ComputeTable computes, PlayerTable players,
                     Function<UUID, ControlConnection> connections, Consumer<UUID> permissionPush,
                     BiConsumer<UUID, Set<UUID>> redirectFollowers,
                     Function<UUID, MetadataFence> metadataFence) {
        this.config = config; this.registry = registry; this.groups = groups;
        this.computes = computes; this.players = players; this.connections = connections;
        this.permissionPush = permissionPush; this.redirectFollowers = redirectFollowers;
        this.metadataFence = metadataFence;
    }

    synchronized boolean involvesGroup(UUID group) {
        return transactions.values().stream().anyMatch(tx -> (tx.active() || tx.waitingForSource())
                && tx.source.equals(group));
    }

    synchronized void handle(ControlConnection connection, ControlMessage request) {
        UUID id = null;
        try {
            UUID source = UUID.fromString(JsonUtil.getString(request.json(), "groupId", ""));
            id = UUID.fromString(JsonUtil.getString(request.json(), "splitId", ""));
            String phase = JsonUtil.getString(request.json(), "phase", "");
            if (!source.equals(connection.peerId()) || connections.apply(source) != connection) {
                reject(connection, request, "stale_session", "分离源连接已失效"); return;
            }
            Transaction tx = transactions.get(id);
            if (tx == null) {
                if (!phase.equals("prepare")) {
                    reject(connection, request, "unknown_split", "分离事务不存在，不能推定提交成功"); return;
                }
                // 老计算端可能还在按距离发起分离。必须在占用边界和通知玩家断开之前拒绝。
                // 正常退出、异常接替使用组表的独立交权流程，不经过这里。
                if (EnvironmentPreflightServer.singleComputeGroup(config)) {
                    reject(connection, request, "single_group", "中心已启用单计算组，不按距离分离");
                    return;
                }
                prepare(connection, request, source, id);
                return;
            }
            if (!tx.source.equals(source) || tx.sourceConnection != connection) {
                reject(connection, request, "wrong_source", "分离事务不属于本连接"); return;
            }
            // 终态查询仍可幂等应答，但重新接待必须由旧worker显式确认其围栏已经解除。
            // 必须放在通用“终态直接reply”之前，不能把早到/失效source_ready当成功。
            if (phase.equals("source_ready")) {
                resumeSource(connection, request, tx);
                return;
            }
            if (phase.equals("status") || phase.equals("prepare") || !tx.active()) {
                reply(connection, request, tx); return;
            }
            if (phase.equals("cancel")) {
                cancel(tx, true, "源端已完成回滚准备");
                reply(connection, request, tx); return;
            }
            if (!phase.equals("commit") || !tx.phase.equals("prepared")) {
                reject(connection, request, "invalid_phase", "分离当前只允许取消或查询状态"); return;
            }
            // 源已经证明：所有离组玩家离线、最终玩家 ACK、旧 holder/claim 全部排空。
            // 物理服再检查成员/在线连接及 owner；任一条件变化都必须回滚重新准备。
            if (tx.departing.stream().anyMatch(member -> !online(member))) {
                reject(connection, request, "member_offline", "离组成员已离线"); return;
            }
            if (!metadataMatches(metadataFence.apply(source), request.json(), tx.metadata)) {
                reject(connection, request, "metadata_barrier_changed", "元数据接管屏障已失效，旧组保留，请完成取消后重新准备"); return;
            }
            boolean committed = registry.finishSplit(id, source, () -> {
                // finishSplit持有注册表写锁；在真正改组表前再次验证，不能先改角色再补校验。
                if (!metadataMatches(metadataFence.apply(source), request.json(), tx.metadata))
                    throw new MetadataFenceChanged();
                if (groups.splitPreparedGroup(source, tx.departing, tx.newPrimary, tx.members) == null) {
                    throw new IllegalStateException("分离准备期间成员或原主已变化");
                }
            });
            if (!committed) {
                reject(connection, request, "not_drained", "旧区域尚未完成耐久释放"); return;
            }
            tx.phase = "committed";
            for (UUID member : tx.departing) players.updateGroupRole(member, tx.newPrimary,
                    member.equals(tx.newPrimary) ? "primary" : "secondary");
            finishLater(tx);
            // 所有权/组表已经提交，通知失败不能被解释为事务拒绝，也不能让后续角色通知漏发。
            // 各个通知分别隔离；权威阶段保留，源端丢失应答后仍可查询真实提交结果。
            notifySafely(id, "原组权限", () -> permissionPush.accept(source));
            notifySafely(id, "新组权限", () -> permissionPush.accept(tx.newPrimary));
            Set<UUID> followers = new HashSet<>(tx.departing); followers.remove(tx.newPrimary);
            // 先登记 followers，再启动新主，避免极快的 WORLD_READY 先到而漏掉通知。
            if (!followers.isEmpty()) notifySafely(id, "跟随成员重定向登记",
                    () -> redirectFollowers.accept(tx.newPrimary, Set.copyOf(followers)));
            sendRole(tx.newPrimary, tx.newPrimary, "primary", id);
            reply(connection, request, tx);
            LOGGER.info("[P2P-DIAG] event=split_committed tx={} group={} primary={} departing={} "
                            + "await_source_ready={} total_ms={} 分离已提交",
                    id, tx.source, tx.newPrimary, tx.departing.size(), tx.waitingForSource(), tx.elapsedMillis());
        } catch (MetadataFenceChanged failure) {
            // 此异常只能发生在组表修改之前。显式拒绝让源端进入已有的安全取消流程。
            reject(connection, request, "metadata_barrier_changed", failure.getMessage());
        } catch (Exception failure) {
            Transaction recorded = id == null ? null : transactions.get(id);
            if (recorded != null && recorded.sourceConnection == connection
                    && recorded.source.equals(connection.peerId())) {
                // prepare登记或commit成功之后发生的旁路异常绝不能回复“未发生”。
                // 即使实际阶段仍为prepared，也明确回报现状，由源端继续查询/安全取消。
                LOGGER.warn("分离请求处理异常，保留实际事务阶段: split={} phase={}",
                        recorded.id, recorded.phase, failure);
                reply(connection, request, recorded);
            } else {
                reject(connection, request, "split_failed", failure.getMessage());
            }
        }
    }

    private void prepare(ControlConnection connection, ControlMessage request, UUID source, UUID id) {
        if (!source.equals(groups.primaryOf(source)) || involvesGroup(source)) {
            reject(connection, request, "busy", "原组不存在或已有分离事务"); return;
        }
        MetadataFence metadata = metadataFence.apply(source);
        if (!metadataMatches(metadata, request.json(), null)) {
            reject(connection, request, "metadata_transfer_unsafe", "世界元数据未确认或当前状态不能完整迁移，保持原组运行"); return;
        }
        Set<UUID> departing = new HashSet<>();
        for (var value : request.json().getAsJsonArray("departingClientIds"))
            departing.add(UUID.fromString(value.getAsString()));
        Set<UUID> members = groups.membersOf(source);
        if (departing.isEmpty() || departing.contains(source) || !members.containsAll(departing)
                || departing.stream().anyMatch(member -> !online(member))) {
            reject(connection, request, "invalid_members", "离组成员不在线或不属于原组"); return;
        }
        List<SplitRegion> regions = new ArrayList<>();
        for (var value : request.json().getAsJsonArray("regions"))
            regions.add(SplitRegion.fromJson(value.getAsJsonObject()));
        boolean reloadSource = JsonUtil.getBoolean(request.json(), "reloadSource", false);
        if (!registry.reserveSplit(id, source, regions, reloadSource)) {
            reject(connection, request, "boundary_conflict", "分离边界与计算依赖、占用或预约冲突"); return;
        }
        var election = computes.selectPrimaryOrRelaxed(departing, config.minFreeMemoryBytes);
        UUID newPrimary = election != null ? election.clientId()
                : departing.stream().min(UUID::compareTo).orElseThrow();
        Transaction tx = new Transaction(id, source, newPrimary, connection, members, departing, metadata, reloadSource);
        transactions.put(id, tx);
        tx.timeout = ThreadPools.scheduler().schedule(() -> requestTimeout(id), 120, TimeUnit.SECONDS);
        reply(connection, request, tx);
        JsonObject pause = new JsonObject();
        pause.addProperty("splitId", id.toString()); pause.addProperty("groupId", source.toString());
        if (reloadSource) pause.addProperty("reloadSource", true);
        for (UUID member : tx.pausedMembers()) send(member, ControlMessage.of(MessageType.SPLIT_PREPARE, pause.deepCopy()));
        LOGGER.info("[P2P-DIAG] event=split_prepared tx={} group={} primary={} departing={} paused={} regions={} "
                        + "reload_source={} term={} version={} election={} 分离准备完成",
                id, source, newPrimary, departing.size(), tx.pausedMembers().size(), regions.size(), reloadSource,
                metadata.term(), metadata.version(), election == null ? "uuid" : election.memoryRelaxed() ? "relaxed" : "score");
    }

    /**
     * 源worker收到commit/cancel后先解除本地加载围栏，再报告source_ready。
     * 此时才允许留组玩家重连，避免主客户端自身过早登录被旧围栏永久挡住。
     * 重复消息重发同一splitId的角色指派；客户端按连接意图去重，组表不再修改。
     */
    private void resumeSource(ControlConnection connection, ControlMessage request, Transaction tx) {
        if (!tx.reloadSource || tx.active()
                || !(tx.phase.equals("committed") || tx.phase.equals("cancelled"))) {
            reject(connection, request, "invalid_phase", "仅全组重载分离的终态可以恢复原组");
            return;
        }
        if (tx.resumeSuppressed || !tx.source.equals(groups.primaryOf(tx.source))
                || !tx.source.equals(groups.groupOf(tx.source)) || !online(tx.source)) {
            reject(connection, request, "source_resume_unavailable", "原组已退出、离线或被替换，不能恢复旧分离连接");
            return;
        }
        // 一个已恢复事务的迟到重试不能跨越原组后来启动的新分离。
        if (transactions.values().stream().anyMatch(other -> other != tx && other.source.equals(tx.source)
                && (other.active() || other.waitingForSource()))) {
            reject(connection, request, "busy", "原组已有更新的分离交接，旧恢复请求已失效");
            return;
        }
        Set<UUID> resume = new HashSet<>(tx.members);
        if (tx.phase.equals("committed")) resume.removeAll(tx.departing);
        notifySafely(tx.id, "原组恢复权限", () -> permissionPush.accept(tx.source));
        for (UUID member : resume) {
            if (!tx.source.equals(groups.groupOf(member)) || !online(member)) continue;
            boolean host = member.equals(tx.source);
            sendRole(member, tx.source, host ? "primary" : "secondary", tx.id, host);
        }
        tx.sourceResumed = true;
        reply(connection, request, tx);
        LOGGER.info("[P2P-DIAG] event=split_resumed tx={} phase={} group={} candidates={} total_ms={} 原组已允许重连",
                tx.id, tx.phase, tx.source, resume.size(), tx.elapsedMillis());
    }

    private static MetadataFence currentMetadataFence(UUID source) {
        long term = MetadataService.term();
        // 无元数据服务的独立协调器/旧测试夹具没有分布式元数据会话，不伪造任期检查。
        if (term <= 0) return new MetadataFence("", 0, -1, true);
        net.minecraft.nbt.CompoundTag data = MetadataService.committedData();
        if (data == null) return new MetadataFence("", term, -1, false);
        net.minecraft.nbt.CompoundTag root = new net.minecraft.nbt.CompoundTag(); root.put("Data", data);
        String world = imsng.player_to_player.world.WorldIdentity.ofLevelData(root).orElse("");
        return new MetadataFence(world, term, MetadataService.version(), MetadataService.transferAllowed(source));
    }

    private static boolean metadataMatches(MetadataFence current, JsonObject request, MetadataFence prepared) {
        if (!current.enabled()) return prepared == null || !prepared.enabled();
        if (!current.transferable() || (prepared != null && (!prepared.enabled()
                || current.term() != prepared.term() || !current.worldId().equals(prepared.worldId())))) return false;
        long version = JsonUtil.getLong(request, "metadataVersion", -1);
        return current.worldId().equals(JsonUtil.getString(request, "metadataWorldId", ""))
                && JsonUtil.getLong(request, "metadataTerm", -1) == current.term()
                && version >= (prepared == null ? 0 : prepared.version()) && version <= current.version();
    }

    /** 超时只要求源回滚，不拆除尚有旧 holder 的屏障，也不让客户端永久停在空屏。 */
    synchronized void requestTimeout(UUID id) {
        requestCancellation(id, "timeout");
    }

    /** 掉线和超时复用同一回滚流程，排障时要能分辨是谁先触发了回滚。调用者持有协调器锁。 */
    private void requestCancellation(UUID id, String cause) {
        Transaction tx = transactions.get(id);
        if (tx == null || !tx.phase.equals("prepared")) return;
        tx.phase = "cancel_requested";
        LOGGER.warn("[P2P-DIAG] event=split_cancel_requested tx={} group={} cause={} total_ms={} 等待原组安全回滚",
                id, tx.source, cause, tx.elapsedMillis());
        JsonObject failure = new JsonObject(); failure.addProperty("splitId", id.toString());
        failure.addProperty("message", "分离交接超时，已停止进入新世界；旧区域正在安全收尾。");
        send(tx.source, ControlMessage.of(MessageType.SPLIT_ABORT, failure.deepCopy()));
        // 全组重载时源客户端本身也在等待。超时先要求仍存活的worker安全取消，
        // 不能用SPLIT_FAILED拆掉全部控制会话，否则取消后的source_ready再无成员可恢复。
        if (tx.reloadSource) return;
        for (UUID member : tx.departing)
            send(member, ControlMessage.of(MessageType.SPLIT_FAILED, failure.deepCopy()));
    }

    synchronized void abortInvolving(UUID client) {
        for (Transaction tx : List.copyOf(transactions.values())) {
            if (tx.source.equals(client) && tx.reloadSource) {
                boolean wasWaiting = tx.waitingForSource();
                tx.resumeSuppressed = true;
                if (!tx.active()) {
                    if (wasWaiting) failPausedMembers(tx, "原主控制连接已断开");
                    continue;
                }
            }
            if (!tx.active() || (!tx.source.equals(client) && !tx.pausedMembers().contains(client))) continue;
            if (tx.source.equals(client)) cancel(tx, false, "原主控制连接已断开");
            else requestCancellation(tx.id, "member_offline");
        }
    }

    /**
     * 正常退出接替尚未提交的分离。调用方已经封住原组的新准入/合并/分离入口，接下来
     * 由耐久退出事务冻结全部占用并逐个取得成员等待 ACK。这里仅撤销旧分离预约，
     * 绝不能发送 SPLIT_FAILED 或让成员重连即将停止的原主，否则成员会先关闭控制会话，
     * 从后续退出选举中丢失。组表和实际区块占用始终留给退出事务完成耐久清理。
     */
    synchronized void supersedeForPrimaryExit(UUID source) {
        for (Transaction tx : List.copyOf(transactions.values())) {
            if (!tx.source.equals(source)) continue;
            // 即使分离刚刚commit，源组仍可能尚未恢复。退出接替只禁止旧源重连，
            // 绝不回滚已经成立的新组，也不向退出接管需要的成员发送失败。
            if (tx.reloadSource) tx.resumeSuppressed = true;
            if (!tx.active()) continue;
            registry.cancelSplit(tx.id, tx.source);
            tx.phase = "cancelled";
            // 取消旧超时，并保留终态供在途 prepare/commit/status 幂等查询。
            // 已提交的分离不在 active 集合中，新组不再属于本次原主退出的范围。
            finishLater(tx);
            LOGGER.info("[P2P-DIAG] event=split_cancelled tx={} group={} cause=primary_exit total_ms={} 正常退出已接替分离",
                    tx.id, source, tx.elapsedMillis());
        }
    }

    private void cancel(Transaction tx, boolean reconnect, String reason) {
        // 准备阶段组表从未改变。源确认排空后重连原主；源掉线时只显示失败，
        // 剩余 claim 仍由既有耐久断连清理回收，不能在此直接释放实际区块。
        registry.cancelSplit(tx.id, tx.source);
        tx.phase = "cancelled";
        finishLater(tx);
        LOGGER.info("[P2P-DIAG] event=split_cancelled tx={} group={} cause={} await_source_ready={} total_ms={}",
                tx.id, tx.source, reconnect ? "rollback_ready" : "source_offline",
                reconnect && tx.waitingForSource(), tx.elapsedMillis());
        if (tx.reloadSource) {
            if (!reconnect) {
                tx.resumeSuppressed = true;
                failPausedMembers(tx, reason);
            }
            return; // 正常取消仍等旧worker解除围栏并报告source_ready后才恢复全部成员。
        }
        for (UUID member : tx.departing) {
            if (reconnect && tx.source.equals(groups.groupOf(member)) && online(tx.source)) {
                sendRole(member, tx.source, "secondary", tx.id);
            } else {
                JsonObject failure = new JsonObject(); failure.addProperty("splitId", tx.id.toString());
                failure.addProperty("message", reason);
                send(member, ControlMessage.of(MessageType.SPLIT_FAILED, failure));
            }
        }
    }

    /** 提交后只通知仍属于源组的等待成员，不能因旧源掉线打断已经成立的新组。 */
    private void failPausedMembers(Transaction tx, String reason) {
        for (UUID member : tx.pausedMembers()) {
            if (!tx.source.equals(groups.groupOf(member))) continue;
            JsonObject failure = new JsonObject(); failure.addProperty("splitId", tx.id.toString());
            failure.addProperty("message", reason);
            send(member, ControlMessage.of(MessageType.SPLIT_FAILED, failure));
        }
    }

    private void finishLater(Transaction tx) {
        if (tx.timeout != null) tx.timeout.cancel(false);
        tx.timeout = ThreadPools.scheduler().schedule(() -> {
            synchronized (SplitCoordinator.this) {
                if (transactions.remove(tx.id, tx) && tx.waitingForSource()) {
                    LOGGER.warn("[P2P-DIAG] event=split_resume_timeout tx={} group={} phase={} total_ms={} 原组未报告恢复",
                            tx.id, tx.source, tx.phase, tx.elapsedMillis());
                }
            }
        }, 10, TimeUnit.MINUTES);
    }

    synchronized void shutdown() {
        for (Transaction tx : transactions.values()) {
            if (tx.timeout != null) tx.timeout.cancel(false);
            if (tx.active()) registry.cancelSplit(tx.id, tx.source);
        }
        transactions.clear();
    }

    private boolean online(UUID member) {
        ControlConnection connection = connections.apply(member);
        return connection != null && connection.isOpen();
    }
    private void send(UUID member, ControlMessage message) {
        ControlConnection connection = connections.apply(member);
        if (connection != null && connection.isOpen()) sendSafely(connection, message);
    }

    /** 推送只影响送达情况；不得通过抛异常改写已经登记的事务结果或中断其他成员通知。 */
    private static void sendSafely(ControlConnection connection, ControlMessage message) {
        try {
            connection.send(message);
        } catch (RuntimeException failure) {
            LOGGER.warn("分离通知发送失败，保留权威事务状态: peer={} type={}",
                    connection.peerId(), message.type(), failure);
        }
    }

    private static void notifySafely(UUID splitId, String action, Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException failure) {
            LOGGER.warn("分离已提交，{}失败，不改变提交结果: split={}", action, splitId, failure);
        }
    }
    private void sendRole(UUID member, UUID primary, String role, UUID splitId) {
        sendRole(member, primary, role, splitId, false);
    }
    private void sendRole(UUID member, UUID primary, String role, UUID splitId, boolean reuseWorker) {
        JsonObject assign = new JsonObject(); assign.addProperty("role", role);
        assign.addProperty("groupId", primary.toString());
        assign.addProperty("primaryClientId", primary.toString());
        assign.addProperty("splitId", splitId.toString());
        if (reuseWorker) assign.addProperty("reuseWorker", true);
        send(member, ControlMessage.of(MessageType.ROLE_ASSIGN, assign));
    }
    private static void reply(ControlConnection connection, ControlMessage request, Transaction tx) {
        JsonObject out = new JsonObject(); out.addProperty("granted", true);
        out.addProperty("phase", tx.phase); out.addProperty("splitId", tx.id.toString());
        out.addProperty("newGroupId", tx.newPrimary.toString());
        out.addProperty("newPrimaryClientId", tx.newPrimary.toString());
        if (tx.reloadSource) {
            out.addProperty("reloadSource", true);
            out.addProperty("sourceResumed", tx.sourceResumed);
        }
        if (tx.metadata.enabled()) {
            out.addProperty("metadataWorldId", tx.metadata.worldId());
            out.addProperty("metadataTerm", tx.metadata.term());
            out.addProperty("metadataVersion", tx.metadata.version());
        }
        sendSafely(connection, request.reply(MessageType.SPLIT_ACK, out, null));
    }
    private static void reject(ControlConnection connection, ControlMessage request, String code, String reason) {
        JsonObject out = new JsonObject(); out.addProperty("code", code);
        out.addProperty("message", reason != null ? reason : "分离请求非法");
        sendSafely(connection, request.reply(MessageType.ERROR, out, null));
    }
}
