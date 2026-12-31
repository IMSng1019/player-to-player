package imsng.player_to_player.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.monitor.MonitorSnapshot.Phase;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.MergeDecision;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 合并/分离协调器（服务端，Phase 3；规范"预连接→预同步→合并"与"分离"的服务端
 * 状态机）。协议时序：
 * <pre>
 *   发起方主客户端 ──MERGE_REQUEST──→ 服务端
 *     服务端：双方在线校验 + 算力分配（ComputeTable.selectPrimary）→ 生成 mergeId
 *   服务端 ──MERGE_PLAN──→ 双方主客户端（谁是新主 newPrimary 已定）
 *     A、B 预建传输，通过 MERGE_PROGRESS 复查当前真实加载需求
 *   服务端 ──MERGE_START──→ A、B，A（让出方）开始向 B（接管方）预同步
 *   双方 ──MERGE_PROGRESS(phase)──→ 服务端（推进状态机；failed → 双方 MERGE_ABORT）
 *   A ──MERGE_PROGRESS(switched)──→ 服务端：
 *     注册表 finishMerge 校验双组、持久化迁移并发布新组（无释放空窗）
 *   服务端 ──MERGE_COMMIT──→ 新组全体成员（副客户端据此把隧道重定向到新主）
 * </pre>
 * <b>为何服务端只当记账员</b>：预同步数据面走 A↔B 的 P2P（规范"继承"减轻服务端
 * 带宽），服务端只做撮合、选主（算力表是它的权威数据）、超时兜底与最终的
 * 组表/注册表归属切换。迁移日志必须在提交前落盘，磁盘延迟计入冻结窗口。
 * <p>
 * <b>超时兜底</b>：{@value #MERGE_TIMEOUT_SECONDS} 秒内未走到 switched 的合并
 * 一律中止（A 继续运行，规范"若 B 追赶失败或断开，A 继续运行，服务端取消合并"）；
 * 当事方掉线（断连清理触发 {@link #abortInvolving}）同样中止。
 * <p>
 * 线程模型：handler 在 Netty 事件循环，超时由 scheduler 驱动。
 * 合并状态的复合变更以协调器锁串行化。
 * <p>
 * <b>选主的两个概念（切勿混淆，见 {@link #handleMergeRequest}）</b>：
 * <ul>
 *   <li><b>算力分配（应然）</b>：规范"算力分配：重新分配此区域中的玩家的客户端等级
 *       （主客户端和副客户端） 通过算力表 算力最高的为主客户端" —— 候选集是
 *       合并双方的<b>全部成员</b>（含副客户端），它回答"谁<u>应该</u>是主"；</li>
 *   <li><b>接管方 newPrimary（实然 / 本版本能力边界）</b>：预同步的 B 侧必须
 *       "当前就在跑集成服务端"（客户端 handlePlan 只认当事双方，B 经 GroupHost
 *       把快照写进自己的组世界），故它只能是<b>当前主客户端</b> —— 它回答
 *       "谁<u>能够</u>接管"。副客户端当选时无法接管（避免死组），按能力边界执行
 *       并打 WARN 归因。</li>
 * </ul>
 */
public final class MergeCoordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/merge");

    /** 合并会话总超时（秒）：预同步快照 + 追赶在家用带宽下的宽裕上界。 */
    private static final long MERGE_TIMEOUT_SECONDS = 300;

    /** 边界同步期间两组都暂停演算，不沿用普通后台预同步五分钟的等待时间。 */
    private static final long BOUNDARY_TIMEOUT_SECONDS = 30;

    /** 合并会话状态。 */
    private enum State { PLANNED, RECHECKING, PRESYNCING, COMMITTED, ABORTED }

    /** 一次合并会话（groupA = 发起方组，groupB = 目标组；newPrimary 由算力分配决出）。 */
    private static final class MergeSession {
        final UUID mergeId = UUID.randomUUID();
        // 中心服从创建计划到提交、排空各阶段的累计用时，不能当成旧主冻结 tick 的时长。
        final long startedNanos = System.nanoTime();
        long elapsedMillis() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos); }
        final UUID groupA;
        final UUID groupB;
        final UUID newPrimary;
        final UUID oldPrimary;
        final Set<UUID> preparingMembers;
        /** 预同步 ACK 属于实际准备接管的进程，同 UUID 的新连接不能沿用旧进度。 */
        final Map<UUID, ControlConnection> participants = new HashMap<>();
        final MergeRedirects redirects;
        final MergeReadiness readiness;
        final MergeDecision plan;
        MergeContact initialContact;
        boolean recheckContact;
        boolean sourceSupportsBoundary;
        boolean targetSupportsBoundary;
        boolean boundarySync;
        MergeRetry retry;
        final Set<UUID> awaitingContacts = new HashSet<>();
        final Set<UUID> networkConfirmed = new HashSet<>();
        BooleanSupplier networkCurrent;

        MergeContact networkCheck(UUID group) {
            if (initialContact.network() == null) return null;
            return group.equals(groupA) ? initialContact : initialContact.reverseNetwork();
        }
        ScheduledFuture<?> contactTimeout;
        volatile MergeCheckpointBuffer checkpoint;
        String sourceDigest;
        String targetDigest;
        int checkpointChunks = -1;
        /** 计划生成时固定的元数据屏障；不得拿字段ACK替代区块尾部/隧道准备ACK。 */
        final long metadataVersion = imsng.player_to_player.metadata.MetadataService.version();
        final long metadataTerm = imsng.player_to_player.metadata.MetadataService.term();
        long landingDeadline;
        volatile State state = State.PLANNED;
        volatile ScheduledFuture<?> timeoutTask;

        MergeSession(UUID groupA, UUID groupB, UUID newPrimary, UUID oldPrimary, Set<UUID> movingMembers) {
            this.groupA = groupA;
            this.groupB = groupB;
            this.newPrimary = newPrimary;
            this.oldPrimary = oldPrimary;
            this.plan = MergeDecision.pending(mergeId, oldPrimary, newPrimary);
            this.checkpoint = new MergeCheckpointBuffer(mergeId, oldPrimary, movingMembers);
            this.preparingMembers = new HashSet<>(movingMembers);
            this.preparingMembers.add(newPrimary); // B 的接收器同样必须先完成挂接
            this.redirects = new MergeRedirects(oldPrimary, movingMembers);
            this.readiness = new MergeReadiness(oldPrimary, newPrimary, preparingMembers);
        }

        boolean involves(UUID clientOrGroup) {
            return groupA.equals(clientOrGroup) || groupB.equals(clientOrGroup)
                    || preparingMembers.contains(clientOrGroup);
        }

        boolean participantsCurrent() {
            for (UUID member : preparingMembers) {
                ControlConnection planned = participants.get(member);
                if (planned == null || !planned.isResponsive() || HelloHandler.connectionOf(member) != planned) {
                    return false;
                }
            }
            return true;
        }
    }

    /** 活跃合并会话：mergeId → 会话。 */
    private final Map<UUID, MergeSession> sessions = new ConcurrentHashMap<>();

    /** 仅供诊断，区分预连接、传输、提交后重定向和分离。 */
    Phase phase(UUID group) {
        if (groupUnavailable.test(group)) return Phase.FROZEN;
        if (splits.involvesGroup(group)) return Phase.SPLITTING;
        for (var session : sessions.values()) {
            if (!session.involves(group)) continue;
            return switch (session.state) {
                case PLANNED, RECHECKING -> Phase.CONNECTING;
                case PRESYNCING -> Phase.MERGING;
                case COMMITTED -> Phase.REDIRECTING;
                case ABORTED -> Phase.ACTIVE;
            };
        }
        ControlConnection connection = HelloHandler.connectionOf(group);
        return connection != null && connection.isResponsive() ? Phase.ACTIVE : Phase.OFFLINE;
    }

    public boolean isTransitioning(UUID group) {
        if (groupUnavailable.test(group)) return true;
        if (splits.involvesGroup(group)) return true;
        for (MergeSession session : sessions.values())
            if (session.state != State.COMMITTED && session.state != State.ABORTED && session.involves(group)) return true;
        return false;
    }

    /** 以无方向的组对为键，避免另一端同时发起申请绕过退避。 */
    private final Map<String, MergeRetry> cooldowns = new ConcurrentHashMap<>();

    /** 按中心核验出的真实原因计数，不能采信客户端声明的 reason；由协调器锁保护。 */
    private long staleRequests, directPlans, neighborPlans, dependencyPlans, endedBeforeStart, presyncStarts, commits;
    record ContactStats(long staleRequests, long directPlans, long neighborPlans, long dependencyPlans,
                        long endedBeforeStart, long presyncStarts, long commits) {}

    synchronized ContactStats contactStats() {
        return new ContactStats(staleRequests, directPlans, neighborPlans, dependencyPlans, endedBeforeStart, presyncStarts, commits);
    }

    /**
     * 组分离（多端）的暂存重定向：新组 groupId → 待重定向的副客户端集合（Phase 4）。
     * 新主的组世界没就绪前推送 ROLE_ASSIGN(secondary) 必然导致副客户端隧道连接失败
     * （LAN 端口尚未发布），故暂存至收到该组的 {@code GROUP_WORLD_READY} 再冲刷；
     * {@value #REDIRECT_FLUSH_TIMEOUT_SECONDS} 秒未就绪则明确通知失败，
     * 不把超时当成就绪，也不让副客户端盲目连接尚未发布的 LAN。
     */
    private final PendingGroupRedirects pendingRedirects = new PendingGroupRedirects();

    /** 暂存重定向的兜底冲刷时限（秒）：覆盖新主首次建世界（拷贝骨架+开服）的上界。 */
    private static final long REDIRECT_FLUSH_TIMEOUT_SECONDS = 60;

    private final GlobalConfig config;
    private final ChunkRegistry registry;
    private final GroupTable groups;
    private final ComputeTable computes;
    private final PlayerTable players;
    /** 权限下发：合并/分离改变组成员后重推两边的名单（本地权限位跟着组走）。 */
    private final PermissionRelay permissions;
    private final SplitCoordinator splits;
    private final ChunkDataHandlers chunkData;
    private final Function<ExitCommitPayload, Set<UUID>> saveCheckpoint;
    /** 退出保护开始后不再建立新的合并/分离；直到旧组表退役才解除这一门槛。 */
    private volatile java.util.function.Predicate<UUID> groupUnavailable;

    private MergeCoordinator(GlobalConfig config, ChunkRegistry registry, GroupTable groups,
                             ComputeTable computes, PlayerTable players,
                             PermissionRelay permissions, ChunkDataHandlers chunkData,
                             Function<ExitCommitPayload, Set<UUID>> saveCheckpoint) {
        this.config = config;
        this.registry = registry;
        this.groups = groups;
        this.computes = computes;
        this.players = players;
        this.permissions = permissions;
        this.chunkData = chunkData;
        this.saveCheckpoint = saveCheckpoint;
        this.groupUnavailable = registry::isExitFrozen;
        this.splits = new SplitCoordinator(config, registry, groups, computes, players,
                HelloHandler::connectionOf, ignored -> permissions.pushAll(), this::queueFollowers);
    }

    void setExitHandoffGate(java.util.function.Predicate<UUID> exiting) {
        groupUnavailable = group -> registry.isExitFrozen(group) || exiting.test(group);
    }

    /** 正常分离与主客户端退出共用就绪屏障，先登记再发布新主角色。 */
    void queueFollowers(UUID newGroup, Set<UUID> followers) {
        PendingGroupRedirects.Entry pending = pendingRedirects.register(newGroup, followers);
        ThreadPools.scheduler().schedule(() -> failPendingRedirects(newGroup, pending),
                REDIRECT_FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        LOGGER.info("[P2P-DIAG] event=redirect_wait group={} queued={} timeout_s={}",
                newGroup, followers.size(), REDIRECT_FLUSH_TIMEOUT_SECONDS);
    }

    /**
     * 注册合并/分离处理器。
     *
     * @return 协调器实例（P2PServerService 断连清理时调用 {@link #abortInvolving}）
     */
    public static MergeCoordinator register(HandlerRegistry reg, GlobalConfig config,
                                            ChunkRegistry registry, GroupTable groups,
                                            ComputeTable computes, PlayerTable players,
                                            PermissionRelay permissions) {
        return register(reg, config, registry, groups, computes, players, permissions, null, null);
    }

    /** 正式服务注入区块写回处理器，使最终合并和实时写回在同一临界区内排序。 */
    public static MergeCoordinator register(HandlerRegistry reg, GlobalConfig config,
                                            ChunkRegistry registry, GroupTable groups,
                                            ComputeTable computes, PlayerTable players,
                                            PermissionRelay permissions, ChunkDataHandlers chunkData,
                                            Function<ExitCommitPayload, Set<UUID>> saveCheckpoint) {
        MergeCoordinator coordinator =
                new MergeCoordinator(config, registry, groups, computes, players, permissions, chunkData, saveCheckpoint);
        // 两种迁移的入口都先在中心主线程发布当前检查点，再获取会话与协调器锁。
        // 原先合并由 Netty 直接判定 transferAllowed，落点复查遇到后台保存会被立即拒绝。
        // 申请重试间隔刚好可能与周期采样重合，导致同一传送连续错过整个等待窗口。
        reg.on(MessageType.MERGE_REQUEST,
                imsng.player_to_player.metadata.MetadataService.orderedTransferHandler(coordinator::handleMergeRequest));
        reg.on(MessageType.MERGE_PROGRESS, coordinator::handleProgress);
        reg.on(MessageType.MERGE_CHECKPOINT, coordinator::handleCheckpoint);
        reg.on(MessageType.MERGE_STATUS, coordinator::handleStatus);
        // 分离的 prepare、commit、cancel 和状态查询必须在同一队列中处理。
        reg.on(MessageType.SPLIT_REQUEST,
                imsng.player_to_player.metadata.MetadataService.orderedTransferHandler(coordinator::handleSplitRequest));
        reg.on(MessageType.GROUP_WORLD_READY, coordinator::handleGroupWorldReady);
        return coordinator;
    }

    // ------------------------------------------------------------ 合并申请

    /** MERGE_REQUEST 只在已有检查点发布后校验本次合并条件、选主并下发计划。 */
    private synchronized void handleMergeRequest(ControlConnection conn, ControlMessage msg) {
        UUID requester = conn.peerId();
        if (requester == null) {
            conn.send(error(msg, "not_authenticated", "须先完成 HELLO 握手"));
            return;
        }
        UUID targetGroup = parseUuid(JsonUtil.getString(msg.json(), "targetGroupId", ""));
        // Phase 1/2/3 口径：groupId == 主客户端 clientId，发起方组即其自身 id
        UUID requesterGroup = groups.groupOf(requester);
        if (targetGroup == null || requesterGroup == null) {
            conn.send(error(msg, "invalid_request", "targetGroupId 非法或发起方无组"));
            return;
        }
        if (!requester.equals(groups.primaryOf(requesterGroup))) {
            conn.send(error(msg, "not_primary", "只有主客户端可发起合并"));
            return;
        }
        MergeContact request;
        try {
            request = MergeContact.fromRequest(msg.json());
        } catch (IllegalArgumentException invalid) {
            conn.send(error(msg, "invalid_request", "合并申请缺少有效区块或阻塞坐标不相邻"));
            return;
        }
        if (targetGroup.equals(requesterGroup)) {
            conn.send(error(msg, "self_merge", "不能与本组合并"));
            return;
        }
        if (groupUnavailable.test(requesterGroup) || groupUnavailable.test(targetGroup)) {
            conn.send(error(msg, "group_exiting", "组正在完成主客户端退出交接，暂不允许合并"));
            return;
        }
        if (splits.involvesGroup(requesterGroup) || splits.involvesGroup(targetGroup)) {
            conn.send(error(msg, "busy", "分离交接正在排空旧区域，暂不允许重叠合并"));
            return;
        }
        UUID targetPrimary = groups.primaryOf(targetGroup);
        ControlConnection targetConn =
                targetPrimary != null ? HelloHandler.connectionOf(targetPrimary) : null;
        if (targetPrimary == null || targetConn == null || !targetConn.isResponsive()) {
            conn.send(error(msg, "target_offline", "目标组不在线: " + targetGroup));
            return;
        }
        // 不能把两个不同启动环境的NBT/注册表合并；只认角色准入时固定的版本证据，
        // 不认同UUID后来重新HELLO的声明，也不以动态存档snapshotId判定静态环境。
        if (!EnvironmentAdmissionGate.SERVER.sameRuntime(requester, targetPrimary)) {
            conn.send(error(msg, "environment_version_mismatch", "两组运行环境版本不同，禁止合并，请安全退出旧版本组后重新连接。"));
            return;
        }
        // 重试退避只针对之前失败的同一组对。
        String pairKey = pairKey(requesterGroup, targetGroup);
        long now = System.currentTimeMillis();
        MergeRetry retry = cooldowns.get(pairKey);
        if (retry != null && retry.cooling(now)) {
            conn.send(error(msg, "cooldown", "该组对处于合并冷却期"));
            return;
        }
        // 双方任一已卷入其他合并会话：拒绝（一次只处理一对，状态机才可推理）
        for (MergeSession s : sessions.values()) {
            if (s.state != State.ABORTED
                    && (s.involves(requesterGroup) || s.involves(targetGroup))) {
                conn.send(error(msg, "busy", "有合并会话进行中: " + s.mergeId));
                return;
            }
        }

        // ---- 算力分配（规范："算力分配：重新分配此区域中的玩家的客户端等级（主客户端和副客户端）
        //      通过算力表 算力最高的为主客户端"；"合并：……将两个组客户端合为一个组客户端"）----
        // 【概念一 · 应然】谁应该当主：候选集必须是两组的**全部成员**（含副客户端）。
        // 旧实现只比较两个主客户端，组里算力更高的副客户端永远无法当选，直接违反
        // "算力最高的为主客户端"；而分离选主（handleSplitRequest）早就是"在离组集合内选"，
        // 本处与它对齐。内存门槛的确定性降级兜底由 ComputeTable 内部统一负责。
        List<UUID> candidates = mergeCandidates(
                groups.membersOf(requesterGroup), groups.membersOf(targetGroup));
        ComputeTable.Selection election =
                computes.selectPrimaryOrRelaxed(candidates, config.minFreeMemoryBytes);
        UUID elected = election != null ? election.clientId() : null;
        if (election != null && election.memoryRelaxed()) {
            // 全员都不达内存门槛：规范"算力最高的为主客户端"优先于内存门槛（确定性降级）
            LOGGER.warn("合并选主：两组 {} 名候选均未达内存门槛 {}MB，按算力降级选出 {}（排序分 {}）",
                    candidates.size(), config.minFreeMemoryBytes / (1024 * 1024),
                    elected, computes.rankOf(elected));
        }
        // 【概念二 · 实然 / 本版本能力边界】谁能够**接管**：预同步 B 侧必须"当前就在跑
        // 集成服务端" —— 客户端 MergeClient.handlePlan 只认 self==newPrimary/oldPrimary，
        // 接管方要经 GroupHost 接收快照/增量并接进自己的组世界；副客户端没有组世界，
        // 一旦把它定为 newPrimary：MERGE_PLAN 无人可收、A 组主永不冻结让出，
        // 而 commit 仍把两组并到它名下 → 死组。故接管方只能从两个当前主客户端中产生。
        UUID newPrimary;
        if (elected != null && (elected.equals(requester) || elected.equals(targetPrimary))) {
            newPrimary = elected; // 应然 = 实然：规范"算力最高的为主客户端"达成
        } else {
            // 应然 ≠ 实然（算力最高者是副客户端，或两组都没上报算力）：
            // 退化为两个当前主客户端之间按同一套规则选强者接管 —— 不劣于旧实现，
            // 绝不出现"选出来的主比落选者更弱"的回归。
            ComputeTable.Selection takeover = computes.selectPrimaryOrRelaxed(
                    mergeCandidates(List.of(requester), List.of(targetPrimary)),
                    config.minFreeMemoryBytes);
            newPrimary = takeover != null ? takeover.clientId() : targetPrimary;
            if (elected != null) {
                LOGGER.warn("合并选主：应当当选者 {}（排序分 {}）是副客户端，无法在本版本接管；"
                        + "实际接管者 {}（排序分 {}）。下一步：需客户端侧实现“副→主就地晋升”"
                        + "（服务端推送 ROLE_ASSIGN(primary) → 客户端 LocalWorldLauncher 拉起本地组世界"
                        + " → 其余成员经 pendingRedirects 重定向）后，算力最高者才能真正当选",
                        elected, computes.rankOf(elected), newPrimary, computes.rankOf(newPrimary));
            } else {
                LOGGER.warn("合并选主：两组共 {} 名候选均未上报算力，无法判定应当当选者；"
                        + "实际接管者 {}（排序分 {}）",
                        candidates.size(), newPrimary, computes.rankOf(newPrimary));
            }
        }
        // 让出方 A = 不含接管方的那一组的当前主客户端 —— 两个角色因此恒为两个当前主客户端
        MergeRoles roles = rolesForTaker(newPrimary, requester, targetPrimary);
        if (roles == null) {
            conn.send(error(msg, "no_taker", "无可用接管方（当前主客户端状态异常）"));
            return;
        }
        UUID oldPrimary = roles.oldPrimary();
        if (!imsng.player_to_player.metadata.MetadataService.transferAllowed(requesterGroup)
                || !imsng.player_to_player.metadata.MetadataService.transferAllowed(targetGroup)) {
            conn.send(error(msg, "metadata_transfer_unsafe", "世界状态尚未通过接管核对，原组继续运行"));
            return;
        }

        MergeSession session = new MergeSession(requesterGroup, targetGroup, newPrimary, oldPrimary,
                groups.membersOf(oldPrimary));
        session.retry = retry != null && !retry.expired(now) ? retry : null;
        if (!session.preparingMembers.contains(oldPrimary)) {
            conn.send(error(msg, "busy", "合并准备期间原组已经变更"));
            return;
        }
        for (UUID member : session.preparingMembers) {
            session.participants.put(member, HelloHandler.connectionOf(member));
        }
        if (session.participants.get(requester) != conn
                || session.participants.get(targetPrimary) != targetConn || !session.participantsCurrent()) {
            conn.send(error(msg, "busy", "合并准备期间成员控制会话已变化"));
            return;
        }
        try {
            var verified = registry.planContact(session.plan, requesterGroup, targetGroup, request);
            if (verified != null) {
                session.initialContact = verified.contact();
                session.networkCurrent = verified.networkCurrent();
            }
        } catch (RuntimeException failure) {
            LOGGER.error("合并计划未能耐久登记", failure);
            conn.send(error(msg, "merge_unavailable", "合并计划登记失败，保留原组"));
            return;
        }
        if (session.initialContact == null) {
            staleRequests++;
            conn.send(error(msg, "contact_ended", "没有仍有效的真实占用冲突，保留原组"));
            LOGGER.debug("忽略过期合并申请，累计 {}", contactStats());
            return;
        }
        // 计算依赖有有效期。必须询问源计算服是否仍在访问，不能仅凭一次历史观测开始冻结。
        session.recheckContact = request.dependencyFrom() != null || request.blocker() != null
                && JsonUtil.getBoolean(msg.json(), "recheckContact", false);
        if (session.initialContact.dependencyFrom() != null) {
            dependencyPlans++;
            LOGGER.info("[P2P-DIAG] event=dependency_merge tx={} kind={} from={} to={}", session.mergeId,
                    session.initialContact.network() != null ? "network" : "coordinate",
                    session.initialContact.dependencyFrom().asString(), session.initialContact.requested().asString());
        } else if (session.initialContact.requested().equals(session.initialContact.blocker())) directPlans++;
        else neighborPlans++;
        sessions.put(session.mergeId, session);

        // 超时兜底：到点仍未 switched → 双方 MERGE_ABORT，A 继续运行
        session.timeoutTask = ThreadPools.scheduler().schedule(
                () -> expireSession(session, false),
                MERGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // 所有需要重定向的成员在旧世界仍运行时准备隧道；B 原组副客户端继续使用原连接。
        JsonObject plan = buildPlan(session);
        conn.send(msg.reply(MessageType.MERGE_PLAN, plan.deepCopy(), null));
        for (UUID member : session.preparingMembers) {
            if (member.equals(requester)) continue;
            ControlConnection recipient = session.participants.get(member);
            if (recipient != HelloHandler.connectionOf(member) || !recipient.isOpen()) {
                abort(session, "准备成员已离线");
                return;
            }
            recipient.send(ControlMessage.of(MessageType.MERGE_PLAN, plan.deepCopy()));
        }
        LOGGER.info("[P2P-DIAG] event=merge_plan tx={} group={} target={} primary={} source={} "
                        + "elected={} candidates={} preparing={} requested={} blocker={} 合并计划已下发 累计={}",
                session.mergeId, requesterGroup, targetGroup, newPrimary, oldPrimary, elected,
                candidates.size(), session.preparingMembers.size(), session.initialContact.requested().asString(),
                session.initialContact.blocker().asString(), contactStats());
    }

    /** 组装 MERGE_PLAN 消息体（双方收到同一份，靠 newPrimaryClientId 识别自己的角色）。 */
    private JsonObject buildPlan(MergeSession session) {
        JsonObject plan = new JsonObject();
        plan.addProperty("mergeId", session.mergeId.toString());
        plan.addProperty("startReceiver", true); // 复核前只预建传输，B 也须等中心放行。
        plan.addProperty("metadataVersion", session.metadataVersion);
        plan.addProperty("metadataTerm", session.metadataTerm);
        plan.addProperty("newPrimaryClientId", session.newPrimary.toString());
        plan.addProperty("oldPrimaryClientId", session.oldPrimary.toString());
        plan.addProperty("groupAId", session.groupA.toString());
        plan.addProperty("groupBId", session.groupB.toString());
        // 与提交时校验的名单取自同一份计划快照，接管端据此核验迁入玩家的最终状态。
        JsonArray sourceMembers = new JsonArray();
        for (UUID member : session.preparingMembers) {
            if (!member.equals(session.newPrimary)) sourceMembers.add(member.toString());
        }
        plan.add("sourceMembers", sourceMembers);
        JsonArray members = new JsonArray();
        for (UUID m : groups.membersOf(session.groupA)) {
            members.add(m.toString());
        }
        for (UUID m : groups.membersOf(session.groupB)) {
            members.add(m.toString());
        }
        plan.add("members", members);
        return plan;
    }

    /** 分片解压与坐标检查在工作池处理。迟到的旧连接永远不能给新的合并写数据。 */
    private void handleCheckpoint(ControlConnection conn, ControlMessage msg) {
        UUID id = parseUuid(JsonUtil.getString(msg.json(), "mergeId", ""));
        MergeSession session = id == null ? null : sessions.get(id);
        if (session == null || chunkData == null || saveCheckpoint == null
                || session.participants.get(session.oldPrimary) != conn) {
            conn.send(error(msg, "invalid_merge", "合并不存在或当前连接不是让出方"));
            return;
        }
        ThreadPools.io().execute(() -> {
            boolean accepted = false;
            try {
                MergeCheckpointBuffer buffer = session.checkpoint;
                String kind = JsonUtil.getString(msg.json(), "kind", "");
                boolean preview = "draft".equals(kind) || "reference".equals(kind);
                accepted = (!preview || config.prestageMergeCheckpoints)
                        && buffer != null && session.state == State.PRESYNCING
                        && session.participantsCurrent()
                        && buffer.offer(msg.json(), msg.binary(), registry, chunkData)
                        && session.state == State.PRESYNCING && session.participantsCurrent();
            } catch (RuntimeException invalid) {
                LOGGER.warn("拒绝合并 {} 的检查点分片", id, invalid);
            }
            JsonObject result = new JsonObject();
            result.addProperty("accepted", accepted);
            conn.send(msg.reply(MessageType.MERGE_CHECKPOINT, result, null));
        });
    }

    /** 只向双方当前控制会话提供结果。重启/重连必须重新取得中心授权和最新数据。 */
    private void handleStatus(ControlConnection conn, ControlMessage msg) {
        UUID id = parseUuid(JsonUtil.getString(msg.json(), "mergeId", ""));
        UUID peer = conn.peerId();
        if (id == null || peer == null || HelloHandler.connectionOf(peer) != conn) {
            conn.send(error(msg, "invalid_request", "合并编号或会话无效"));
            return;
        }
        MergeDecision known = registry.mergeDecision(id);
        JsonObject result = new JsonObject();
        result.addProperty("mergeId", id.toString());
        result.addProperty("canPublish", false);
        result.addProperty("decision", "unknown");
        if (known != null && (peer.equals(known.sourceId()) || peer.equals(known.targetId()))) {
            result.addProperty("decision", known.state().name().toLowerCase(java.util.Locale.ROOT));
            result.addProperty("sourceId", known.sourceId().toString());
            result.addProperty("targetId", known.targetId().toString());
            result.addProperty("tailDigest", known.tailDigest());
        }
        conn.send(msg.reply(MessageType.MERGE_STATUS, result, null));
    }

    // ------------------------------------------------------------ 阶段回报

    /** MERGE_PROGRESS：推进状态机；switched 即提交，failed 即中止。 */
    private synchronized void handleProgress(ControlConnection conn, ControlMessage msg) {
        UUID reporter = conn.peerId();
        UUID mergeId = parseUuid(JsonUtil.getString(msg.json(), "mergeId", ""));
        MergeSession session = mergeId != null ? sessions.get(mergeId) : null;
        if (reporter == null || session == null
                || !session.preparingMembers.contains(reporter)
                || HelloHandler.connectionOf(reporter) != conn) {
            return; // 未知会话 / 非当事方（入站不可信）：忽略
        }
        String phase = JsonUtil.getString(msg.json(), "phase", "");
        // 仅被询问的本轮主客户端可答复一次。迟到的阴性结果不得中止已进入预同步的世界。
        if ("contact_checked".equals(phase)
                && (session.state != State.RECHECKING || !session.awaitingContacts.remove(reporter))) return;
        if (session.state == State.COMMITTED) {
            // 成员只能用原计划绑定的控制连接确认。旧世界已断开允许旧主收尾，
            // 新世界已落地才算该成员完成合并。两者都不能取消已提交的写权转移。
            if (session.participants.get(reporter) == conn
                    && session.redirects.report(reporter, phase, JsonUtil.getBoolean(msg.json(), "success", false))) {
                finishRedirects(session, false, "source_offline");
            }
            return; // 提交后的迟到失败绝不能解冻旧写者
        }
        // 游戏切换不可能早于耐久提交，忽略不合时序的回执，包括伪造的失败回执。
        if ("source_left".equals(phase) || "redirected".equals(phase)) return;
        if (!session.participantsCurrent()) {
            abort(session, "预同步期间成员离线或控制会话已被替换");
            return;
        }
        boolean success = JsonUtil.getBoolean(msg.json(), "success", false);
        // 仅输出协议中的阶段名称；对端自由填写的 phase/detail 不应成为中心日志内容。
        String reportedPhase = switch (phase) {
            case "transport_ready", "contact_checked", "presync_started", "snapshot_done",
                    "caught_up", "switched", "failed" -> phase;
            default -> "unknown";
        };
        LOGGER.info("[P2P-DIAG] event=merge_progress tx={} peer={} phase={} success={} total_ms={}",
                mergeId, reporter, reportedPhase, success, session.elapsedMillis());
        if (!success || "failed".equals(phase)) {
            abort(session, "当事方回报失败: " + JsonUtil.getString(msg.json(), "detail", phase),
                    false, "participant_failure");
            return;
        }
        if (("caught_up".equals(phase) || "switched".equals(phase)) && session.metadataTerm > 0
                && !imsng.player_to_player.metadata.MetadataTransferBarrier.accepts(session.metadataVersion,
                    session.metadataTerm, JsonUtil.getLong(msg.json(), "metadataVersion", -1),
                    JsonUtil.getLong(msg.json(), "metadataTerm", -1), imsng.player_to_player.metadata.MetadataService.term())) {
            abort(session, "元数据版本或写入任期未通过接管屏障，原主继续运行");
            return;
        }
        switch (phase) {
            case "transport_ready" -> {
                // 能力只认本次会话两位主端各自的声明。旧端缺字段时保持原有后台预同步。
                if (session.state == State.PLANNED && JsonUtil.getBoolean(msg.json(), "boundarySync", false)) {
                    if (reporter.equals(session.oldPrimary)) session.sourceSupportsBoundary = true;
                    if (reporter.equals(session.newPrimary)) session.targetSupportsBoundary = true;
                }
                // 两个方向都可能存在真实需求。如果 A 已转身，但 B 仍需要 A 的区块，
                // 复用这次已建好的传输，只需任意一方给出有效阻塞即可继续。
                if (session.state == State.PLANNED && session.recheckContact && reporter.equals(session.groupB)
                        && JsonUtil.getBoolean(msg.json(), "recheckContact", false))
                    session.awaitingContacts.add(reporter);
                if (session.readiness.prepared(reporter)) {
                    if (!session.recheckContact) {
                        // 旧 v11 无反向查问能力。仍须查真实申请和当前占用，不能只凭预测合并。
                        startIfNeeded(session, session.groupA, List.of(session.initialContact));
                        return;
                    }
                    session.state = State.RECHECKING;
                    session.awaitingContacts.add(session.groupA);
                    if (session.initialContact.network() != null) session.awaitingContacts.add(session.groupB);
                    session.contactTimeout = ThreadPools.scheduler().schedule(() -> {
                        synchronized (MergeCoordinator.this) {
                            if (session.state == State.RECHECKING) abort(session, "复查区块申请超时");
                        }
                    }, Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                    JsonObject check = new JsonObject();
                    check.addProperty("mergeId", session.mergeId.toString());
                    check.addProperty("phase", "check_contact");
                    for (UUID primary : Set.copyOf(session.awaitingContacts)) {
                        JsonObject challenge = check.deepCopy();
                        var expected = session.networkCheck(primary);
                        if (expected != null) challenge.add("networkCheck", expected.toJson());
                        session.participants.get(primary).send(ControlMessage.of(MessageType.MERGE_PROGRESS, challenge));
                    }
                }
            }
            case "contact_checked" -> {
                List<MergeContact> contacts;
                try {
                    contacts = MergeContact.decode(msg.json());
                } catch (IllegalArgumentException invalid) {
                    abort(session, "复查区块申请应答无效");
                    return;
                }
                startIfNeeded(session, reporter, contacts);
            }
            case "presync_started" -> { /* 诊断事件，不允许倒退状态 */ }
            case "caught_up" -> {
                if (!session.newPrimary.equals(reporter) || session.state != State.PRESYNCING) return;
                session.targetDigest = JsonUtil.getString(msg.json(), "tailDigest", "");
                if (session.readiness.tailReceived(reporter)) commit(session);
            }
            // switched 由让出方 A 在"暂停 tick + 尾部增量已被 B 确认"后回报：
            // 只有双方屏障均已到齐且归属日志成功落盘，才允许 B 接管演算。
            case "switched" -> {
                if (!session.oldPrimary.equals(reporter) || session.state != State.PRESYNCING) return;
                session.sourceDigest = JsonUtil.getString(msg.json(), "tailDigest", "");
                session.checkpointChunks = JsonUtil.getInt(msg.json(), "checkpointChunks", -1);
                if (session.readiness.sourceFrozen(reporter)) commit(session);
            }
            default -> {
                // snapshot_done 等中间阶段：仅记日志（上面已 info），状态不回退
            }
        }
    }

    /** 唯一的预同步起点。触发格仍占用但玩家已经离开、或者另一个格仍在等待，
     * 必须同时核对计算进程和中心的两份证据。进入 PRESYNCING 后沿用既有冻结与提交协议。 */
    private void startIfNeeded(MergeSession session, UUID reporter, List<MergeContact> candidates) {
        UUID other = reporter.equals(session.groupA) ? session.groupB : session.groupA;
        // 真实区块冲突、指向确定坐标的访问仍可独立证明接触。命名网络没有坐标访问，
        // 必须分别确认本次计划的两个本地端点，而且整个准备期间两者均未撤销、换主或重领。
        MergeContact current = registry.currentContact(reporter, other, candidates.stream()
                .filter(candidate -> candidate.network() == null).toList());
        var expected = session.networkCheck(reporter);
        if (current == null && expected != null && candidates.contains(expected) && session.networkCurrent.getAsBoolean()) {
            session.networkConfirmed.add(reporter);
            if (session.networkConfirmed.size() == 2) current = expected;
        }
        if (current == null) {
            if (!session.awaitingContacts.isEmpty()) return;
            abort(session, "原版加载需求或区块占用冲突已消失", true);
            return;
        }
        if (session.contactTimeout != null) session.contactTimeout.cancel(false);
        session.awaitingContacts.clear();
        session.state = State.PRESYNCING;
        presyncStarts++;
        JsonObject start = new JsonObject();
        start.addProperty("mergeId", session.mergeId.toString());
        if (session.retry != null && session.retry.useBoundary(
                session.sourceSupportsBoundary, session.targetSupportsBoundary)) {
            session.boundarySync = true;
            start.addProperty("boundarySync", true);
            cancelTimeout(session);
            session.timeoutTask = ThreadPools.scheduler().schedule(
                    () -> expireSession(session, false), BOUNDARY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            LOGGER.info("[P2P-DIAG] event=merge_boundary_sync tx={} failures={} 两组确认冲突，转入冻结边界同步",
                    session.mergeId, session.retry.failures());
        }
        session.participants.get(session.newPrimary).send(ControlMessage.of(MessageType.MERGE_START, start.deepCopy()));
        session.participants.get(session.oldPrimary).send(ControlMessage.of(MessageType.MERGE_START, start));
        LOGGER.info("[P2P-DIAG] event=merge_presync tx={} group={} requested={} blocker={} total_ms={} 启动预同步 累计={}",
                session.mergeId, reporter, current.requested().asString(), current.blocker().asString(),
                session.elapsedMillis(), contactStats());
    }

    /** 提交合并：组表合并 + 注册表整组迁移 + 玩家表刷新 + MERGE_COMMIT 广播。 */
    private synchronized void commit(MergeSession session) {
        if (session.state == State.COMMITTED || session.state == State.ABORTED) {
            return; // 幂等（重复 switched 回报 / 与超时中止竞态）
        }
        if (!EnvironmentAdmissionGate.SERVER.sameRuntime(
                groups.primaryOf(session.groupA), groups.primaryOf(session.groupB))) {
            abort(session, "合并提交前运行环境版本已变化或版本证据缺失");
            return;
        }
        if (!session.readiness.tryCommit()) return;
        if (saveCheckpoint == null || chunkData == null || session.sourceDigest == null
                || !session.sourceDigest.matches("[0-9a-f]{64}") || !session.sourceDigest.equals(session.targetDigest)) {
            abort(session, "冻结尾部摘要不一致或检查点不可用");
            return;
        }
        long commitStarted = System.nanoTime();
        MergeDecision decision = session.plan.commit(session.sourceDigest);
        ExitCommitPayload checkpoint;
        try {
            checkpoint = session.checkpoint.seal(session.checkpointChunks);
        } catch (RuntimeException incomplete) {
            abort(session, "中心尚未收到完整的冻结检查点");
            return;
        }
        Set<UUID> preparedSource = new HashSet<>(session.preparingMembers);
        preparedSource.remove(session.newPrimary);
        // 两个现任主中只有让出方需要迁移。先在最终成员和区块清单上预构造提交报文，
        // 防止超长报文或磁盘故障发生在旧组已解散、新主还未收到提交的窗口。
        JsonObject commit = new JsonObject();
        commit.addProperty("mergeId", session.mergeId.toString());
        commit.addProperty("groupId", session.newPrimary.toString());
        commit.addProperty("primaryClientId", session.newPrimary.toString());
        commit.addProperty("tailDigest", decision.tailDigest());
        JsonArray inheritedChunks = new JsonArray();
        JsonArray inheritedClaims = new JsonArray();
        Set<UUID> detached = new HashSet<>();
        // 捕获的是同一次同步提交的边界。锁内不写诊断日志，完成后再一次性输出，
        // 将排队与校验、存档强制落盘、归属发布和广播区分开，避免误判成 P2P 传输耗时。
        class CommitTimes { long acquired, saveStart, saveEnd; }
        var cost = new CommitTimes();
        long beforeLocks = System.nanoTime();
        java.util.function.Supplier<GroupTable.GroupInfo> publish = () -> registry.finishMerge(
                decision, groups, preparedSource,
                group -> groupUnavailable.test(group) || !session.participantsCurrent(),
                (members, moving) -> {
                    cost.acquired = System.nanoTime();
                    JsonArray memberArray = new JsonArray();
                    for (UUID member : members) memberArray.add(member.toString());
                    commit.add("members", memberArray);
                    session.checkpoint.verifyCurrent();
                    // 只有本轮确实写入检查点的区块可读 P2P 快照。上次接管但从未消费的区块、
                    // 仅占用而尚未生成的区块也转移归属，须单独登记，避免多轮合并后退出漏报。
                    Set<ChunkKey> written = checkpoint.writtenChunks();
                    for (ChunkKey key : moving) {
                        (written.contains(key) ? inheritedChunks : inheritedClaims).add(key.asString());
                    }
                    if (written.size() != inheritedChunks.size())
                        throw new IllegalStateException("合并检查点包含已失去占用的区块");
                    commit.add("inheritedChunks", inheritedChunks);
                    commit.add("inheritedClaims", inheritedClaims);
                    // totalLen、type、jsonLen 各占 4 字节，按实际编码器的 UTF-8 长度检查。
                    if (JsonUtil.GSON.toJson(commit).getBytes(StandardCharsets.UTF_8).length
                            > Protocol.MAX_FRAME_BYTES - 12) {
                        throw new IllegalStateException("合并清单超过控制帧容量");
                    }
                    // 一次完整的源世界存盘先于归属切换。此后即使注册表写入失败，
                    // 也只是原主多了一份有效存盘，不会让接管方抢到写权。
                    cost.saveStart = System.nanoTime();
                    detached.addAll(saveCheckpoint.apply(checkpoint));
                    cost.saveEnd = System.nanoTime();
                });
        GroupTable.GroupInfo merged;
        try {
            merged = chunkData.withWriteBarrier(publish);
        } catch (RuntimeException failure) {
            LOGGER.error("合并 {} 无法提交区块归属，保留原组", session.mergeId, failure);
            abort(session, "区块迁移预检或归属日志写入失败");
            return;
        }
        if (merged == null) {
            abort(session, "组成员已变化或组正在退出、分离，原组继续运行");
            return;
        }
        long registered = System.nanoTime();
        session.state = State.COMMITTED;
        // 旧主需要在收到 COMMIT、排空玩家后才能停服。绑定计划中的连接，重登不能沿用。
        groups.environmentTails.open(session.participants.get(session.oldPrimary), merged, session.mergeId);
        cooldowns.remove(pairKey(session.groupA, session.groupB));
        // 仅延长登录排空阶段的互斥，超时释放会话时绝不能回滚已提交的区块归属。
        cancelTimeout(session);
        armLandingTimeout(session);
        commits++;
        session.checkpoint = null;
        // 只有接管端需要迁入清单。排除预同步期间已被 A 正常卸载、释放的区块。
        commit.remove("inheritedChunks");
        commit.remove("inheritedClaims");
        for (UUID member : merged.members()) {
            // 玩家表同步刷新组与端级别（规范：玩家表记录组客户端与主副等级）
            players.updateGroupRole(member, merged.groupId(),
                    member.equals(session.newPrimary) ? "primary" : "secondary");
            ControlConnection c = HelloHandler.connectionOf(member);
            if (c != null && c.isOpen()) {
                JsonObject message = commit.deepCopy();
                // 仅告知本人是否需要等待脚下地形。主端仍按已验证的玩家 NBT 决定如何恢复。
                if (detached.contains(member)) message.addProperty("detachedLogin", true);
                // 只向原组副端请求提前确认。既有成员、两位主端以及接入旧版中心的客户端不发送。
                if (session.preparingMembers.contains(member) && !member.equals(session.oldPrimary)
                        && !member.equals(session.newPrimary)) message.addProperty("reportDeparture", true);
                if (member.equals(session.newPrimary)) {
                    message.add("inheritedChunks", inheritedChunks);
                    message.add("inheritedClaims", inheritedClaims);
                }
                c.send(ControlMessage.of(MessageType.MERGE_COMMIT, message));
            }
        }
        LOGGER.info("[P2P-DIAG] event=merge_commit_cost tx={} seal_ms={} wait_ms={} validate_ms={} "
                        + "checkpoint_ms={} ownership_ms={} send_ms={}", session.mergeId,
                (beforeLocks - commitStarted) / 1_000_000, (cost.acquired - beforeLocks) / 1_000_000,
                (cost.saveStart - cost.acquired) / 1_000_000, (cost.saveEnd - cost.saveStart) / 1_000_000,
                (registered - cost.saveEnd) / 1_000_000, (System.nanoTime() - registered) / 1_000_000);
        LOGGER.info("[P2P-DIAG] event=merge_committed tx={} group={} members={} chunks={} "
                        + "claims_only={} waiting_followers={} total_ms={} 合并已提交 累计={}",
                session.mergeId, merged.groupId(), merged.members().size(),
                inheritedChunks.size(), inheritedClaims.size(), session.redirects.pendingFollowers(),
                session.elapsedMillis(), contactStats());
        // 合并后其他组也需要更新 Tab 中的分组和主客户端标识。
        permissions.pushAll();
        finishRedirects(session, false, "source_offline");
    }

    /** 取消任务时旧回调可能已在等协调器锁，必须在锁内二次核验阶段。 */
    private synchronized void expireSession(MergeSession session, boolean landing) {
        if (sessions.get(session.mergeId) != session || (session.state == State.COMMITTED) != landing) return;
        if (landing) {
            if (System.nanoTime() - session.landingDeadline < 0) return;
            finishRedirects(session, true, "landing_timeout");
        } else abort(session, "合并超时", false, "timeout");
    }

    private void armLandingTimeout(MergeSession session) {
        session.landingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REDIRECT_FLUSH_TIMEOUT_SECONDS);
        session.timeoutTask = ThreadPools.scheduler().schedule(
                () -> expireSession(session, true), REDIRECT_FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** 副端全部离开后可以关旧服。继续保留合并记录，防第三组计划覆盖尚未落地的 active。 */
    private void finishRedirects(MergeSession session, boolean forced, String logCause) {
        if (session.state != State.COMMITTED) return;
        ControlConnection source = HelloHandler.connectionOf(session.oldPrimary);
        boolean sourceOnline = source != null && source == session.participants.get(session.oldPrimary)
                && source.isOpen();
        var redirects = session.redirects;
        switch (redirects.next(sourceOnline, forced)) {
            case WAIT -> { }
            case RELEASE_SOURCE -> {
                // 旧主停服和副端登录并行，原主仍有完整的登录时限。取消后的超时回调会再检查截止点。
                cancelTimeout(session);
                armLandingTimeout(session);
                JsonObject drained = new JsonObject();
                drained.addProperty("mergeId", session.mergeId.toString());
                source.send(ControlMessage.of(MessageType.MERGE_DRAINED, drained));
                LOGGER.info("[P2P-DIAG] event=merge_source_released tx={} waiting_followers={} forced={} total_ms={}",
                        session.mergeId, redirects.pendingFollowers(), forced, session.elapsedMillis());
            }
            case COMPLETE -> {
                cancelTimeout(session);
                sessions.remove(session.mergeId);
                LOGGER.info("[P2P-DIAG] event=merge_drained tx={} group={} total_ms={}",
                        session.mergeId, session.newPrimary, session.elapsedMillis());
            }
            case INCOMPLETE -> {
                cancelTimeout(session);
                sessions.remove(session.mergeId);
                LOGGER.warn("[P2P-DIAG] event=merge_drain_incomplete tx={} group={} cause={} "
                                + "waiting_followers={} drain_sent={} total_ms={} 合并已提交，结束排空等待",
                        session.mergeId, session.newPrimary, logCause, redirects.pendingFollowers(),
                        redirects.released(), session.elapsedMillis());
            }
        }
    }

    /** 中止合并：双方 MERGE_ABORT，A 继续运行（规范"服务端取消合并"）。幂等。 */
    private synchronized void abort(MergeSession session, String reason) {
        abort(session, reason, false);
    }

    /** 需求自然消失时也必须耐久撤销已下发的计划，通知所有参与者释放预建传输。 */
    private synchronized void abort(MergeSession session, String reason, boolean contactEnded) {
        abort(session, reason, contactEnded, reason);
    }

    /** 保持发给参与方的协议原因不变，日志只记录服务端确定的原因。 */
    private synchronized void abort(MergeSession session, String reason, boolean contactEnded, String logReason) {
        if (session.state == State.COMMITTED) {
            finishRedirects(session, true, logReason);
            return;
        }
        if (session.state == State.ABORTED) {
            return;
        }
        State previous = session.state;
        session.state = State.ABORTED;
        if (session.contactTimeout != null) session.contactTimeout.cancel(false);
        if (contactEnded) {
            endedBeforeStart++;
            cooldowns.remove(pairKey(session.groupA, session.groupB));
        } else {
            long now = System.currentTimeMillis();
            session.retry = MergeRetry.after(session.retry, now, previous == State.PRESYNCING, session.boundarySync);
            cooldowns.put(pairKey(session.groupA, session.groupB), session.retry);
            purgeCooldowns(now);
        }
        session.checkpoint = null;
        try {
            registry.abortMerge(session.mergeId);
        } catch (RuntimeException failure) {
            // 未决计划绝不构成接管证明，重启恢复时会再次终结。
            LOGGER.error("合并 {} 中止记录写入失败，保留未提交状态", session.mergeId, failure);
        }
        session.readiness.abort();
        cancelTimeout(session);
        sessions.remove(session.mergeId);
        JsonObject json = new JsonObject();
        json.addProperty("mergeId", session.mergeId.toString());
        json.addProperty("reason", reason);
        if (contactEnded) json.addProperty("contactEnded", true);
        for (UUID party : session.preparingMembers) {
            ControlConnection c = HelloHandler.connectionOf(party);
            if (c != null && c.isOpen()) {
                c.send(ControlMessage.of(MessageType.MERGE_ABORT, json.deepCopy()));
            }
        }
        if (contactEnded) LOGGER.info("[P2P-DIAG] event=merge_withdrawn tx={} total_ms={} 预同步前撤回 累计={}",
                session.mergeId, session.elapsedMillis(), contactStats());
        else LOGGER.warn("[P2P-DIAG] event=merge_aborted tx={} stage={} total_ms={} cooldown_ms={} 合并已中止 原因={}",
                session.mergeId, previous, session.elapsedMillis(), session.retry.delayMillis(), logReason);
    }

    /**
     * 中止涉及某客户端/组的全部合并会话（P2PServerService 断连清理调用）。
     * 规范"若 B 追赶失败或断开，A 继续运行"。
     */
    public synchronized void abortInvolving(UUID clientId) {
        splits.abortInvolving(clientId);
        abortMergesInvolving(clientId, "peer_disconnected");
    }

    /** 正常退出仍需接管全部在线成员，不能复用异常掉线对分离成员发送失败的路径。 */
    synchronized void preparePrimaryExit(UUID groupId) {
        splits.supersedeForPrimaryExit(groupId);
        abortMergesInvolving(groupId, "primary_exit");
    }

    private void abortMergesInvolving(UUID clientId, String cause) {
        if (clientId == null) {
            return;
        }
        for (MergeSession session : sessions.values()) {
            if (session.involves(clientId)) {
                if (session.state == State.COMMITTED) {
                    session.redirects.discardFollower(clientId);
                    finishRedirects(session, false, "source_offline");
                } else abort(session, "当事方掉线: " + clientId, false, cause + " peer=" + clientId);
            }
        }
    }

    // ------------------------------------------------------------ 分离申请

    /**
     * SPLIT_REQUEST：主客户端发来的分离申请（规范"单端分离/组分离"）。
     * <p>
     * 检测（渲染区域无交集 10s）在主客户端侧完成（它拥有实时视距数据），服务端
     * prepare只预约边界并通知所有离组端断开旧游戏连接；源主完成旧holder卸载、
     * 最终写回与release后才commit。组表只在commit改变，不直接迁移仍加载的区块。
     * <p>
     * <b>组分离（多端，Phase 4）</b>：{@code departingClientIds} 携带多名离组成员时，
     * 服务端在离组集合内做算力分配（规范"分为两个组客户端……每个组内进行算力分配"，
     * {@link ComputeTable#selectPrimaryOrRelaxed} 与合并选主同一套规则），胜者直发
     * ROLE_ASSIGN(primary) 自立门户；其余成员的 ROLE_ASSIGN(secondary) 重定向指派
     * <b>暂存</b>到新主回报 {@code GROUP_WORLD_READY}（LAN 已发布）后冲刷 ——
     * 见 {@link #pendingRedirects}。单成员分离（departing=1）是其特例，无暂存环节。
     */
    private synchronized void handleSplitRequest(ControlConnection conn, ControlMessage msg) {
        UUID source = conn.peerId();
        String phase = JsonUtil.getString(msg.json(), "phase", "");
        if ("prepare".equals(phase) || "source_ready".equals(phase)) {
            if (groupUnavailable.test(source)) {
                conn.send(error(msg, "group_exiting", "组正在完成主客户端退出交接，暂不允许分离"));
                return;
            }
            for (MergeSession session : sessions.values()) {
                if (session.state != State.ABORTED && session.involves(source)) {
                    conn.send(error(msg, "busy", "该组已有合并事务"));
                    return;
                }
            }
        }
        splits.handle(conn, msg);
    }

    /**
     * GROUP_WORLD_READY：主客户端的组世界完成 LAN 发布（Phase 4）。
     * 冲刷该组暂存的副客户端重定向 —— 此刻新主已可接待隧道，重定向不再扑空。
     * 普通主客户端（无暂存项）的就绪通告是无害的空操作。
     */
    private void handleGroupWorldReady(ControlConnection conn, ControlMessage msg) {
        UUID reporter = conn.peerId();
        if (reporter == null || HelloHandler.connectionOf(reporter) != conn
                || !reporter.toString().equals(JsonUtil.getString(msg.json(), "groupId", ""))
                || !groups.markWorldReady(conn)) {
            return; // 只有本次主端的游戏隧道可以解除初次加入和交接重定向的等待。
        }
        // 口径：groupId == 主客户端 clientId，就绪方即组 id
        flushRedirects(reporter, "世界就绪");
    }

    /** 冲刷某组暂存的副客户端重定向（就绪通告与超时兜底竞争，remove 保证只发一次）。 */
    private void flushRedirects(UUID newGroupId, String cause) {
        PendingGroupRedirects.Entry pending = pendingRedirects.ready(newGroupId);
        if (pending == null || pending.members().isEmpty()) {
            return;
        }
        Set<UUID> followers = pending.currentMembers(newGroupId, groups::groupOf);
        UUID newPrimary = groups.primaryOf(newGroupId);
        if (newPrimary == null) {
            LOGGER.warn("重定向冲刷时新组 {} 已不存在，放弃（触发: {}）", newGroupId, cause);
            return;
        }
        JsonObject assign = new JsonObject();
        assign.addProperty("role", "secondary");
        assign.addProperty("groupId", newGroupId.toString());
        assign.addProperty("primaryClientId", newPrimary.toString());
        int sent = 0;
        for (UUID follower : followers) {
            ControlConnection c = HelloHandler.connectionOf(follower);
            if (c != null && c.isOpen() && newGroupId.equals(groups.groupOf(follower))) {
                c.send(ControlMessage.of(MessageType.ROLE_ASSIGN, assign.deepCopy()));
                sent++;
            }
        }
        // 发送只表示向控制连接投递，是否完成游戏登录仍以各副端日志为准。
        LOGGER.info("[P2P-DIAG] event=redirect_sent group={} primary={} queued={} current={} sent={} wait_ms={} 触发={}",
                newGroupId, newPrimary, pending.members().size(), followers.size(), sent, pending.waitedMillis(), cause);
    }

    /** 新主未就绪不能以超时为由盲目重连；给跟随成员一个明确的失败终点。 */
    private void failPendingRedirects(UUID group, PendingGroupRedirects.Entry expected) {
        PendingGroupRedirects.Entry pending = pendingRedirects.expire(group, expected);
        if (pending == null) return;
        Set<UUID> followers = pending.currentMembers(group, groups::groupOf);
        LOGGER.warn("[P2P-DIAG] event=redirect_timeout group={} queued={} current={} wait_ms={} 新主未按时就绪",
                group, pending.members().size(), followers.size(), pending.waitedMillis());
        JsonObject failure = new JsonObject();
        failure.addProperty("message", "分离后的主客户端尚未就绪，请稍后重新连接。");
        for (UUID member : followers) {
            ControlConnection connection = HelloHandler.connectionOf(member);
            if (connection != null && connection.isOpen() && group.equals(groups.groupOf(member)))
                connection.send(ControlMessage.of(MessageType.SPLIT_FAILED, failure.deepCopy()));
        }
    }

    // ------------------------------------------------- 选主（纯函数，包内可见便于单测）

    /** 合并预同步的双方角色：newPrimary = 接管方 B，oldPrimary = 让出方 A。 */
    record MergeRoles(UUID newPrimary, UUID oldPrimary) {
    }

    /**
     * 合并选主候选集 = 两组<b>全部成员</b>的并集（包内可见纯函数，便于单测）。
     * <p>
     * 规范依据："算力分配：重新分配此区域中的玩家的客户端等级（主客户端和副客户端）
     * 通过算力表 算力最高的为主客户端" —— 副客户端同样有当选资格，候选集不能只有
     * 两个主客户端。返回值按 UUID 字典序升序（TreeSet 去重 + 排序；选举本身与顺序无关，
     * 排序只为日志与测试可复现）。
     *
     * @param membersA 一组全部成员（{@code GroupTable.membersOf}；null 视为空）
     * @param membersB 另一组全部成员（同上）
     * @return 去重排序后的候选 id 列表（两参数均为空时返回空列表）
     */
    static List<UUID> mergeCandidates(Collection<UUID> membersA, Collection<UUID> membersB) {
        TreeSet<UUID> union = new TreeSet<>();
        addMembers(union, membersA);
        addMembers(union, membersB);
        return new ArrayList<>(union);
    }

    /** 并入非空成员（防御性过滤 null，表数据不信任）。 */
    private static void addMembers(Set<UUID> union, Collection<UUID> members) {
        if (members == null) {
            return;
        }
        for (UUID member : members) {
            if (member != null) {
                union.add(member);
            }
        }
    }

    /**
     * 由"接管方"推导预同步双方角色（包内可见纯函数，便于单测）。
     * <p>
     * 语义（与客户端 MergeClient 的 A/B 分工严格对应）：
     * <ul>
     *   <li>{@code newPrimary} = 接管方 B：合并后新组的主客户端。其集成服务端全程不中断，
     *       经 GroupHost 接收快照/增量，A 让出后两旧组的区块占用整组迁入它名下；</li>
     *   <li>{@code oldPrimary} = 让出方 A：<b>不含接管方的那一组</b>的当前主客户端。
     *       它冻结 tick → 发尾部增量 → 回报 switched → 降级为副客户端经隧道重连 B。</li>
     * </ul>
     * 两个角色因此恒为两个不同的<b>当前主客户端</b>（预同步协议不变式：
     * {@link #handleProgress} 只接受这两者回报，{@link #abort} 只通知这两者）。
     *
     * @param taker            接管方（必须恰为 requesterPrimary 或 targetPrimary 之一）
     * @param requesterPrimary 发起方组的当前主客户端（MERGE_PLAN reply 的接收方）
     * @param targetPrimary    目标组的当前主客户端（MERGE_PLAN 单发的接收方）
     * @return 角色对；输入非法（null / 两主相同 / taker 不是当前主客户端）返回 null，
     *         调用方应回 ERROR 而不是硬造一个会话
     */
    static MergeRoles rolesForTaker(UUID taker, UUID requesterPrimary, UUID targetPrimary) {
        if (taker == null || requesterPrimary == null || targetPrimary == null
                || requesterPrimary.equals(targetPrimary)) {
            return null;
        }
        if (taker.equals(requesterPrimary)) {
            return new MergeRoles(requesterPrimary, targetPrimary);
        }
        if (taker.equals(targetPrimary)) {
            return new MergeRoles(targetPrimary, requesterPrimary);
        }
        // 接管方不是当前主客户端（副客户端没有组世界，接不了预同步）
        return null;
    }

    // ------------------------------------------------------------ 工具

    /** 服务停止清理：中止全部会话并清空表。 */
    public void shutdown() {
        splits.shutdown();
        for (MergeSession session : sessions.values()) {
            abort(session, "服务端停止", false, "server_shutdown");
        }
        sessions.clear();
        cooldowns.clear();
        pendingRedirects.clear();
    }

    private void cancelTimeout(MergeSession session) {
        ScheduledFuture<?> task = session.timeoutTask;
        if (task != null) {
            task.cancel(false);
        }
    }

    /** 组对的冷却键（UUID 有序拼接，方向无关）。 */
    private static String pairKey(UUID a, UUID b) {
        return a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
    }

    /** 惰性清理超龄冷却条目（无定时器，借请求路径顺带做）。 */
    private void purgeCooldowns(long now) {
        cooldowns.entrySet().removeIf(e -> e.getValue().expired(now));
    }

    /** 防御性 UUID 解析：null / 格式非法返回 null 而非抛异常。 */
    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 构造保留 _rid 的 ERROR 应答。 */
    private static ControlMessage error(ControlMessage request, String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("code", code);
        out.addProperty("message", message);
        return request.reply(MessageType.ERROR, out, null);
    }
}
