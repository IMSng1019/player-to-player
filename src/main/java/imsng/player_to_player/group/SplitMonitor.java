package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.metadata.MetadataClient;
import imsng.player_to_player.metadata.MetadataEvents;
import imsng.player_to_player.metadata.MetadataRuntime;
import imsng.player_to_player.metadata.MetadataSnapshot;
import imsng.player_to_player.metadata.MetadataTransferFence;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.SimulationLinks;
import imsng.player_to_player.registry.SplitRegion;
import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import imsng.player_to_player.mixin.DistanceManagerAccess;
import imsng.player_to_player.mixin.MetadataDragonAccess;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Unit;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 分离监视器（Phase 3 单端分离，Phase 4 扩展为组分离；主客户端集成服务端侧）。
 * <p>
 * 规范判据："两个加载区域的渲染区块的周围 4 个区块的周围 4 个区块无交集并且
 * 时长达到 10s 时则将其分为两个组客户端"。
 * <p>
 * <b>候选分离与最终授权是两次检查。</b>候选判据沿用项目原有的保守矩形缓冲。
 * 计算同维度两渲染区域在 X、Z 两轴上的最近区块间距，任一轴超过两格即不直接相连。
 * 此处取两轴间距的最大值（切比雪夫距离），在对角线方向比两次四邻扩张保留更多连接。
 * 例如两轴间距均为 2 时，玩家仍属同一连通分量。该判断只需常数次矩形运算，
 * 不会读区块，也不会改变原版票据。详见 {@link #blocksIntersect}。
 * <p>
 * 进入候选的玩家仍需等待区域规划。原版生成邻域可沿对角传播，故规划还要复核
 * 实际占用、未完成申请、可重载区域与特殊票据。中心的逐区块申请始终检查目标和
 * 东西南北四个邻区。渲染矩形的缓冲不能替代这次校验，已满足计时条件也不保证
 * 一定能够在这一轮交接。
 * <p>
 * <b>组分离（Phase 4）</b>：把"间隙 ≤ 2 且同维度"视为连通边，对全组玩家做
 * <b>连通分量</b>划分 —— 不含主客户端本人的分量整体离组（规范"单端分离是特殊的
 * 组分离"：单人分量即单端分离，同一条代码路径）。分量的<b>成员构成</b>持续
 * {@value #SPLIT_HOLD_MILLIS} ms 不变才触发（成员进出视为交集变化，计时归零），
 * 新组内的算力分配（选主）由服务端裁决（它握有算力表权威数据）。
 * <p>
 * 达标后的两阶段分离动作（主线程采样，网络请求异步）：
 * <ol>
 *   <li>按实际已占用/未决区块构造完整加载岛；留组需求或特殊票据仍相连时延期；</li>
 *   <li>prepare只预约边界，服务端通知所有离组成员断开游戏连接，控制连接仍保持；</li>
 *   <li>DISCONNECT捕获最终玩家NBT并等待同一上行器的耐久确认；旧区块经过原版
 *       卸载链逐块最终写回并释放，局部未决加载以UNLOADED收束；</li>
 *   <li>确认玩家离线、所有权释放和旧holder移除后才commit；服务端此时改组并指派新主，
 *       新主重新申请区块并读取最终数据，绝不在旧主仍演算时直接迁移注册表。</li>
 * </ol>
 * 本实现复用耐久写回与加载门控，因此会有明确的等待阶段；完整影子实例热备仍是
 * 后续架构工作。超时不强制移交所有权，改走排空后回滚，避免旧副本继续写入。
 * <p>
 * 线程模型：{@link #tick} 在集成服务端主线程运行。约每秒检测一次候选，准备确认后每 tick 推进事务。
 * 序列化在主线程执行，上传和网络请求转交 IO 池。
 */
public final class SplitMonitor {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/split");

    /** 无交集须持续的时长（规范：10s）。 */
    static final long SPLIT_HOLD_MILLIS = 10_000;

    /** 候选分离时允许的最大单轴间距。 */
    private static final int MARGIN_CHUNKS = 2;
    /** 已生成区块重新加载仍需实体与光照邻域；保守留四圈，不能把活跃边缘当成历史世代外圈。 */
    private static final int RELOAD_EDGE_CHUNKS = 4;

    /** 1.20.4 EndDragonFight.tick 按末地主岛玩家增删的唯一一张票，等级为 33 - 9。 */
    private static final int DRAGON_TICKET_RADIUS = 9;
    private static final ChunkKey END_CENTER = new ChunkKey("minecraft:the_end", 0, 0);

    /** 源端准备过久时请求回滚；仍须排空旧holder后才能重连，服务端超时会展示明确失败界面。 */
    private static final long DRAIN_TIMEOUT_MILLIS = 60_000;

    /** 连续远离资格不因暂时准备失败重置；重试独立限速，仍不绕过任何迁移安全屏障。 */
    private static final SplitCandidateTracker candidates = new SplitCandidateTracker(SPLIT_HOLD_MILLIS, 2_000);

    /** 短重试不能把同一延期原因每两秒刷入日志；按候选与原因保留首条及每三十秒一条。 */
    private record DeferredDiagnostic(String reason, long loggedAt) { }
    private static final Map<String, DeferredDiagnostic> deferredDiagnostics = new HashMap<>();

    /** 分离请求已在途的分量签名（防重复发送；主线程标记，io 完成后回主线程摘除）。 */
    private static final Set<String> inFlight = new HashSet<>();

    /** 同一个宿主一次只处理一个分离事务，避免两个分量同时争用票据/所有权边界。 */
    private static volatile SplitOperation activeSplit;
    /** 终态已确认且本地加载围栏已解除后，才允许中心把暂离的源组玩家送回原 worker。 */
    private static SplitOperation pendingSourceResume;

    /** 按优先顺序尝试，确保同一事务只采用一种预约和排空策略。 */
    private enum SplitMode {
        FULL_ISLAND,       // 整个生成范围彼此独立
        END_ISLAND,        // 末地主岛连同当前龙战玩家整体迁出，不允许缩小预约或重载原组
        SAVED_ISLAND,      // 已经生成的离组区域可以独立重载
        SETTLED_FRINGE,    // 需要先清退留组一侧的闲置世代外圈
        RELOAD_SOURCE;     // 最后才允许留组玩家一起重载

        boolean compactDeparture() {
            return this == SAVED_ISLAND || this == SETTLED_FRINGE;
        }
    }

    private static final class SplitOperation {
        final UUID splitId = UUID.randomUUID();
        // 分离也使用完整维度轮次屏障，和预同步事务各自持有冻结，避免迟来的回滚解除停服隔离。
        final String freezeId = "split/" + splitId;
        final MinecraftServer server;
        final ControlConnection connection;
        final ChunkClaimClient claims;
        final UUID groupId;
        final String signature;
        final Map<UUID, ServerPlayer> departing;
        final Map<UUID, ServerPlayer> participants;
        final SplitMode mode;
        boolean playersGone;
        final Map<UUID, ChunkKey> participantLocations;
        final List<SplitRegion> regions;
        final Map<UUID, CompletableFuture<Void>> finalUploads = new HashMap<>();
        final long started = System.currentTimeMillis();
        final String metadataWorldId;
        final long metadataTerm;
        long metadataVersion;
        volatile boolean cancelRequested;
        boolean prepared;
        boolean sourceReloadConfirmed;
        boolean drainStarted;
        boolean ownsTickFreeze;
        boolean metadataFlushPending;
        boolean initialMetadataFlushed;
        boolean finalMetadataFlushed;
        boolean requestInFlight;
        boolean resolveStatus;
        long nextRequestAt;
        long nextProgressAt;

        SplitOperation(MinecraftServer server, ControlConnection connection, ChunkClaimClient claims,
                       UUID groupId, String signature, Map<UUID, ServerPlayer> departing,
                       Map<UUID, ServerPlayer> allPlayers, SplitMode mode,
                       List<SplitRegion> regions, MetadataSnapshot metadata) {
            this.server = server;
            this.connection = connection;
            this.claims = claims;
            this.groupId = groupId;
            this.signature = signature;
            this.departing = Map.copyOf(departing);
            this.mode = mode;
            this.participants = mode == SplitMode.RELOAD_SOURCE ? Map.copyOf(allPlayers) : this.departing;
            Map<UUID, ChunkKey> locations = new HashMap<>();
            allPlayers.forEach((id, player) -> locations.put(id, new ChunkKey(
                    player.serverLevel().dimension().location().toString(),
                    player.chunkPosition().x, player.chunkPosition().z)));
            this.participantLocations = Map.copyOf(locations);
            this.regions = List.copyOf(regions);
            this.metadataWorldId = metadata.worldId();
            this.metadataTerm = metadata.term();
            this.metadataVersion = metadata.version();
        }

        // 与服务端预约一致，包括四邻边界；否则边缘晚到claim会让服务端永远拒绝commit。
        boolean contains(ChunkKey key) { return regions.stream().anyMatch(region -> region.protects(key)); }
    }

    private SplitMonitor() {
    }

    /** 世界会话拆除时清空计时状态（幂等）。 */
    public static void reset() {
        candidates.clear();
        deferredDiagnostics.clear();
        inFlight.clear();
        activeSplit = null;
        pendingSourceResume = null;
    }

    /**
     * 约每秒一轮的分离检测（集成服务端主线程，GroupServerHooks 驱动；
     * 调用方已确认 server 是被接管的集成服务端）。
     */
    public static void tick(MinecraftServer server) {
        if (pendingSourceResume != null) {
            resumeSource(pendingSourceResume);
            return;
        }
        if (activeSplit != null) {
            // prepare应答可能等待数秒；此时玩家仍在旧世界活动，必须继续观察接近或成员变化。
            // 只采样和撤销旧资格，不允许第二笔事务；prepared后玩家已开始离组，按事务推进即可。
            if (!activeSplit.prepared) sampleDepartingComponents(server);
            advanceSplit(server);
            return;
        }
        ChunkClaimClient claims = GroupRuntime.claims();
        ControlConnection conn = GroupRuntime.conn();
        UUID groupId = GroupRuntime.activeGroupId();
        if (claims == null || conn == null || !conn.isOpen() || groupId == null) {
            return;
        }
        PortalPreloader.pruneCrossings(claims, net.minecraft.Util.getMillis());
        // 即使采用单组也要回收传送门历史。只停止产生新的距离分离，不跳过已有事务的收尾。
        if (NodeContext.get().config().singleComputeGroup) return;
        List<List<ServerPlayer>> components = sampleDepartingComponents(server);
        int viewDistance = server.getPlayerList().getViewDistance();
        long now = System.nanoTime() / 1_000_000;
        for (List<ServerPlayer> component : components) {
            String signature = signatureOf(component);
            if (inFlight.contains(signature)) continue;
            if (candidates.tryBegin(signature, now)) {
                inFlight.add(signature);
                initiateSplit(server, conn, claims, groupId, signature, component, viewDistance);
                if (activeSplit != null) break;
            }
        }
    }

    /** 普通检测与prepare在途时共用拓扑采样，接近后再次远离必须重新取得十秒连续资格。 */
    private static List<List<ServerPlayer>> sampleDepartingComponents(MinecraftServer server) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.size() < 2) {
            candidates.clear(); // 只剩主客户端本人，无从分离
            deferredDiagnostics.clear();
            return List.of();
        }
        UUID hostId = NodeContext.get().clientId(); // 主客户端的控制协议档案身份
        if (players.stream().anyMatch(player -> canonicalId(player) == null || !stableForSplit(player))) {
            // 死亡画面仍属于原连接，坠入虚空到真正扣完血也有数秒。不能用这个短暂
            // 位置建立新组，更不能继承死前已满十秒的分离资格。
            candidates.clear();
            deferredDiagnostics.clear();
            return List.of();
        }
        int viewDistance = server.getPlayerList().getViewDistance();

        // 连通分量划分（组内玩家数量级为个位数，O(n²) 并查集足够）
        List<List<ServerPlayer>> components = computeComponents(players, viewDistance);
        if (components.size() <= 1) {
            candidates.clear(); // 全组仍连通：所有计时归零（规范要求"持续"）
            deferredDiagnostics.clear();
            return List.of();
        }
        // 先收集全部候选再尝试准备：即使首个分量开始事务，也不能因提前break丢掉其他分量。
        Set<String> currentSignatures = new HashSet<>();
        List<List<ServerPlayer>> departing = new ArrayList<>();
        for (List<ServerPlayer> component : components) {
            if (component.stream().anyMatch(p -> hostId.equals(canonicalId(p)))) {
                continue;
            }
            currentSignatures.add(signatureOf(component));
            departing.add(component);
        }
        candidates.retainAll(currentSignatures);
        deferredDiagnostics.keySet().retainAll(currentSignatures);
        return departing;
    }

    // ------------------------------------------------------------ 判定

    /** 以同维度且两轴间距都不超过两格为连通边，使用并查集划分玩家连通分量。 */
    private static List<List<ServerPlayer>> computeComponents(List<ServerPlayer> players,
                                                              int viewDistance) {
        int n = players.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            parent[i] = i;
        }
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                ServerPlayer a = players.get(i);
                ServerPlayer b = players.get(j);
                // 跨维度不算交集（规范语义：渲染区块是维度内概念）
                if (a.serverLevel() == b.serverLevel()
                        && blocksIntersect(a.chunkPosition().x, a.chunkPosition().z,
                        b.chunkPosition().x, b.chunkPosition().z, viewDistance)) {
                    union(parent, i, j);
                }
            }
        }
        // 物理范围之外，持续互访的两台机器也必须由同一组演算。先合并依赖分量，
        // 让对应候选失去连续分离资格，不能在依赖刚消失的下一刻立刻拆开。
        var claims = GroupRuntime.claims();
        if (claims != null) {
            SimulationLinks links = claims.machines.local();
            if (links.saturated()) return List.of(players);
            if (!links.edges().isEmpty() || !links.networks().isEmpty()) unionDependencies(parent, players.stream()
                    .map(p -> playerDemand(p, viewDistance + RELOAD_EDGE_CHUNKS)).toList(), links);
        }
        Map<Integer, List<ServerPlayer>> byRoot = new HashMap<>();
        for (int i = 0; i < n; i++) {
            byRoot.computeIfAbsent(find(parent, i), r -> new ArrayList<>()).add(players.get(i));
        }
        return new ArrayList<>(byRoot.values());
    }

    /**
     * 以区块为依赖端点。中间一列可能远离任何玩家，故须遍历整张连通图，不能只比较玩家对。
     * 每条有向访问对共处约束都是双向的。只走内存快照，不会为远端或其他维度加载任何列。
     */
    static void unionDependencies(int[] parent, List<SplitRegion> demands, SimulationLinks links) {
        Map<ChunkKey, List<ChunkKey>> adjacent = new HashMap<>();
        for (var edge : links.connections()) {
            adjacent.computeIfAbsent(edge.source(), ignored -> new ArrayList<>()).add(edge.target());
            adjacent.computeIfAbsent(edge.target(), ignored -> new ArrayList<>()).add(edge.source());
        }
        var visited = new HashSet<ChunkKey>();
        var queue = new java.util.ArrayDeque<ChunkKey>();
        for (var seed : adjacent.keySet()) {
            if (!visited.add(seed)) continue;
            int first = -1;
            queue.add(seed);
            while (!queue.isEmpty()) {
                var key = queue.removeFirst();
                for (int i = 0; i < demands.size(); ++i) {
                    if (!demands.get(i).contains(key)) continue;
                    if (first < 0) first = i;
                    else union(parent, first, i);
                }
                for (var next : adjacent.get(key)) if (visited.add(next)) queue.add(next);
            }
        }
        for (int i = 0; i < parent.length; ++i) parent[i] = find(parent, i);
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]]; // 路径减半
            i = parent[i];
        }
        return i;
    }

    private static void union(int[] parent, int a, int b) {
        parent[find(parent, a)] = find(parent, b);
    }

    /** 分量签名：成员 UUID 排序拼接（成员进出 → 签名变化 → 计时归零）。 */
    private static String signatureOf(List<ServerPlayer> component) {
        TreeSet<String> ids = new TreeSet<>();
        for (ServerPlayer p : component) {
            ids.add(p.getUUID().toString());
        }
        StringJoiner joiner = new StringJoiner("|");
        ids.forEach(joiner::add);
        return joiner.toString();
    }

    /**
     * 检查两玩家是否仍落在同一分离缓冲范围内。
     * <p>
     * 每个玩家的渲染方形以所在区块为中心，半边长为 viewDistance。
     * 两个中心在单轴上的距离扣除两倍半边长后，得到两方形的最近区块间距。
     * 若两方形已在该轴重叠，间距记为零。只有两轴间距都不超过
     * {@link #MARGIN_CHUNKS} 才保留这条连通边。
     * 跨维度的玩家在调用前单独处理。
     * 这一步仅确定连通分量。交接范围仍以实际区块需求和服务端预约为准。
     * <p>
     * 抽成纯静态方法是为了可单测：本包在单元测试环境无法构造 {@code ServerPlayer}。
     */
    static boolean blocksIntersect(int ax, int az, int bx, int bz, int viewDistance) {
        int size = viewDistance; // 半边长（渲染矩形边长 = 2*size+1）
        int gapX = Math.max(0, Math.abs(ax - bx) - 2 * size);
        int gapZ = Math.max(0, Math.abs(az - bz) - 2 * size);
        return Math.max(gapX, gapZ) <= MARGIN_CHUNKS;
    }

    // ------------------------------------------------------------ 执行

    /** 规划完整占用岛后预约，直到旧玩家、最终上行、claim和holder全部排空才允许提交。 */
    private static void initiateSplit(MinecraftServer server, ControlConnection conn,
                                      ChunkClaimClient claims, UUID groupId, String signature,
                                      List<ServerPlayer> component, int viewDistance) {
        String unsafeMetadata = metadataRejection(server, null);
        if (unsafeMetadata != null) {
            inFlight.remove(signature);
            logDeferred(signature, unsafeMetadata);
            return;
        }
        MetadataSnapshot metadata = MetadataClient.snapshot();
        List<SplitRegion> departingDemand = new ArrayList<>();
        List<SplitRegion> remainingDemand = new ArrayList<>();
        List<SplitRegion> departingReloadDemand = new ArrayList<>();
        List<SplitRegion> remainingReloadDemand = new ArrayList<>();
        Map<UUID, ServerPlayer> departing = new HashMap<>();
        Map<UUID, ServerPlayer> allPlayers = new HashMap<>();
        // 实际claim岛覆盖已发生的依赖，额外需求矩形覆盖准备消息在途时尚未补齐的世代边缘。
        int radius = viewDistance + ChunkStatus.maxDistance() + 2;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = canonicalId(player);
            if (id == null) { inFlight.remove(signature); return; }
            allPlayers.put(id, player);
            SplitRegion demand = playerDemand(player, radius);
            SplitRegion reloadDemand = playerDemand(player, viewDistance + RELOAD_EDGE_CHUNKS);
            if (component.contains(player)) {
                departing.put(id, player);
                departingDemand.add(demand);
                departingReloadDemand.add(reloadDemand);
            } else {
                remainingDemand.add(demand);
                remainingReloadDemand.add(reloadDemand);
            }
        }
        java.util.Optional<List<SplitRegion>> planned;
        Set<ChunkKey> tracked = claims.trackedKeysSnapshot();
        List<SplitRegion> specialTickets;
        SplitMode mode = SplitMode.FULL_ISLAND;
        try {
            boolean wholeEnd = movesEntireEnd(departingDemand, remainingDemand)
                    && claims.isClaimed(END_CENTER) && MetadataRuntime.hasDragonAuthority(server);
            TicketRegions tickets = specialTicketRegions(server, tracked, wholeEnd);
            specialTickets = tickets.fixed();
            if (tickets.dragon() != null) {
                departingDemand.add(tickets.dragon());
                mode = SplitMode.END_ISLAND;
            }
            planned = SplitRegionPlan.plan(tracked, departingDemand, remainingDemand, specialTickets);
        } catch (IllegalArgumentException | IllegalStateException unsafeTickets) {
            inFlight.remove(signature);
            logDeferred(signature, "无法安全规划特殊票据范围: " + unsafeTickets);
            return;
        }
        if (planned.isEmpty() && mode != SplitMode.END_ISLAND
                && SplitRegionPlan.reloadDemandSeparated(departingReloadDemand, remainingReloadDemand)) {
            String notReady = reloadReadinessProblem(server, viewDistance);
            if (notReady != null) {
                inFlight.remove(signature);
                logDeferred(signature, "等待普通加载范围完整生成后规划交接", notReady);
                return;
            }
            // 离组端的 FULL 及保存链都已就绪，可按重载边缘找岛。仍预约整座实际占用岛，
            // 并给留组玩家保留全部世代半径：只缩离组一侧，避免留组的 PLAYER 票据继续
            // 保有离组 holder 而无法完成排空。
            planned = SplitRegionPlan.plan(tracked, departingReloadDemand, remainingDemand, specialTickets);
            mode = SplitMode.SAVED_ISLAND;
            if (planned.isEmpty()) {
                // 生成已经完成，但两侧原版 PLAYER 传播范围仍然相接。额外保留至 BIOMES，
                // 只允许在留组侧不再需要的结构起点外圈执行一次受控的原版卸载。
                int keepRadius = retainedRadius(viewDistance);
                var retained = allPlayers.entrySet().stream().filter(e -> !departing.containsKey(e.getKey()))
                        .map(e -> playerDemand(e.getValue(), keepRadius)).toList();
                planned = SplitRegionPlan.planSettled(departingReloadDemand, retained, specialTickets);
                mode = SplitMode.SETTLED_FRINGE;
            }
            if (planned.isEmpty()) {
                List<SplitRegion> allDemand = new ArrayList<>(departingDemand);
                allDemand.addAll(remainingDemand);
                planned = SplitRegionPlan.planReload(tracked, allDemand, specialTickets);
                mode = SplitMode.RELOAD_SOURCE;
            }
        }
        if (planned.isEmpty()) {
            inFlight.remove(signature);
            // 把实际规划输入留在计算进程日志中；只写“区域相连”无法区分生成依赖边缘、
            // 旧占用尚未释放和传送门等特殊票据，容易把不同延期原因误认为距离计时失效。
            logDeferred(signature, "完整加载岛尚不可交接", "tracked=" + tracked.size()
                    + " departing=" + describeRegions(departingDemand) + " remaining=" + describeRegions(remainingDemand)
                    + " specialTickets=" + describeRegions(specialTickets));
            return;
        }
        // 玩家视距看不到的中间机器仍可能落在真实交接边界内，覆盖完整岛、收窄和全组重载。
        if (claims.machines.preventsSplit(planned.get(), mode == SplitMode.RELOAD_SOURCE)) {
            inFlight.remove(signature);
            logDeferred(signature, "交接区域仍有跨区块计算依赖");
            candidates.forget(signature);
            return;
        }
        SplitOperation operation = new SplitOperation(server, conn, claims, groupId,
                signature, departing, allPlayers, mode, planned.get(), metadata);
        // 必须在发prepare前登记：离组端收到服务端通知后可能比prepared应答更早断线。
        activeSplit = operation;
        LOGGER.info("分离开始准备: split={} 离组人数={} 交接模式={} 暂离人数={} 完整区域={}",
                operation.splitId, departing.size(), mode, operation.participants.size(), operation.regions);
        sendPhase(operation, "prepare");
    }

    private static UUID canonicalId(ServerPlayer player) {
        return LocalPermissions.canonicalMemberId(player.getUUID(), player.getGameProfile().getName());
    }

    private static boolean stableForSplit(ServerPlayer player) {
        // 分离同样需要完整落袋。否则原版在移除旧监听器时才归还的物品可能迟于最终快照。
        return player.isAlive() && !player.wonGame && !PresyncSender.hasOpenItems(player)
                && (player.isSpectator() || player.getY() >= player.serverLevel().getMinBuildHeight());
    }

    /** 即时重生可能完全落在两次距离采样之间。旧实体的准备结果也不能交给新实体。 */
    static void onRespawn(ServerPlayer previous) {
        candidates.clear();
        deferredDiagnostics.clear();
        SplitOperation operation = activeSplit;
        if (operation != null && operation.server == previous.server && !operation.drainStarted) {
            operation.cancelRequested = true;
        }
    }

    private static SplitRegion playerDemand(ServerPlayer player, int radius) {
        ChunkPos pos = player.chunkPosition();
        return new SplitRegion(player.serverLevel().dimension().location().toString(),
                pos.x - radius, pos.x + radius, pos.z - radius, pos.z + radius);
    }

    /**
     * 重载的前提是普通 PLAYER 加载需求已经有完整 FULL 数据，而非只完成了玩家中心
     * 一块。否则排空会取消外缘生成，重连又从 ProtoChunk 开始生成十二圈依赖，再次把
     * 两组连接。此处仅做主线程只读检查；最终耐久性仍由正常卸载写回和 ACK 保证。
     */
    private static String reloadReadinessProblem(MinecraftServer server, int viewDistance) {
        int radius = viewDistance + 2; // PLAYER 31 → FULL 33 的两圈原版必要依赖。
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isSpectator() && !player.serverLevel().getGameRules()
                    .getBoolean(GameRules.RULE_SPECTATORSGENERATECHUNKS)) continue;
            ChunkPos center = player.chunkPosition();
            var holders = ((ChunkMapSplitAccess) player.serverLevel().getChunkSource().chunkMap)
                    .player_to_player$updatingChunks();
            for (int x = center.x - radius; x <= center.x + radius; x++) {
                for (int z = center.z - radius; z <= center.z + radius; z++) {
                    var holder = holders.get(ChunkPos.asLong(x, z));
                    var saved = holder == null ? null : holder.getChunkToSave();
                    if (holder == null || holder.getFullChunk() == null || saved == null || !saved.isDone()
                            || saved.isCompletedExceptionally() || saved.getNow(null) == null
                            || saved.getNow(null).getStatus() != ChunkStatus.FULL) {
                        return player.serverLevel().dimension().location() + " chunk=" + x + "," + z;
                    }
                }
            }
        }
        return null;
    }

    private record TicketRegions(List<SplitRegion> fixed, SplitRegion dragon) { }

    /** 仅离组玩家需要主岛、且末地无人留组时才考虑迁移龙战；区块所有权和模拟权另行复核。 */
    static boolean movesEntireEnd(List<SplitRegion> departing, List<SplitRegion> remaining) {
        return departing.stream().anyMatch(region -> region.contains(END_CENTER))
                && remaining.stream().noneMatch(region -> region.dimension().equals(END_CENTER.dimension()));
    }

    /**
     * 只放行PLAYER和加载管线自己的LIGHT/UNKNOWN短期票据。PORTAL、FORCED
     * 以及任何模组自定义票据都保守视为独立加载需求。龙战票据仅允许随完整主岛迁移。
     * 票据影响随距离递增；33为FULL门槛，另外加maxDistance覆盖世代依赖边缘。
     */
    private static TicketRegions specialTicketRegions(MinecraftServer server, Set<ChunkKey> tracked,
                                                       boolean transferDragon) {
        List<SplitRegion> result = new ArrayList<>();
        SplitRegion dragon = null;
        Set<ChunkKey> portalCenters = new HashSet<>();
        for (ServerLevel level : server.getAllLevels()) {
            var tickets = ((DistanceManagerAccess) level.getChunkSource().chunkMap
                    .getDistanceManager()).player_to_player$tickets();
            for (var entry : tickets.long2ObjectEntrySet()) {
                for (Ticket<?> ticket : entry.getValue()) {
                    TicketType<?> type = ticket.getType();
                    if (type == TicketType.PLAYER || type == TicketType.LIGHT || type == TicketType.UNKNOWN) continue;
                    ChunkPos pos = new ChunkPos(entry.getLongKey());
                    if (type == TicketType.PORTAL) {
                        portalCenters.add(new ChunkKey(level.dimension().location().toString(), pos.x, pos.z));
                    }
                    int radius = Math.max(0, 33 - ticket.getTicketLevel()) + ChunkStatus.maxDistance() + 2;
                    // 超大自定义票据保守保护整组，不尝试构造无界预约范围。
                    if (radius > 128) throw new IllegalStateException("特殊票据影响范围过大，不能安全分离");
                    SplitRegion region = new SplitRegion(level.dimension().location().toString(),
                            pos.x - radius, pos.x + radius, pos.z - radius, pos.z + radius);
                    if (transferDragon && type == TicketType.DRAGON && level.dimension() == Level.END
                            && level.getDragonFight() != null && pos.x == 0 && pos.z == 0
                            && ticket.getTicketLevel() == 33 - DRAGON_TICKET_RADIUS) {
                        dragon = region;
                    } else {
                        result.add(region);
                    }
                }
            }
        }
        result.addAll(PortalPreloader.machineRegions(tracked, portalCenters, net.minecraft.Util.getMillis()));
        return new TicketRegions(result, dragon);
    }

    /** DISCONNECT仍持有有效实体，在原版移除玩家前捕获真正最后的状态，而不是10秒前快照。 */
    public static void onPlayerDisconnect(MinecraftServer server, ServerPlayer player) {
        SplitOperation operation = activeSplit;
        if (operation == null || operation.server != server) return;
        for (Map.Entry<UUID, ServerPlayer> departing : operation.participants.entrySet()) {
            if (departing.getValue() != player && !departing.getKey().equals(canonicalId(player))) continue;
            // prepare 在途仍可受伤或重生。必须保留最后真实存档，但不能把死亡现场提交为新组落点。
            if (departing.getValue() != player || !stableForSplit(player)) operation.cancelRequested = true;
            PlayerStateUploadService uploads = GroupRuntime.playerUploads();
            if (uploads == null) {
                operation.cancelRequested = true;
                return;
            }
            ChunkKey location = new ChunkKey(player.serverLevel().dimension().location().toString(),
                    player.chunkPosition().x, player.chunkPosition().z);
            if (!operation.contains(location)) operation.cancelRequested = true;
            if (operation.mode != SplitMode.FULL_ISLAND
                    && !location.equals(operation.participantLocations.get(departing.getKey()))) {
                // 准备通知在途时仍可能发生传送/跨区块移动；原先验证为FULL的范围此时
                // 已不覆盖新落点。保留最终玩家状态并回滚重连，不能提交后再制造生成桥。
                operation.cancelRequested = true;
                LOGGER.info("分离期间玩家已离开准备区块，完成写回后取消分离: split={} player={}",
                        operation.splitId, departing.getKey());
            }
            try {
                CompletableFuture<Void> saved = uploads.offerConfirmed(departing.getKey(),
                        player.saveWithoutId(new CompoundTag()));
                operation.finalUploads.put(departing.getKey(), saved);
                saved.whenComplete((ignored, failure) -> {
                    if (failure != null) operation.cancelRequested = true;
                });
            } catch (RuntimeException snapshotFailure) {
                // 模组玩家NBT/执行器失败不能从DISCONNECT钩子抛出并打断原版移除玩家。
                operation.cancelRequested = true;
                LOGGER.error("离组最终玩家快照失败，分离转安全回滚: split={} 玩家={}",
                        operation.splitId, departing.getKey(), snapshotFailure);
            }
            return;
        }
    }

    /** 服务端超时只请求取消；在源holder排空前仍保留fence，不提前恢复旧写者。 */
    public static void requestCancel(UUID splitId) {
        SplitOperation operation = activeSplit;
        if (operation != null && operation.splitId.equals(splitId)) operation.cancelRequested = true;
    }

    /** 资格按秒检查，已经冻结的事务每 tick 看一次完成条件，避免单纯等待采样周期。 */
    static boolean busy() {
        return activeSplit != null || pendingSourceResume != null;
    }

    static boolean draining() {
        var operation = activeSplit;
        return operation != null && operation.prepared;
    }

    /** 无主线程等待网络。网络失败转 status，绝不把未知 commit 结果当作回滚。 */
    private static void advanceSplit(MinecraftServer server) {
        SplitOperation operation = activeSplit;
        if (operation == null || operation.server != server) return;
        long now = System.currentTimeMillis();
        if (now - operation.started > DRAIN_TIMEOUT_MILLIS) operation.cancelRequested = true;
        // 预约网络往返期间世界仍然可能推进。即使后来卸载使端点消失，本次撤销决定也不能反转。
        if (operation.claims.machines.preventsSplit(operation.regions, operation.mode == SplitMode.RELOAD_SOURCE))
            operation.cancelRequested = true;
        if (operation.requestInFlight || now < operation.nextRequestAt) return;
        if (operation.resolveStatus) { sendPhase(operation, "status"); return; }
        if (!operation.prepared) return;
        if (operation.metadataFlushPending) return; // 异步尾部/版本确认尚未完成，不把其临时暂停误作失败。
        if (!operation.cancelRequested) {
            String reason = metadataRejection(server, operation);
            if (reason != null) {
                operation.cancelRequested = true;
                LOGGER.warn("分离期间元数据屏障失效，转安全取消: split={} reason={}", operation.splitId, reason);
            }
        }
        boolean playersGone = server.getPlayerList().getPlayers().stream().noneMatch(player -> {
            UUID id = canonicalId(player);
            return operation.participants.containsValue(player)
                    || (id != null && operation.participants.containsKey(id));
        });
        operation.playersGone = playersGone;
        if (!operation.drainStarted) {
            // 尚未撤销任何本地加载岛时可直接取消预约，原组始终是唯一写者。
            if (operation.cancelRequested) { sendPhase(operation, "cancel"); return; }
            if (!operation.initialMetadataFlushed) return;
            if (operation.mode == SplitMode.END_ISLAND) {
                // 玩家断开与 prepared 应答可能乱序。直到全部离线，并确认冻结尾部已持久化，
                // 才能在冻结的世界中补做原版无人分支；否则龙战 tick 已停，票据会永久保住岛。
                if (!playersGone) return;
                ServerLevel end = server.getLevel(Level.END);
                if (end == null || !end.players().isEmpty() || end.getDragonFight() == null) {
                    operation.cancelRequested = true;
                    return;
                }
                // 清理尚未等到下一次 20 tick 扫描的旧 BossBar 观察者，避免解冻时重建旧票。
                ((MetadataDragonAccess) end.getDragonFight()).player_to_player$dragonEvent().removeAllPlayers();
                end.getChunkSource().removeRegionTicket(TicketType.DRAGON, new ChunkPos(0, 0),
                        DRAGON_TICKET_RADIUS, Unit.INSTANCE);
            }
            operation.claims.beginSplitDrain(operation::contains);
            operation.drainStarted = true;
        }
        boolean claimsGone = operation.claims.isSplitDrained();
        boolean holdersGone = claimsGone && holdersDrained(operation);
        boolean playersSaved = operation.finalUploads.size() == operation.participants.size()
                && operation.finalUploads.values().stream()
                .allMatch(future -> future.isDone() && !future.isCompletedExceptionally());
        if (operation.mode == SplitMode.SETTLED_FRINGE && operation.cancelRequested && playersGone && !operation.resolveStatus) {
            // 确认仍在 prepare 阶段且只打算回滚。若离组区域出现新票据，不能为等它消失
            // 永久冻结。此处不移交任何已有写权，原组重连仍需经各坐标的可靠释放屏障。
            // commit 应答不明时 advanceSplit 的 status 分支优先处理，不能在此猜测提交结果。
            operation.claims.cancelSplitDrain();
            sendPhase(operation, "cancel");
            return;
        }
        if (playersGone && claimsGone && holdersGone && (playersSaved || operation.cancelRequested)) {
            if (!operation.cancelRequested && !operation.finalMetadataFlushed) {
                flushMetadataTail(operation, true);
                return;
            }
            MetadataSnapshot currentMetadata = MetadataClient.snapshot();
            if (!operation.cancelRequested && (currentMetadata == null
                    || currentMetadata.version() < operation.metadataVersion)) return;
            // 回滚的ROLE_ASSIGN可能经另一条连接先于本端cancel ACK到达。只有旧holder已全清
            // 才在发cancel前解除本地fence；服务端预约此刻仍阻止旧组提前重占，安全性不变。
            if (operation.cancelRequested) operation.claims.cancelSplitDrain();
            sendPhase(operation, operation.cancelRequested ? "cancel" : "commit");
        } else if (now >= operation.nextProgressAt) {
            operation.nextProgressAt = now + 5_000;
            LOGGER.info("分离排空等待: split={} 玩家离线={} 最终玩家写回={} 占用释放={} 旧holder卸载={} 取消={}",
                    operation.splitId, playersGone, playersSaved, claimsGone, holdersGone, operation.cancelRequested);
        }
    }

    /** 原版 31 级玩家票据传播到 33 级是 FULL，再向外保留所有 BIOMES 及更高要求。 */
    private static int retainedRadius(int viewDistance) {
        return viewDistance + 2 + ChunkStatus.getDistance(ChunkStatus.BIOMES);
    }

    /** 仅冻结后的离组边界允许回收。正常游戏、合并、退出等流程不会进入。 */
    public static List<SplitRegion> settledDrain(ServerLevel level) {
        SplitOperation operation = activeSplit;
        if (operation == null || operation.mode != SplitMode.SETTLED_FRINGE || !operation.playersGone
                // 撤销时本地围栏可能早于中心回执解除，先到的重连已经可以产生新需求。
                // 提交结果未知时同样只查询状态，不得再次清退这批坐标。
                || operation.cancelRequested || operation.resolveStatus || operation.requestInFlight
                || !operation.drainStarted || !operation.ownsTickFreeze || !GroupRuntime.isTickFrozen()
                || operation.server != level.getServer() || GroupRuntime.claims() != operation.claims
                || GroupRuntime.isExitDraining()) return List.of();
        return operation.regions;
    }

    private static boolean holdersDrained(SplitOperation operation) {
        for (ServerLevel level : operation.server.getAllLevels()) {
            String dimension = level.dimension().location().toString();
            ChunkMapSplitAccess chunks = (ChunkMapSplitAccess) level.getChunkSource().chunkMap;
            for (var holder : chunks.player_to_player$updatingChunks().values()) {
                ChunkPos pos = holder.getPos();
                // 玩家票据仍会传播至远处，但一个从未加载内容的调度槽没有世界数据可交接。
                // 此例外只限于已隔离的结构外圈。新需求仍经 EMPTY 申请，不能读旧的 future。
                if (operation.contains(new ChunkKey(dimension, pos.x, pos.z))
                        && !(operation.mode == SplitMode.SETTLED_FRINGE && GenerationFringe.vacant(holder))) return false;
            }
            for (var holder : chunks.player_to_player$pendingUnloads().values()) {
                ChunkPos pos = holder.getPos();
                if (operation.contains(new ChunkKey(dimension, pos.x, pos.z))) return false;
            }
        }
        return true;
    }

    private static void sendPhase(SplitOperation operation, String phase) {
        if (activeSplit != operation || operation.requestInFlight) return;
        operation.requestInFlight = true;
        JsonObject request = new JsonObject();
        request.addProperty("phase", phase);
        request.addProperty("splitId", operation.splitId.toString());
        request.addProperty("groupId", operation.groupId.toString());
        MetadataSnapshot metadata = MetadataClient.snapshot();
        if (metadata != null) {
            request.addProperty("metadataWorldId", metadata.worldId());
            request.addProperty("metadataTerm", metadata.term());
            request.addProperty("metadataVersion", metadata.version());
        }
        if ("prepare".equals(phase)) {
            request.addProperty("reloadSource", operation.mode == SplitMode.RELOAD_SOURCE);
            JsonArray members = new JsonArray();
            operation.departing.keySet().forEach(id -> members.add(id.toString()));
            request.add("departingClientIds", members);
            JsonArray regions = new JsonArray();
            operation.regions.forEach(region -> regions.add(region.toJson()));
            request.add("regions", regions);
        }
        try {
            operation.connection.request(ControlMessage.of(MessageType.SPLIT_REQUEST, request))
                    .whenComplete((reply, failure) -> operation.server.execute(() ->
                            receivePhase(operation, phase, reply, failure)));
        } catch (RuntimeException failure) {
            receivePhase(operation, phase, null, failure);
        }
    }

    private static void receivePhase(SplitOperation operation, String sentPhase,
                                     ControlMessage reply, Throwable failure) {
        if (activeSplit != operation || !GroupRuntime.isManagedServer(operation.server)) return;
        operation.requestInFlight = false;
        if (reply != null && reply.type() == MessageType.ERROR) {
            String code = JsonUtil.getString(reply.json(), "code", "?");
            if (!operation.prepared && ("prepare".equals(sentPhase)
                    || ("status".equals(sentPhase) && "unknown_split".equals(code)))) {
                // 服务端明确拒绝prepare时未创建事务/暂停玩家，和网络超时的未知结果不同。
                logDeferred(operation.signature, "分离准备被拒: " + code);
                // 未建立准备事务，玩家和拓扑没有切换；短暂元数据/边界繁忙不能抹掉十秒资格。
                finishSplit(operation, false, false);
                return;
            }
            if ("commit".equals(sentPhase)) {
                // 有明确错误应答就没有提交；先回滚，不能把not_drained等错误当成功移交。
                operation.cancelRequested = true;
                operation.resolveStatus = false;
                operation.nextRequestAt = System.currentTimeMillis() + 1_000;
                LOGGER.warn("分离提交被拒，等待安全排空后回滚: split={} code={}", operation.splitId, code);
                return;
            }
        }
        if (failure != null || reply == null || reply.type() != MessageType.SPLIT_ACK) {
            operation.resolveStatus = true;
            operation.nextRequestAt = System.currentTimeMillis() + 2_000;
            LOGGER.warn("分离{}结果未知，查询服务端事务状态而不提前解锁: split={}", sentPhase, operation.splitId);
            return;
        }
        String phase = JsonUtil.getString(reply.json(), "phase", "");
        // prepare的应答可能丢失；后续status直接返回终态时仍需恢复源组重连义务。
        // 只接受本次明确请求过的能力，且确认单调，不让迟到的旧应答取消已承担的义务。
        operation.sourceReloadConfirmed |= operation.mode == SplitMode.RELOAD_SOURCE
                && JsonUtil.getBoolean(reply.json(), "reloadSource", false);
        operation.resolveStatus = false;
        if ("committed".equals(phase)) {
            finishSplit(operation, true, true);
        } else if ("cancelled".equals(phase) || "rollback".equals(phase)) {
            finishSplit(operation, false, true);
        } else if (!JsonUtil.getBoolean(reply.json(), "granted", false) && "prepare".equals(sentPhase)) {
            logDeferred(operation.signature, "分离准备未获批准");
            finishSplit(operation, false, false);
        } else if ("prepared".equals(phase) || "cancel_requested".equals(phase)) {
            if (!operation.prepared) {
                operation.prepared = true;
                operation.metadataVersion = Math.max(operation.metadataVersion,
                        JsonUtil.getLong(reply.json(), "metadataVersion", operation.metadataVersion));
                String metadataProblem = metadataRejection(operation.server, operation);
                boolean sameBarrier = operation.metadataWorldId.equals(JsonUtil.getString(reply.json(),
                        "metadataWorldId", operation.metadataWorldId))
                        && operation.metadataTerm == JsonUtil.getLong(reply.json(), "metadataTerm", operation.metadataTerm);
                if (operation.cancelRequested || operation.claims.machines.preventsSplit(operation.regions,
                        operation.mode == SplitMode.RELOAD_SOURCE)
                        || metadataProblem != null || !sameBarrier || "cancel_requested".equals(phase)
                        || (operation.mode == SplitMode.RELOAD_SOURCE && !operation.sourceReloadConfirmed)) {
                    operation.cancelRequested = true;
                    operation.nextRequestAt = System.currentTimeMillis();
                    LOGGER.warn("分离尚未开始区域排空，取消失效准备: split={} reason={}", operation.splitId,
                            metadataProblem != null ? metadataProblem : "准备任期变化、中心请求取消或未确认全组重新加载能力");
                    return;
                }
                // 先冻结并提交模拟字段，再允许卸载它们所属区块。否则注册表释放后中心可能
                // 已撤销末地模拟权，最后的 DragonFight 便再也无法以原写者提交。
                flushMetadataTail(operation, false);
            }
            if ("cancel_requested".equals(phase)) operation.cancelRequested = true;
            // 正常准备不额外等待一秒。status 轮询与真正的网络失败仍分别限速。
            operation.nextRequestAt = System.currentTimeMillis() + ("status".equals(sentPhase) ? 1_000 : 0);
        } else {
            // 不认识的状态不改变所有权；持续status由服务端TTL给离组端显示明确失败。
            operation.resolveStatus = true;
            operation.nextRequestAt = System.currentTimeMillis() + 2_000;
        }
    }

    private static void finishSplit(SplitOperation operation, boolean committed, boolean resetCandidates) {
        if (operation.drainStarted) operation.claims.cancelSplitDrain();
        if (operation.ownsTickFreeze && !GroupRuntime.isExitDraining()) {
            // 先标记原因，再由统一解冻点记录完整时长。回滚、停服与成功交接不能混合统计。
            GroupRuntime.markFreezeStage(committed ? "split_commit" : "split_rollback");
            GroupRuntime.resumeTransfer(operation.freezeId);
        }
        activeSplit = null;
        if (operation.sourceReloadConfirmed && resetCandidates && !GroupRuntime.isExitDraining()) {
            pendingSourceResume = operation;
            operation.requestInFlight = false;
            operation.nextRequestAt = 0;
        }
        inFlight.remove(operation.signature);
        if (resetCandidates) {
            candidates.clear();
            deferredDiagnostics.clear();
        }
        if (!resetCandidates) return; // 未创建事务的拒绝已通过节流日志记录，不误报“回滚完成”。
        LOGGER.info("分离事务{}: split={} 离组人数={}（旧区块经最终写回释放，无直接所有权迁移）",
                committed ? "提交完成" : "已回滚", operation.splitId, operation.departing.size());
    }

    /**
     * 整组暂离后恢复的是同一个 worker。必须在收到终态、解除本地加载围栏之后再请求
     * 重连；中心提前发 ROLE_ASSIGN 会使本地主玩家登录撞上自己的 splitDrainRegion。
     * 应答丢失只重放相同事务，中心和客户端分别保持组表及连接意图幂等。
     */
    private static void resumeSource(SplitOperation operation) {
        if (!GroupRuntime.isManagedServer(operation.server) || GroupRuntime.isExitDraining()
                || GroupRuntime.conn() != operation.connection || !operation.connection.isOpen()) {
            pendingSourceResume = null;
            return;
        }
        if (operation.requestInFlight || System.currentTimeMillis() < operation.nextRequestAt) return;
        operation.requestInFlight = true;
        JsonObject request = new JsonObject();
        request.addProperty("phase", "source_ready");
        request.addProperty("splitId", operation.splitId.toString());
        request.addProperty("groupId", operation.groupId.toString());
        try {
            operation.connection.request(ControlMessage.of(MessageType.SPLIT_REQUEST, request))
                    .whenComplete((reply, failure) -> operation.server.execute(() -> {
                        if (pendingSourceResume != operation) return;
                        operation.requestInFlight = false;
                        if (failure == null && reply != null && reply.type() == MessageType.SPLIT_ACK
                                && JsonUtil.getBoolean(reply.json(), "sourceResumed", false)) {
                            pendingSourceResume = null;
                            LOGGER.info("分离后源组加载恢复已通知: split={} group={}", operation.splitId, operation.groupId);
                        } else {
                            operation.nextRequestAt = System.currentTimeMillis() + 2_000;
                            logDeferred(operation.signature, "等待源组恢复确认", failure != null ? failure.toString()
                                    : reply == null ? "无应答" : reply.json().toString());
                        }
                    }));
        } catch (RuntimeException failure) {
            operation.requestInFlight = false;
            operation.nextRequestAt = System.currentTimeMillis() + 2_000;
            logDeferred(operation.signature, "等待源组恢复确认", failure.toString());
        }
    }

    /** 只截短诊断输出，不改变交接判定。特殊票据可能逐列登记，避免在主线程拼接数万字日志。 */
    static String describeRegions(List<SplitRegion> regions) {
        if (regions.size() <= 4) return regions.toString();
        return "{count=" + regions.size() + ", sample=" + regions.subList(0, 4) + "}";
    }

    private static void logDeferred(String signature, String reason) {
        logDeferred(signature, reason, "");
    }

    /** 按稳定的原因节流；区块数/位置变化只更新诊断详情，不能使每轮重试都刷日志。 */
    private static void logDeferred(String signature, String reason, String detail) {
        long now = System.nanoTime() / 1_000_000;
        DeferredDiagnostic previous = deferredDiagnostics.get(signature);
        if (previous != null && previous.reason().equals(reason) && now - previous.loggedAt() < 30_000) return;
        deferredDiagnostics.put(signature, new DeferredDiagnostic(reason, now));
        LOGGER.info("分离延期，保持原组运行并短间隔重试: members={} reason={} {}", signature, reason, detail);
    }

    /** 本地真实运行对象是最终依据，不能把中心最近一次字段报告当作当前复活中间态的证明。 */
    private static String metadataRejection(MinecraftServer server, SplitOperation operation) {
        if (operation != null && !operation.drainStarted
                && server.getPlayerList().getPlayers().stream().anyMatch(player -> !stableForSplit(player))) {
            return "准备期间有玩家死亡、坠入虚空或正在返回主世界";
        }
        if (operation != null && operation.ownsTickFreeze) {
            if (!GroupRuntime.ownsTransferFreeze(server, operation.freezeId)) return "分离已经失去冻结权限";
        } else if (GroupRuntime.isTickFrozen() || GroupRuntime.exitPending()) {
            return "原组正在冻结或退出排空，不能并发分离";
        }
        MetadataSnapshot metadata = MetadataClient.snapshot();
        if (metadata == null || !MetadataClient.isSimulationReady()) return "世界元数据尚未确认，不能迁移模拟权";
        if (operation != null && (!operation.metadataWorldId.equals(metadata.worldId())
                || operation.metadataTerm != metadata.term())) return "分离准备期间世界身份或写入任期已变化";
        try {
            MetadataRuntime.assertTransferSafe(server);
            // 预约请求发出到收到 prepared、冻结并提交尾部之间，红石机器仍可能送出物品，
            // 或有新票据进入待迁移区域。开始排空前最后复核，避免冻结后等待不会过期的票据。
            if (operation != null && !operation.drainStarted) {
                if (operation.claims.machines.preventsSplit(operation.regions, operation.mode == SplitMode.RELOAD_SOURCE))
                    return "分离准备期间出现新的跨区域计算依赖";
                // 确认期间游戏仍在运行。成员新增、留组人员靠近或视距变化均使之前的
                // 窄预约失去依据。离组者断开前的位置另由 onPlayerDisconnect 检查。
                if (operation.mode.compactDeparture()) {
                    int view = server.getPlayerList().getViewDistance();
                    int fullRadius = operation.mode == SplitMode.SETTLED_FRINGE ? retainedRadius(view) : view + ChunkStatus.maxDistance() + 2;
                    for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                        UUID id = canonicalId(player);
                        if (id == null || !operation.participantLocations.containsKey(id)) return "分离准备期间出现新玩家";
                        ChunkPos pos = player.chunkPosition();
                        if (!operation.participantLocations.get(id).equals(new ChunkKey(
                                player.serverLevel().dimension().location().toString(), pos.x, pos.z))) {
                            return "已生成区域准备期间玩家发生跨区块移动";
                        }
                        if (!operation.departing.containsKey(id)
                                && operation.regions.stream().anyMatch(playerDemand(player, fullRadius)::overlaps)) {
                            return "留组世代范围与预约发生重叠";
                        }
                    }
                }
                boolean endIsland = operation.mode == SplitMode.END_ISLAND;
                if (endIsland && (!MetadataRuntime.hasDragonAuthority(server)
                        || !operation.claims.isClaimed(END_CENTER)
                        || server.getPlayerList().getPlayers().stream().anyMatch(player ->
                        player.serverLevel().dimension() == Level.END && !operation.departing.containsValue(player)))) {
                    return "末地主岛写权或末地玩家发生变化";
                }
                List<SplitRegion> current = specialTicketRegions(server,
                        operation.claims.trackedKeysSnapshot(), endIsland).fixed();
                if ((operation.mode == SplitMode.RELOAD_SOURCE || operation.mode == SplitMode.SETTLED_FRINGE) ? !current.isEmpty()
                        : current.stream().anyMatch(ticket -> operation.regions.stream().anyMatch(ticket::overlaps))) {
                    return "分离准备期间出现新的重叠特殊票据或跨维度机器活动";
                }
            }
            return null;
        } catch (IllegalStateException | IllegalArgumentException unsafe) {
            return unsafe.getMessage();
        }
    }

    /**
     * 分离也有模拟字段尾部。为避免卸载区域与字段所有权之间出现空窗，当前实现保守冻结
     * 留组模拟直到排空/提交或取消；区块服务仍继续卸载。网络等待全部异步，绝不占主线程。
     */
    private static void flushMetadataTail(SplitOperation operation, boolean finalPass) {
        if (operation.metadataFlushPending || activeSplit != operation) return;
        CompletableFuture<Void> boundary = CompletableFuture.completedFuture(null);
        if (!operation.ownsTickFreeze) {
            // prepare 的网络应答可能在同步读区块的嵌套轮询里返回。即便已回到主线程，
            // 也必须等剩余的计划刻、方块事件和其他维度结束，才能采集分离尾部。
            try {
                boundary = GroupRuntime.requestTransferFreeze(operation.server, operation.freezeId)
                        .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS);
                operation.ownsTickFreeze = true;
            } catch (IllegalStateException busy) {
                operation.cancelRequested = true;
                return;
            }
        }
        operation.metadataFlushPending = true;
        boundary.thenCompose(ignored -> {
                    if (activeSplit != operation || !GroupRuntime.ownsTransferFreeze(operation.server, operation.freezeId))
                        throw new IllegalStateException("尾部采集前分离冻结已失效");
                    return imsng.player_to_player.runtime.WorkerBootstrap.flushWorldDocuments(operation.server);
                })
                .thenCompose(ignored -> MetadataEvents.flushTransferState(operation.server))
                .thenCompose(durable -> MetadataClient.synchronize(operation.server, operation.connection).thenApply(applied -> {
                    if (!MetadataTransferFence.of(durable).coveredBy(applied))
                        throw new IllegalStateException("分离模拟字段未达到已提交尾部版本");
                    return applied;
                }))
                .whenComplete((applied, failure) -> operation.server.execute(() -> {
                    if (activeSplit != operation || !GroupRuntime.isManagedServer(operation.server)) return;
                    operation.metadataFlushPending = false;
                    String unsafe = failure == null ? metadataRejection(operation.server, operation) : failure.toString();
                    if (unsafe != null) {
                        operation.cancelRequested = true;
                        LOGGER.warn("分离模拟字段尾部未确认，保持旧组并取消: split={} reason={}", operation.splitId, unsafe);
                    } else {
                        operation.metadataVersion = Math.max(operation.metadataVersion, applied.version());
                        if (finalPass) operation.finalMetadataFlushed = true;
                        else operation.initialMetadataFlushed = true;
                    }
                    operation.nextRequestAt = System.currentTimeMillis();
                    advanceSplit(operation.server);
                }));
    }
}
