package imsng.player_to_player.registry;

import imsng.player_to_player.server.GroupTable;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 区块注册表（服务端，DESIGN.md 第 5 节；规范"区块注册表：区块列表 / MySQL"）。
 * <p>
 * 维护 区块 → 占用组 的权威映射，保证同一区块同一时刻只被一个组客户端加载：
 * <ul>
 *   <li>{@link #tryClaim}：<b>原子地</b>检查目标区块 + 东西南北四邻（规范的"缓冲层"）
 *       是否被<b>其他组</b>占用，全部空闲（或属本组）才授予并登记目标区块；</li>
 *   <li>{@link #probe}：与 tryClaim 同一套检查但<b>不登记</b>（Phase 4 传送门预检 /
 *       末影珍珠交接判定用 —— 只想知道"能不能占"，不想真的占）；</li>
 *   <li>{@link #release}：单区块释放（仅占用组本人可释放）；</li>
 *   <li>{@link #releaseAll}：整组释放（主客户端掉线时服务端调用）。</li>
 * </ul>
 * <p>
 * <b>持久化</b>：经 {@link RegistryStore} 后端（本地 JSON 或 MySQL，Phase 4），
 * 定期落盘 + 关闭时落盘，服务端重启不丢占用状态。
 * <p>
 * <b>线程模型</b>：claim/release 来自 Netty 事件循环，落盘在 scheduler/调用线程 ——
 * 写路径以内部锁串行化（五格检查+登记必须原子），读走 ConcurrentHashMap 无锁。
 */
public final class ChunkRegistry {
    /** 旧主的完整清单不再有效。与短暂的交接排空、预约冲突区分，重连也不能恢复旧写权。 */
    public static final class ExpiredExitRecovery extends IllegalStateException {
        private ExpiredExitRecovery(String reason) {
            super(reason);
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/registry");

    /** 自动 checkpoint 周期（秒）；ACK 前变更已在 WAL，周期任务只负责压缩快照。 */
    private static final long AUTO_PERSIST_SECONDS = 30;

    /** grantVersion 仅在本次进程内比较。跨重启没有有效的旧连接或 IO 任务。 */
    public record ClaimInfo(UUID groupId, long claimedAtMillis, long grantVersion) {
        public ClaimInfo(UUID groupId, long claimedAtMillis) { this(groupId, claimedAtMillis, 0); }
    }

    /**
     * 申请结果。granted=false 时 blockingChunk/blockingGroup 指向阻塞本次申请的组，
     * 两者均为空表示中心正在交还模拟权，客户端只应重试，不能发起预连接；
     * granted=true 时 hasServerData 指示该区块走服务端数据还是种子生成。
     * mergeable 只标记真实持有者冲突。分离预约、恢复屏障虽有阻塞组用于定向唤醒，
     * 也不能要求该组迁移。
     */
    public record ClaimResult(boolean granted, ChunkKey blockingChunk, UUID blockingGroup,
                              boolean hasServerData, boolean mergeable) {

        static ClaimResult grantedResult(boolean hasServerData) {
            return new ClaimResult(true, null, null, hasServerData, false);
        }

        static ClaimResult rejected(ChunkKey blockingChunk, UUID blockingGroup) {
            return new ClaimResult(false, blockingChunk, blockingGroup, false, false);
        }

        static ClaimResult occupied(ChunkKey blockingChunk, UUID blockingGroup) {
            return new ClaimResult(false, blockingChunk, blockingGroup, false, true);
        }

        static ClaimResult retryAfterIdle() {
            return new ClaimResult(false, null, null, false, false);
        }

        public boolean retryOnly() {
            return !granted && blockingGroup == null;
        }
    }

    /** 区块 → 占用信息（读无锁；写经 claimLock 串行化）。 */
    private volatile Map<ChunkKey, ClaimInfo> claims = new ConcurrentHashMap<>();

    /** 仅在 claimLock 下使用。只读预检不写此表，旧客户端也不能凭预检发起合并。
     * 证据不持久化，不占区块，不阻止卸载。过期或被挤出后由正常申请重试刷新。
     * 记录申请组的资格快照和阻塞格的对象身份，避免同 UUID 重新建组或释放再占用后
     * 复用之前的冲突。 */
    private record Demand(UUID requester, ChunkKey requested) {}
    private record Denial(ChunkKey blocker, ClaimInfo owner, BooleanSupplier authority, long nanos) {}
    private static final int MAX_DENIALS = 16_384;
    private static final long DENIAL_TTL_NANOS = TimeUnit.MINUTES.toNanos(2);
    private final LinkedHashMap<Demand, Denial> deniedClaims = new LinkedHashMap<>();

    /** 已取得 EXIT_BEGIN 保护确认、等待最终提交的组。 */
    private final java.util.Set<UUID> exitFrozenGroups = ConcurrentHashMap.newKeySet();

    /**
     * 已成功提交的普通区块释放回执。其生命周期跨越 ACK 丢失和服务端重启；写入必须
     * 与对应 ownership 删除共用一条 {@link RegistryMutationJournal} 记录。
     */
    private final Map<UUID, ChunkReleaseReceipt> releaseReceipts = new HashMap<>();
    /** 只保存合并决定，不由查询恢复所有权；实际写者每次都必须重新取得授权。 */
    private final Map<UUID, MergeDecision> mergeDecisions = new HashMap<>();

    /** 普通断连实际释放的完整 ownership 清单；只用于同客户端退出重连恢复。 */
    private final Map<UUID, DisconnectClaimRecovery> disconnectRecoveries =
            new HashMap<>();
    /** 断连凭证反向索引，只在 claimLock 内访问，防止每次申请都扫描所有历史组。 */
    private final Map<ChunkKey, Set<UUID>> recoveryGroups = new HashMap<>();
    /** 孤儿组退出已核验、pending 元数据尚未落盘的短暂窗口也必须挡住五格内的新写者。 */
    private final Map<ChunkKey, UUID> recoveryReservations = new HashMap<>();

    /** 写路径互斥锁：五格检查 + 登记必须是不可分割的整体。 */
    private final Object claimLock = new Object();

    /** 状态迁移一律在 claimLock 内执行；物理服主线程轮询停止请求无需等待注册表刷盘。 */
    private enum IdleState { INACTIVE, RUNNING, DRAINING }
    private volatile IdleState idleState = IdleState.INACTIVE;

    /** 后端全量快照保存互斥；防旧快照后完成并覆盖更新的退出事务状态。 */
    private final Object persistLock = new Object();

    /** 每次内存占用变更递增；用于判断是否仍有未保存的新状态。 */
    private final AtomicLong changeVersion = new AtomicLong();

    /** 已成功保存到后端的最高内存版本；与 changeVersion 不同即仍需落盘。 */
    private final AtomicLong persistedVersion = new AtomicLong();

    /** 持久化后端（本地 JSON / MySQL，Phase 4 可插拔）。 */
    private final RegistryStore store;

    /** region 文件探测器（hasServerData 判定）。 */
    private final RegionFileProbe probe;

    /** ACK 前 force 的先行变更日志；测试可使用 disabled 实现。 */
    private final RegistryMutationJournal journal;

    /** 自动落盘任务句柄；shutdown 时取消。 */
    private volatile ScheduledFuture<?> autoPersistTask;

    /** 仅发布已经耐久完成的释放/迁移事实；监听器不参与所有权判定或持久化成功条件。 */
    private volatile Consumer<UUID> ownershipChangeListener;

    /** 分离期间仅预约空间，不改写现有 owner；源仍可完成最终写回与正常释放。 */
    private record SplitReservation(UUID source, List<SplitRegion> regions, boolean reloadSource) { }
    private final DependencyEvidence dependencies = new DependencyEvidence();
    /** 准备期间发现新依赖即撤销本次分离资格。随后的卸载和报告消失不能使旧事务重新有效。 */
    private final Set<UUID> invalidSplits = new HashSet<>();
    private final Map<UUID, SplitReservation> splitReservations = new HashMap<>();

    public ChunkRegistry(RegistryStore store, RegionFileProbe probe) {
        this(store, probe, RegistryMutationJournal.disabled());
    }

    public ChunkRegistry(RegistryStore store, RegionFileProbe probe,
                         RegistryMutationJournal journal) {
        this.store = store;
        this.probe = probe;
        this.journal = journal != null
                ? journal : RegistryMutationJournal.disabled();
    }

    /** 监听旧占用组的归属变化；null 解除。生产监听器应只排队通知，不能阻塞写入路径。 */
    public void setOwnershipChangeListener(Consumer<UUID> listener) {
        ownershipChangeListener = listener;
    }

    /** 必须在 WAL 与内存修改均成功后、claimLock 外调用，通知失败不能逆转耐久结果。 */
    private void notifyOwnershipChanged(UUID previousGroup) {
        Consumer<UUID> listener = ownershipChangeListener;
        if (listener == null) {
            return;
        }
        try {
            listener.accept(previousGroup);
        } catch (RuntimeException failure) {
            LOGGER.warn("归属变更通知失败，客户端将按原重试周期重新申请: {}", previousGroup, failure);
        }
    }

    // ------------------------------------------------------------ 申请与释放

    /**
     * 物理服主线程确认无人后申请全世界独占模拟权。即使最后一个区块已经释放，
     * 待退出清单或分离预约仍可能恢复旧写者，所以必须与申请、退出、分离共用写锁。
     * 不把物理服伪装成玩家组，避免登记可被其他客户端请求合并的虚假归属。
     */
    public boolean beginIdleSimulation() {
        synchronized (claimLock) {
            if (idleState != IdleState.INACTIVE || !claims.isEmpty() || !exitFrozenGroups.isEmpty()
                    || !recoveryReservations.isEmpty() || !splitReservations.isEmpty()) return false;
            idleState = IdleState.RUNNING;
            return true;
        }
    }

    /** 第一次合法申请即置位，物理服完成停机、刷盘、释放区块前一直保持独占。 */
    public boolean idleRequestedStop() {
        return idleState == IdleState.DRAINING;
    }

    /**
     * 在物理服首次写入相应区块之前，使涉及它们的旧断连凭证耐久失效。凭证代表一份
     * 完整退出清单，因此命中任意一格都要作废整份，未触及的其他组仍能恢复退出。
     * 失败时不得继续写入；已落盘的作废记录可安全重试，排空期间同样允许补做。
     */
    public void invalidateIdleClaims(Collection<ChunkKey> keys) {
        synchronized (claimLock) {
            if (idleState == IdleState.INACTIVE) {
                throw new IllegalStateException("中心未取得独占模拟权，不能作废断连凭证");
            }
            for (ChunkKey key : keys) {
                Set<UUID> owners = recoveryGroups.get(key);
                if (owners == null) continue;
                for (UUID previous : Set.copyOf(owners)) {
                    if (!discardDisconnectRecoveryDurably(previous)) {
                        throw new IllegalStateException("断连凭证仍受退出保护，不能覆盖 " + key.asString());
                    }
                }
            }
        }
    }

    /** 仅由取得独占权的物理服主线程在存档可供下一位写者读取后调用。 */
    public void endIdleSimulation() {
        synchronized (claimLock) {
            idleState = IdleState.INACTIVE;
        }
    }

    /** 锁内请求交还独占权。排空阶段继续拒绝写者，不能因已收到停止请求而提前放行。 */
    private boolean requestIdleStopLocked() {
        if (idleState == IdleState.INACTIVE) return false;
        idleState = IdleState.DRAINING;
        return true;
    }

    public boolean reserveSplit(UUID splitId, UUID source, List<SplitRegion> regions) {
        return reserveSplit(splitId, source, regions, false);
    }

    public boolean reserveSplit(UUID splitId, UUID source, List<SplitRegion> regions, boolean reloadSource) {
        if (splitId == null || source == null || regions == null
                || regions.isEmpty() || regions.size() > 64) return false;
        List<SplitRegion> immutable = List.copyOf(regions);
        synchronized (claimLock) {
            if (exitFrozenGroups.contains(source) || requestIdleStopLocked()) return false;
            SplitReservation previous = splitReservations.get(splitId);
            if (previous != null) {
                return previous.source().equals(source) && previous.regions().equals(immutable)
                        && previous.reloadSource() == reloadSource && !invalidSplits.contains(splitId);
            }
            for (SplitReservation other : splitReservations.values()) {
                if (other.source().equals(source) || immutable.stream().anyMatch(region ->
                        other.regions().stream().anyMatch(region::overlaps))) return false;
            }
            // 预约不能侵入其他组正在使用的区块。先保持原组，交由正常合并解决冲突。
            for (ChunkKey key : recoveryReservations.keySet()) {
                if (immutable.stream().anyMatch(region -> region.protects(key))) return false;
            }
            for (var entry : claims.entrySet()) {
                if (!source.equals(entry.getValue().groupId())
                        && immutable.stream().anyMatch(region -> region.protects(entry.getKey()))) {
                    return false;
                }
            }
            if (dependencies.preventsSplit(source, immutable, reloadSource, claims, System.nanoTime())) return false;
            splitReservations.put(splitId, new SplitReservation(source, immutable, reloadSource));
            return true;
        }
    }

    /**
     * 源端确认旧 holder 已卸载后，物理服仍在同一把 claim 锁下复核区域为空。
     * 组表提交成功才撤销预约；任何失败都保留屏障，不提前允许新写者进入。
     */
    public boolean finishSplit(UUID splitId, UUID source, Runnable commitGroups) {
        synchronized (claimLock) {
            SplitReservation reservation = splitReservations.get(splitId);
            if (reservation == null || !reservation.source().equals(source)) return false;
            if (invalidSplits.contains(splitId) || dependencies.preventsSplit(source, reservation.regions(),
                    reservation.reloadSource(), claims, System.nanoTime())) return false;
            if (claims.keySet().stream().anyMatch(key -> reservation.regions().stream()
                    .anyMatch(region -> region.protects(key)))) return false;
            commitGroups.run();
            splitReservations.remove(splitId);
            invalidSplits.remove(splitId);
        }
        notifyOwnershipChanged(source);
        return true;
    }

    public boolean cancelSplit(UUID splitId, UUID source) {
        synchronized (claimLock) {
            SplitReservation reservation = splitReservations.get(splitId);
            if (reservation == null || !reservation.source().equals(source)) return false;
            splitReservations.remove(splitId);
            invalidSplits.remove(splitId);
        }
        notifyOwnershipChanged(source);
        return true;
    }

    /**
     * 申请加载区块：原子检查 目标 + 四邻 是否被其他组占用，全部空闲（或属本组）
     * 才授予（只登记目标区块本身；缓冲层不登记 —— 邻块仍可被本组后续申请）。
     */
    public ClaimResult tryClaim(ChunkKey key, UUID groupId) {
        return tryClaim(key, groupId, () -> true);
    }

    /** 旧主排队中的申请必须在占用写锁内复核资格，否则合并可插在检查与授权之间。 */
    public ClaimResult tryClaim(ChunkKey key, UUID groupId, BooleanSupplier authorized) {
        return tryClaimBatch(groupId, Map.of(key, authorized)).get(key);
    }

    /**
     * 同一次会话内的一组申请共用一次 WAL 刷盘。每格都按入队时取得的组代次独立检查，
     * 保留真实冲突、预约、冻结和重试的原有语义。所有待发布格只可能属于同一个组，
     * 彼此不会触发异组四邻冲突，因此可推迟到整批耐久后再修改可被无锁读到的 claims。
     */
    Map<ChunkKey, ClaimResult> tryClaimBatch(UUID groupId, Map<ChunkKey, BooleanSupplier> requests) {
        Map<ChunkKey, ClaimResult> results = new HashMap<>();
        Set<ChunkKey> additions = new LinkedHashSet<>();
        List<ChunkKey> granted = new ArrayList<>();
        synchronized (claimLock) {
            for (var request : requests.entrySet()) {
                ChunkKey key = request.getKey();
                ClaimResult blocked = checkRequestLocked(key, groupId, request.getValue());
                if (blocked != null) {
                    results.put(key, blocked);
                } else {
                    granted.add(key);
                    if (!claims.containsKey(key)) additions.add(key);
                }
            }
            if (!additions.isEmpty()) {
                journal.appendPuts(additions, groupId);
                long now = System.currentTimeMillis();
                long grant = changeVersion.get() + 1;
                for (ChunkKey key : additions) claims.put(key, new ClaimInfo(groupId, now, grant));
                markDirtyLocked();
            }
        }
        // 不在注册表锁内访问 MCA。重试沿用原 ClaimInfo 代次，但仍须重新查看地形基线。
        Set<ChunkKey> existing = probe == null ? Set.of() : probe.withServerData(granted);
        for (ChunkKey key : granted) results.put(key, ClaimResult.grantedResult(existing.contains(key)));
        return results;
    }

    /** 在 claimLock 内执行逐格校验。只有真实冲突保留用于预连接的证据。 */
    private ClaimResult checkRequestLocked(ChunkKey key, UUID groupId, BooleanSupplier authorized) {
        if (!authorized.getAsBoolean() || exitFrozenGroups.contains(groupId)) {
            return ClaimResult.rejected(key, groupId);
        }
        if (requestIdleStopLocked()) return ClaimResult.retryAfterIdle();
        if (!deniedClaims.isEmpty()) deniedClaims.remove(new Demand(groupId, key));
        ClaimResult blocked = checkClaimLocked(key, groupId);
        if (blocked != null) {
            if (blocked.mergeable() && key.dimension().length() <= MergeContact.MAX_KEY_LENGTH) {
                if (deniedClaims.size() >= MAX_DENIALS) {
                    deniedClaims.remove(deniedClaims.keySet().iterator().next());
                }
                deniedClaims.put(new Demand(groupId, key), new Denial(blocked.blockingChunk(),
                        claims.get(blocked.blockingChunk()), authorized, System.nanoTime()));
            }
            return blocked;
        }
        // 重新分配之前必须先耐久作废旧凭证，防止上一任恢复时覆盖后续的区块修改。
        Set<UUID> previousOwners = recoveryGroups.get(key);
        if (previousOwners != null) {
            for (UUID previous : Set.copyOf(previousOwners)) discardDisconnectRecoveryDurably(previous);
        }
        return null;
    }

    /** 旧 grant ACK 可能丢失，源端需幂等确认仍持有的占用后才能提交取消释放。
     * 预约只拒绝新增占用。合并前复查走同一路径，不能把分离中的保留区误作合并理由。 */
    private ClaimResult checkClaimLocked(ChunkKey key, UUID groupId) {
        ClaimInfo currentOwner = claims.get(key);
        if (currentOwner == null || !groupId.equals(currentOwner.groupId())) {
            for (SplitReservation reservation : splitReservations.values()) {
                if (reservation.regions().stream().anyMatch(region -> region.protects(key))) {
                    return ClaimResult.rejected(key, reservation.source());
                }
            }
        }
        return checkBlockedLocked(key, groupId);
    }

    /**
     * 只读探测（Phase 4）：与 {@link #tryClaim} 同一套"目标 + 四邻"检查，
     * 但<b>不登记任何占用</b>。传送门预检与末影珍珠交接判定用 —— 若走 tryClaim，
     * 探测本身就会占下一个永远不会被加载（也就永远不会随卸载释放）的区块，泄漏占用。
     */
    public ClaimResult probe(ChunkKey key, UUID groupId) {
        synchronized (claimLock) {
            ClaimResult blocked = checkBlockedLocked(key, groupId);
            return blocked != null ? blocked : ClaimResult.grantedResult(false);
        }
    }

    /** 锁内的"目标 + 四邻"占用检查；被阻塞返回拒绝结果，可占返回 null。 */
    private ClaimResult checkBlockedLocked(ChunkKey key, UUID groupId) {
        UUID recovering = recoveryReservations.get(key);
        if (recovering != null && !recovering.equals(groupId)) return ClaimResult.rejected(key, recovering);
        // 目标区块本身：被其他组占用即拒绝
        ClaimInfo existing = claims.get(key);
        if (existing != null && !existing.groupId().equals(groupId)) {
            return ClaimResult.occupied(key, existing.groupId());
        }
        // 缓冲层（东西南北四邻）：任何一格被其他组占用即拒绝
        for (ChunkKey neighbor : key.neighbors4()) {
            recovering = recoveryReservations.get(neighbor);
            if (recovering != null && !recovering.equals(groupId)) return ClaimResult.rejected(neighbor, recovering);
            ClaimInfo info = claims.get(neighbor);
            if (info != null && !info.groupId().equals(groupId)) {
                return ClaimResult.occupied(neighbor, info.groupId());
            }
        }
        return null;
    }

    /**
     * 释放单个区块（仅占用组本人可释放，防其他组恶意/误释放）。
     *
     * @return 是否真的释放了（false = 未被占用或占用者不是该组）
     */
    public boolean release(ChunkKey key, UUID groupId) {
        synchronized (claimLock) {
            if (exitFrozenGroups.contains(groupId)) {
                return false;
            }
            ClaimInfo existing = claims.get(key);
            if (existing == null || !existing.groupId().equals(groupId)) {
                return false;
            }
            journal.appendRemove(key, groupId);
            claims.remove(key);
            markDirtyLocked();
        }
        notifyOwnershipChanged(groupId);
        return true;
    }

    /**
     * 查询一次释放重试的既有成功回执。相同 releaseId 若绑定到不同请求，立即拒绝，
     * 不能把 UUID 误复用掩盖成另一份区块数据已经写入。
     */
    public ChunkReleaseReceipt findReleaseReceipt(
            UUID releaseId, ChunkKey key, UUID groupId,
            int payloadBytes, String payloadSha256) {
        synchronized (claimLock) {
            ChunkReleaseReceipt receipt = releaseReceipts.get(releaseId);
            if (receipt == null) {
                return null;
            }
            if (!receipt.matchesRequest(
                    key, groupId, payloadBytes, payloadSha256)) {
                throw new IllegalArgumentException(
                        "releaseId 已绑定到另一释放请求: " + releaseId);
            }
            return receipt;
        }
    }

    /** 在途计数器确认 confirmation 确实对应已经建立且属于该组的成功回执。 */
    boolean hasReleaseReceiptForGroup(UUID releaseId, UUID groupId) {
        synchronized (claimLock) {
            ChunkReleaseReceipt receipt = releaseReceipts.get(releaseId);
            return receipt != null && groupId.equals(receipt.groupId());
        }
    }

    /**
     * 在最终数据已经按区块锁写入并 flush 后，原子建立成功回执并删除 ownership。
     * WAL append 先于两项内存变更，因此进程在任意指令间崩溃，重启重放仍会同时看到
     * 二者；相同操作重放直接返回原回执，不再次删除后来取得的 ownership。
     *
     * @return 成功或既有回执；owner 不符/退出冻结时返回 null
     */
    public ChunkReleaseReceipt completeRelease(ChunkReleaseReceipt receipt) {
        if (receipt == null) {
            throw new IllegalArgumentException("释放回执不能为空");
        }
        return completeReleases(List.of(receipt)).contains(receipt.releaseId()) ? receipt : null;
    }

    /**
     * 最终列数据已写入世界日志。这里只在同一把注册表锁内筛选、持久化和摘除本组的占用。
     * 先检查所有回执，再共享一次刷盘；整批发布后一次唤醒等待这组区块的申请者。
     * 已经成功的旧操作只能重放原回执，即使原组又拿到了相同坐标也不再执行删除。
     */
    public Set<UUID> completeReleases(List<ChunkReleaseReceipt> receipts) {
        if (receipts.isEmpty()) return Set.of();
        UUID group = receipts.get(0).groupId();
        List<ChunkReleaseReceipt> fresh = new ArrayList<>(receipts.size());
        Set<UUID> success = new HashSet<>();
        Set<ChunkKey> keys = new HashSet<>();
        Set<UUID> ids = new HashSet<>();
        synchronized (claimLock) {
            for (var receipt : receipts) {
                if (!group.equals(receipt.groupId()) || !keys.add(receipt.key()) || !ids.add(receipt.releaseId())) {
                    throw new IllegalArgumentException("释放批次包含不同组、重复坐标或重复操作号");
                }
                if (findReleaseReceipt(receipt.releaseId(), receipt.key(), group,
                        receipt.payloadBytes(), receipt.payloadSha256()) != null) {
                    success.add(receipt.releaseId());
                    continue;
                }
                ClaimInfo owner = claims.get(receipt.key());
                if (owner != null && group.equals(owner.groupId()) && !exitFrozenGroups.contains(group)) {
                    fresh.add(receipt);
                }
            }
            if (fresh.isEmpty()) return success;
            journal.appendReleases(fresh);
            for (var receipt : fresh) {
                claims.remove(receipt.key());
                releaseReceipts.put(receipt.releaseId(), receipt);
                success.add(receipt.releaseId());
            }
            markDirtyLocked();
        }
        notifyOwnershipChanged(group);
        return success;
    }

    /**
     * 客户端收到正 CHUNK_RELEASE_ACK 后确认回执可回收。删除属于纯垃圾回收，不影响
     * ownership 正确性，因此只标脏并随 30 秒 checkpoint 批量持久化，避免每次卸载再做
     * 一次 fsync。checkpoint 前崩溃最多让已无害的回执暂时复活；重复确认仍直接成功。
     */
    public boolean confirmReleaseReceipt(UUID releaseId, UUID groupId) {
        if (releaseId == null || groupId == null) {
            return false;
        }
        synchronized (claimLock) {
            ChunkReleaseReceipt receipt = releaseReceipts.get(releaseId);
            if (receipt == null) {
                return true;
            }
            if (!groupId.equals(receipt.groupId())) {
                return false;
            }
            releaseReceipts.remove(releaseId);
            markDirtyLocked();
            return true;
        }
    }

    /** 释放某组占用的全部区块（主客户端掉线时调用）。返回释放的区块数。 */
    public int releaseAll(UUID groupId) {
        if (groupId == null) {
            return 0;
        }
        int released = 0;
        synchronized (claimLock) {
            if (exitFrozenGroups.contains(groupId)) {
                return 0;
            }
            dependencies.discard(groupId);
            boolean hasClaims = claims.values().stream()
                    .anyMatch(info -> groupId.equals(info.groupId()));
            boolean hasReceipts = releaseReceipts.values().stream()
                    .anyMatch(receipt -> groupId.equals(receipt.groupId()));
            boolean hasRecovery = disconnectRecoveries.containsKey(groupId);
            if (hasClaims || hasReceipts || hasRecovery) {
                journal.appendRemoveGroup(groupId);
            }
            var it = claims.entrySet().iterator();
            while (it.hasNext()) {
                if (groupId.equals(it.next().getValue().groupId())) {
                    it.remove();
                    released++;
                }
            }
            int removedReceipts = removeReceiptsForGroupLocked(groupId);
            boolean removedRecovery = removeRecoveryLocked(groupId) != null;
            if (released > 0 || removedReceipts > 0 || removedRecovery) {
                markDirtyLocked();
            }
        }
        if (released > 0) {
            LOGGER.info("已释放组 {} 的 {} 个区块占用", groupId, released);
            notifyOwnershipChanged(groupId);
        }
        return released;
    }

    /**
     * 异常断连使用的整组耐久释放。调用前可先冻结；WAL append 失败时不修改内存，
     * 调用方应继续重试，不能让其他组观察到未确认的释放。
     */
    public int releaseAllDurably(UUID groupId) {
        return releaseAllDurably(groupId,
                groupId != null ? Set.of(groupId) : Set.of());
    }

    /** 带服务端权威组成员快照的异常断连耐久释放。 */
    public int releaseAllDurably(UUID groupId, Set<UUID> groupMembers) {
        return releaseAllDurably(groupId, groupMembers, null);
    }

    /**
     * 运行中的中心服还须同步撤销组授权。锁序沿用合并提交的注册表 → 组表。
     * WAL 失败时保留冻结及原成员；成功时必须先摘组再解冻，否则排队任务可以在
     * release 返回和清理线程摘组之间凭旧授权重新获得刚刚释放的区块。
     */
    public int releaseAllDurably(UUID groupId, Set<UUID> groupMembers, GroupTable groups) {
        if (groupId == null) {
            return 0;
        }
        if (groupMembers == null || !groupMembers.contains(groupId)) {
            throw new IllegalArgumentException("断连释放组成员清单非法");
        }
        int released;
        synchronized (persistLock) {
            synchronized (claimLock) {
                exitFrozenGroups.add(groupId);
                Set<ChunkKey> owned = Set.copyOf(claimsOf(groupId));
                // 只有正常重进才消费断连凭证。恢复连接在 ROLE/EXIT_BEGIN 前再次中断时，
                // 空释放不能覆盖上一次的区块与成员清单，也不能追加会在重放时覆盖它的 WAL。
                released = owned.isEmpty() && disconnectRecoveries.containsKey(groupId)
                        ? 0 : disconnectLocked(groupId, owned, groupMembers);
                dependencies.discard(groupId);
                if (groups != null) groups.removeClient(groupId);
                exitFrozenGroups.remove(groupId);
            }
        }
        if (released > 0) {
            notifyOwnershipChanged(groupId);
        }
        return released;
    }

    /**
     * 已确认掉线且其余成员同意从中心恢复。沿用注册表 -> 组表锁序，避免旧组解冻、
     * 旧重连凭证与新主发放并存。这里没有旧主的最终包，不能伪造正常退出或给接管
     * 进程预授一片它没有加载的地形，新主仍须从权威存档逐列申请。
     */
    public boolean recoverDisconnectedGroup(UUID source, UUID successor, Set<UUID> remaining,
                                            GroupTable groups, BooleanSupplier confirmed) {
        synchronized (persistLock) {
            synchronized (claimLock) {
                if (!exitFrozenGroups.contains(source) || isExitFrozen(successor)
                        || !claimsOf(successor).isEmpty() || splitReservations.values().stream()
                        .anyMatch(reservation -> source.equals(reservation.source()))) return false;
                boolean committed = groups.replaceLostPrimary(source, successor, remaining, confirmed, () -> {
                    // 单条日志同时删除占用、释放回执和断连凭证，刷写失败保留冻结重试。
                    journal.appendRemoveGroup(source);
                    claims.entrySet().removeIf(entry -> source.equals(entry.getValue().groupId()));
                    removeReceiptsForGroupLocked(source);
                    removeRecoveryLocked(source);
                    markDirtyLocked();
                });
                if (!committed) return false;
                dependencies.discard(source);
                exitFrozenGroups.remove(source);
            }
        }
        notifyOwnershipChanged(source);
        return true;
    }

    /**
     * 仅在重放退出事务后、开放网络前调用。原进程的组表已经消失，未被事务冻结的
     * 普通占用按断连释放。旧组成员没有持久化证据，只保留原有的单主完整清单恢复资格。
     * 按组写 WAL 后再删占用，失败的组不附加冻结标记，下轮启动重试不会误跳过它。
     */
    public int releaseOrphanedClaimsAtStartup() {
        synchronized (persistLock) {
            synchronized (claimLock) {
                Map<UUID, Set<ChunkKey>> orphans = new HashMap<>();
                claims.forEach((key, info) -> {
                    if (!exitFrozenGroups.contains(info.groupId())) {
                        orphans.computeIfAbsent(info.groupId(), ignored -> new HashSet<>()).add(key);
                    }
                });
                int released = 0;
                for (var entry : orphans.entrySet()) {
                    released += disconnectLocked(entry.getKey(), entry.getValue(), Set.of(entry.getKey()));
                }
                return released;
            }
        }
    }

    /** 一帧同时记录断连释放及可恢复的完整清单，空清单也要留下凭证。 */
    private int disconnectLocked(UUID group, Set<ChunkKey> chunks, Set<UUID> members) {
        DisconnectClaimRecovery recovery = new DisconnectClaimRecovery(
                UUID.randomUUID(), group, chunks, members, System.currentTimeMillis());
        journal.appendDisconnectRelease(recovery);
        chunks.forEach(claims::remove);
        removeReceiptsForGroupLocked(group);
        putRecoveryLocked(group, recovery);
        markDirtyLocked();
        return chunks.size();
    }

    private void putRecoveryLocked(UUID group, DisconnectClaimRecovery recovery) {
        removeRecoveryLocked(group);
        disconnectRecoveries.put(group, recovery);
        for (ChunkKey key : recovery.chunks()) {
            recoveryGroups.computeIfAbsent(key, ignored -> new HashSet<>()).add(group);
        }
    }

    private DisconnectClaimRecovery removeRecoveryLocked(UUID group) {
        DisconnectClaimRecovery recovery = disconnectRecoveries.remove(group);
        if (recovery != null) {
            for (ChunkKey key : recovery.chunks()) {
                Set<UUID> owners = recoveryGroups.get(key);
                owners.remove(group);
                if (owners.isEmpty()) recoveryGroups.remove(key);
                recoveryReservations.remove(key, group);
            }
        }
        return recovery;
    }

    /**
     * 原子冻结某组并返回权威占用清单。冻结后普通申请/释放/releaseAll 都不能改变
     * 该组，只有 {@link #completeExitDurably} 可以耐久解除并释放事务清单内区块。
     */
    public java.util.Set<ChunkKey> freezeForExit(UUID groupId) {
        if (groupId == null) {
            return Set.of();
        }
        synchronized (claimLock) {
            freezeForDisconnect(groupId);
            return java.util.Set.copyOf(claimsOf(groupId));
        }
    }

    /** 断连回调只需立即冻结。完整清单由清理线程在释放锁内读取，避免网络线程遍历全服占用。 */
    public void freezeForDisconnect(UUID groupId) {
        synchronized (claimLock) {
            requestIdleStopLocked();
            exitFrozenGroups.add(groupId);
        }
    }

    /**
     * EXIT_BEGIN 的原子冻结与清单选择。在线组使用服务端当前占用；服务端重启后
     * 组表丢失时，可先验证客户端清单没有窃取其他组占用，再把该清单作为待恢复
     * 清单。实际补回/删除占用在 pending 元数据落盘后的 restoreExitProtection 完成。
     */
    public Set<ChunkKey> freezeOrRecoverForExit(UUID groupId,
                                                Set<ChunkKey> requestedChunks,
                                                boolean recoverOrphan) {
        return freezeOrRecoverForExit(groupId, requestedChunks,
                groupId != null ? Set.of(groupId) : Set.of(), recoverOrphan);
    }

    /** 带玩家成员清单校验的 EXIT_BEGIN 冻结/断连恢复入口。 */
    public Set<ChunkKey> freezeOrRecoverForExit(UUID groupId,
                                                Set<ChunkKey> requestedChunks,
                                                Set<UUID> requestedMembers,
                                                boolean recoverOrphan) {
        if (groupId == null || requestedChunks == null || requestedMembers == null) {
            throw new IllegalArgumentException("冻结退出清单所需参数不完整");
        }
        synchronized (claimLock) {
            if (requestIdleStopLocked()) {
                throw new IllegalStateException("中心正在交还模拟权，请稍后重试退出");
            }
            if (recoverOrphan) {
                DisconnectClaimRecovery recovery = disconnectRecoveries.get(groupId);
                if (recovery == null) {
                    Set<ChunkKey> authoritativeClaims = Set.copyOf(claimsOf(groupId));
                    // 服务端可能在 EXIT_BEGIN 前重启：组表是内存态，但注册表 claims
                    // 已耐久。只允许“非空、完整一致、单成员主客户端”的受限恢复；
                    // 空清单必须有 tombstone，多成员身份则不能信任客户端自报。
                    if (!authoritativeClaims.isEmpty()
                            && authoritativeClaims.equals(requestedChunks)
                            && requestedMembers.equals(Set.of(groupId))) {
                        exitFrozenGroups.add(groupId);
                        return authoritativeClaims;
                    }
                    throw new ExpiredExitRecovery("孤儿组没有服务端断连释放凭证");
                }
                if (!recovery.chunks().equals(requestedChunks)) {
                    throw new ExpiredExitRecovery(
                            "孤儿组请求清单与服务端断连释放凭证不一致");
                }
                if (!recovery.members().equals(requestedMembers)) {
                    throw new ExpiredExitRecovery(
                            "孤儿组玩家清单与服务端断连释放凭证不一致");
                }
                // 只信任服务端实际释放并耐久记录的清单；仍需复核期间是否被其他组
                // 占用或形成四邻冲突，绝不能覆盖释放之后产生的新权威状态。
                for (ChunkKey requested : recovery.chunks()) {
                    ClaimResult blocked = checkBlockedLocked(requested, groupId);
                    if (blocked != null) {
                        throw new IllegalStateException("断连清单与当前占用或退出预约冲突: "
                                + blocked.blockingChunk().asString());
                    }
                    if (splitReservations.values().stream().anyMatch(reservation ->
                            reservation.regions().stream().anyMatch(region -> region.protects(requested)))) {
                        throw new IllegalStateException("断连清单与组分离预约冲突: " + requested.asString());
                    }
                }
                recovery.chunks().forEach(key -> recoveryReservations.put(key, groupId));
                exitFrozenGroups.add(groupId);
                return recovery.chunks();
            }
            exitFrozenGroups.add(groupId);
            return Set.copyOf(claimsOf(groupId));
        }
    }

    /**
     * 服务端重启后以已经耐久确认的 pending 清单恢复权威占用并重新冻结。
     * 事务清单比可能落后一个周期的注册表快照更新，因此会移除该组不在清单中的
     * 陈旧占用并补回清单中缺失的占用；若某清单区块已被另一组占用则拒绝启动，
     * 不能静默覆盖潜在的新状态。
     */
    public void restoreExitProtection(UUID groupId, Set<ChunkKey> manifestChunks) {
        if (groupId == null || manifestChunks == null) {
            throw new IllegalArgumentException("恢复退出保护所需参数不完整");
        }
        synchronized (persistLock) {
            synchronized (claimLock) {
                if (requestIdleStopLocked()) {
                    throw new IllegalStateException("中心尚未交还模拟权，不能恢复退出占用");
                }
                for (ChunkKey key : manifestChunks) {
                    ClaimInfo existing = claims.get(key);
                    if (existing != null && !groupId.equals(existing.groupId())) {
                        throw new IllegalStateException("退出事务区块已被其他组占用: "
                                + key.asString() + " owner=" + existing.groupId());
                    }
                }
                journal.appendReplaceGroup(groupId, manifestChunks);
                claims.entrySet().removeIf(entry -> groupId.equals(entry.getValue().groupId())
                        && !manifestChunks.contains(entry.getKey()));
                long now = System.currentTimeMillis();
                for (ChunkKey key : manifestChunks) {
                    claims.put(key, new ClaimInfo(groupId, now, changeVersion.get() + 1));
                }
                removeRecoveryLocked(groupId);
                exitFrozenGroups.add(groupId);
                markDirtyLocked();
            }
        }
    }

    public boolean isExitFrozen(UUID groupId) {
        return groupId != null && exitFrozenGroups.contains(groupId);
    }

    /** EXIT_BEGIN 元数据未能落盘时撤销本轮内存冻结，不修改任何占用。 */
    public void cancelExitProtection(UUID groupId) {
        if (groupId != null) {
            synchronized (claimLock) {
                recoveryReservations.values().removeIf(groupId::equals);
                exitFrozenGroups.remove(groupId);
            }
        }
    }

    /**
     * 客户端选择正常 ROLE 重进时耐久放弃旧断连退出恢复资格。
     * 一次 WAL force 后即可返回；全量辅助快照留给周期 checkpoint 异步收敛。
     */
    public boolean discardDisconnectRecoveryDurably(UUID groupId) {
        if (groupId == null) {
            return false;
        }
        synchronized (claimLock) {
            DisconnectClaimRecovery recovery = disconnectRecoveries.get(groupId);
            if (recovery == null || exitFrozenGroups.contains(groupId)) {
                return false;
            }
            journal.appendConsumeDisconnectRecovery(
                    groupId, recovery.recoveryId());
            if (removeRecoveryLocked(groupId) != null) {
                markDirtyLocked();
                return true;
            }
            return false;
        }
    }

    /**
     * 只清理该退出事务清单内的区块并在解除冻结前同步持久化。持久化失败时恢复
     * 原占用并保持冻结，调用方不得返回 committed ACK。
     */
    public int completeExitDurably(UUID groupId, Set<ChunkKey> manifestChunks) {
        if (groupId == null || manifestChunks == null) {
            return 0;
        }
        int released;
        synchronized (persistLock) {
            synchronized (claimLock) {
                exitFrozenGroups.add(groupId);
                journal.appendRemoveKeys(groupId, manifestChunks);
                Map<ChunkKey, ClaimInfo> removed = new HashMap<>();
                for (ChunkKey key : manifestChunks) {
                    ClaimInfo info = claims.get(key);
                    if (info != null && groupId.equals(info.groupId())) {
                        removed.put(key, info);
                        claims.remove(key);
                    }
                }
                int removedReceipts = removeReceiptsForGroupLocked(groupId);
                DisconnectClaimRecovery removedRecovery =
                        removeRecoveryLocked(groupId);
                if (!removed.isEmpty() || removedReceipts > 0
                        || removedRecovery != null) {
                    markDirtyLocked();
                }
                exitFrozenGroups.remove(groupId);
                dependencies.discard(groupId);
                released = removed.size();
            }
        }
        if (released > 0) {
            notifyOwnershipChanged(groupId);
        }
        return released;
    }

    /**
     * 整组迁移（Phase 3 合并）：把 from 组占用的<b>全部</b>区块原子地改挂到 to 组名下。
     * <p>
     * 与"释放再申请"相比，迁移不存在中间空窗 —— 释放瞬间第三组恰好申请到这些
     * 区块会让合并双方都拿不到；原子改挂则保证合并期间区块归属始终有主。
     *
     * @return 迁移的区块数
     */
    public int migrateAll(UUID from, UUID to) {
        if (from == null || to == null || from.equals(to)) {
            return 0;
        }
        int migrated = 0;
        synchronized (claimLock) {
            if (exitFrozenGroups.contains(from) || exitFrozenGroups.contains(to)) {
                return 0;
            }
            List<ChunkKey> moving = claimsOf(from);
            migrateLocked(from, to, moving, null);
            migrated = moving.size();
        }
        if (migrated > 0) {
            LOGGER.info("区块占用整组迁移: {} → {} ({} 个区块)", from, to, migrated);
            notifyOwnershipChanged(from);
        }
        return migrated;
    }

    /**
     * 合并的唯一提交点。与 finishSplit 保持相同锁序（注册表 → 组表），同时防住
     * 断线冻结、退出预约和角色重分配。正常的零区块组也可以合并，冲突则明确返回 null。
     * prepareCommit 只构造并校验报文，绝不能在落盘前把它发给客户端。
     */
    public GroupTable.GroupInfo finishMerge(MergeDecision decision, GroupTable groups,
                                            Set<UUID> preparedSource, Predicate<UUID> unavailable,
                                            BiConsumer<Set<UUID>, List<ChunkKey>> prepareCommit) {
        UUID source = decision.sourceId();
        UUID target = decision.targetId();
        GroupTable.GroupInfo result;
        List<ChunkKey> moving;
        synchronized (claimLock) {
            MergeDecision planned = mergeDecisions.get(decision.mergeId());
            if (decision.state() != MergeDecision.State.COMMITTED || !decision.samePlan(planned)
                    || planned.state() != MergeDecision.State.PENDING) return null;
            if (source.equals(target) || isExitFrozen(source) || isExitFrozen(target)
                    || splitReservations.values().stream().anyMatch(reservation ->
                            source.equals(reservation.source()) || target.equals(reservation.source()))) {
                return null;
            }
            moving = List.copyOf(claimsOf(source));
            result = groups.mergeIntoPrimary(source, target, preparedSource, unavailable, members -> {
                prepareCommit.accept(members, moving);
                migrateLocked(source, target, moving, decision);
            });
        }
        if (result != null && !moving.isEmpty()) notifyOwnershipChanged(source);
        return result;
    }

    /** 先构造完整新视图，再 force 一条整组迁移日志，最后一次性发布给无锁查询方。 */
    private void migrateLocked(UUID from, UUID to, List<ChunkKey> moving, MergeDecision decision) {
        if (moving.isEmpty() && decision == null) return;
        Map<ChunkKey, ClaimInfo> updated = moving.isEmpty() ? claims : new ConcurrentHashMap<>(claims);
        ClaimInfo next = new ClaimInfo(to, System.currentTimeMillis(), changeVersion.get() + 1);
        for (ChunkKey key : moving) updated.put(key, next);
        if (decision == null) journal.appendMigrateGroup(from, to);
        else {
            journal.appendMerge(decision);
            mergeDecisions.put(decision.mergeId(), decision);
        }
        claims = updated;
        dependencies.discard(from);
        markDirtyLocked();
    }

    /**
     * 两道复核使用相同的证据。计划登记与冲突判定在同一把锁内完成，避免二者之间出现释放。
     * 传输就绪后再取一批还在等待的真实申请复核，只需一处冲突仍存在就应开始预同步。
     * 这里不执行网络调用，不持锁等待任何客户端回复。
     */
    public MergeContact beginMergeIfBlocked(MergeDecision plan, UUID requester, UUID target, MergeContact request) {
        PendingContact pending = planContact(plan, requester, target, request);
        return pending == null ? null : pending.contact();
    }

    public PendingContact planContact(MergeDecision plan, UUID requester, UUID target, MergeContact request) {
        synchronized (claimLock) {
            MergeContact verified = currentContact(requester, target, List.of(request));
            if (verified == null) return null;
            beginMerge(plan);
            if (verified.network() == null) return new PendingContact(verified, () -> false);
            // 传输准备可能跨多个心跳。撤销再登记和释放再重领都会改变成员身份，须重新发起。
            var continuous = dependencies.continuous(requester, target, verified);
            return new PendingContact(verified, () -> {
                synchronized (claimLock) {
                    return continuous.getAsBoolean() && currentContact(requester, target, List.of(verified)) != null;
                }
            });
        }
    }

    public record PendingContact(MergeContact contact, BooleanSupplier networkCurrent) { }

    /** 与分离预约、区块释放共用一把写锁。网络线程只做有界内存核对，不写 WAL 或读地形。 */
    Map<UUID, MergeContact> observeDependencies(UUID source, SimulationLinks report, BooleanSupplier authority) {
        synchronized (claimLock) {
            if (exitFrozenGroups.contains(source) || idleState != IdleState.INACTIVE)
                throw new IllegalStateException("当前组不能上报计算依赖");
            long now = System.nanoTime();
            var result = dependencies.update(source, report, authority, claims, now);
            splitReservations.forEach((id, split) -> {
                if (source.equals(split.source()) && dependencies.preventsSplit(source, split.regions(),
                        split.reloadSource(), claims, now)) invalidSplits.add(id);
            });
            return result;
        }
    }

    public MergeContact currentContact(UUID requester, UUID target, List<MergeContact> candidates) {
        synchronized (claimLock) {
            if (requester.equals(target) || idleState != IdleState.INACTIVE
                    || exitFrozenGroups.contains(requester) || exitFrozenGroups.contains(target)) return null;
            long now = System.nanoTime();
            for (MergeContact candidate : candidates) {
                ChunkKey key = candidate.requested();
                if (candidate.dependencyFrom() != null) {
                    if (dependencies.verifies(requester, target, candidate, claims, now)
                            && splitReservations.values().stream().noneMatch(r -> r.source().equals(requester)
                            || r.source().equals(target))) return candidate;
                    continue;
                }
                Denial denial = deniedClaims.get(new Demand(requester, key));
                if (denial == null || now - denial.nanos() >= DENIAL_TTL_NANOS
                        || !target.equals(denial.owner().groupId())
                        || (candidate.blocker() != null && !candidate.blocker().equals(denial.blocker()))
                        || claims.get(denial.blocker()) != denial.owner() || !denial.authority().getAsBoolean()) continue;
                ClaimResult current = checkClaimLocked(key, requester);
                if (current != null && current.mergeable() && denial.blocker().equals(current.blockingChunk())
                        && target.equals(current.blockingGroup())) {
                    return new MergeContact(key, denial.blocker());
                }
            }
            return null;
        }
    }

    /** 发出计划前先登记。重启后没有仍然有效的旧连接，所有未决计划一律撤销。 */
    public void beginMerge(MergeDecision plan) {
        synchronized (claimLock) {
            if (plan.state() != MergeDecision.State.PENDING || mergeDecisions.containsKey(plan.mergeId())) {
                throw new IllegalStateException("合并编号无效或重复");
            }
            journal.appendMerge(plan);
            mergeDecisions.put(plan.mergeId(), plan);
            markDirtyLocked();
        }
    }

    public void abortMerge(UUID id) {
        synchronized (claimLock) {
            MergeDecision plan = mergeDecisions.get(id);
            if (plan == null || plan.state() != MergeDecision.State.PENDING) return;
            MergeDecision aborted = plan.abort();
            journal.appendMerge(aborted);
            mergeDecisions.put(id, aborted);
            markDirtyLocked();
        }
    }

    public MergeDecision mergeDecision(UUID id) {
        synchronized (claimLock) { return mergeDecisions.get(id); }
    }

    /**
     * 指定区块迁移（Phase 3 分离）：把列表中<b>仍属 from 组</b>的区块改挂到 to 组。
     * 不属 from 组的条目静默跳过（分离请求与实际占用之间允许弱一致）。
     *
     * @return 实际迁移的区块数
     */
    public int migrate(Collection<ChunkKey> keys, UUID from, UUID to) {
        if (keys == null || keys.isEmpty() || from == null || to == null || from.equals(to)) {
            return 0;
        }
        int migrated = 0;
        synchronized (claimLock) {
            if (exitFrozenGroups.contains(from) || exitFrozenGroups.contains(to)) {
                return 0;
            }
            Set<ChunkKey> actual = new java.util.HashSet<>();
            for (ChunkKey key : keys) {
                ClaimInfo info = claims.get(key);
                if (info != null && from.equals(info.groupId())) {
                    actual.add(key);
                }
            }
            if (!actual.isEmpty()) {
                journal.appendMigrateKeys(from, to, actual);
                for (ChunkKey key : actual) {
                    claims.put(key, new ClaimInfo(to, System.currentTimeMillis(), changeVersion.get() + 1));
                    migrated++;
                }
            }
            if (migrated > 0) {
                markDirtyLocked();
            }
        }
        if (migrated > 0) {
            LOGGER.info("区块占用定向迁移: {} → {} ({} / {} 个区块)", from, to, migrated, keys.size());
            notifyOwnershipChanged(from);
        }
        return migrated;
    }

    /** 某组当前占用的全部区块（快照；诊断与合并规模评估用）。 */
    public List<ChunkKey> claimsOf(UUID groupId) {
        List<ChunkKey> result = new ArrayList<>();
        if (groupId == null) {
            return result;
        }
        for (Map.Entry<ChunkKey, ClaimInfo> e : claims.entrySet()) {
            if (groupId.equals(e.getValue().groupId())) {
                result.add(e.getKey());
            }
        }
        return result;
    }

    /**
     * 网络线程只固定收帧时已经发布的注册表版本，不展开批次或阻塞等刷盘。
     * IO 线程在写回屏障内逐格核对，即使同名组重新取得原坐标，新的授权代次也会更大。
     * 正在发布中的新 grant 暂按未生效处理，合法主端可在收到授权后重试。
     */
    public Predicate<ChunkKey> uploadAuthority(UUID group) {
        long received = changeVersion.get();
        return key -> {
            ClaimInfo info = claims.get(key);
            return info != null && info.grantVersion() <= received
                    && info.groupId().equals(group) && !isExitFrozen(group);
        };
    }

    /** 查询区块占用组；空闲返回 null。 */
    public UUID ownerOf(ChunkKey key) {
        ClaimInfo info = claims.get(key);
        return info != null ? info.groupId() : null;
    }

    /**
     * 固定暂存开始时的这一次授权。即使同一主在提交前释放又重新取得同一坐标，
     * 原快照也已过时；只比较 UUID 会漏掉这一轮重新分配。
     */
    public BooleanSupplier claimAuthority(ChunkKey key, UUID group) {
        ClaimInfo granted = claims.get(key);
        return () -> granted != null && granted.groupId().equals(group)
                && claims.get(key) == granted && !isExitFrozen(group);
    }

    /** 该区块在服务端存档中是否已有数据（探测器委托）。 */
    public boolean hasServerData(ChunkKey key) {
        return probe != null && probe.hasServerData(key);
    }

    // ------------------------------------------------------------ 持久化

    /**
     * 从持久化后端恢复上次运行的占用状态（服务端启动时调用一次）。
     * 坏数据由后端自行跳过（宁可丢一条记录也不能让服务端起不来）。
     */
    public void load() {
        boolean replayedJournal = journal.hasEntries();
        RegistryMutationJournal.AuxiliaryState auxiliary =
                journal.loadAuxiliaryState();
        RegistryMutationJournal.ReplayState recovered = journal.replayState(
                store.load(), auxiliary.releaseReceipts(),
                auxiliary.disconnectRecoveries(), auxiliary.decisions());
        Map<ChunkKey, UUID> loaded = recovered.claims();
        long now = System.currentTimeMillis();
        synchronized (claimLock) {
            for (Map.Entry<ChunkKey, UUID> e : loaded.entrySet()) {
                claims.put(e.getKey(), new ClaimInfo(e.getValue(), now));
            }
            releaseReceipts.putAll(recovered.releaseReceipts());
            recovered.disconnectRecoveries().forEach(this::putRecoveryLocked);
            mergeDecisions.putAll(recovered.decisions());
            for (MergeDecision decision : recovered.decisions().values()) {
                if (decision.state() == MergeDecision.State.PENDING) abortMerge(decision.mergeId());
            }
        }
        if (replayedJournal) {
            changeVersion.incrementAndGet();
        }
        LOGGER.info("区块注册表已恢复 {} 条占用记录（后端: {}）", loaded.size(), store.describe());
    }

    /** 启动定期落盘（scheduler 驱动；幂等）。 */
    public synchronized void startAutoPersist() {
        if (autoPersistTask != null) {
            return;
        }
        autoPersistTask = ThreadPools.scheduler().scheduleWithFixedDelay(() -> {
            try {
                persistIfDirty();
            } catch (Exception e) {
                LOGGER.error("区块注册表定期落盘失败", e);
            }
        }, AUTO_PERSIST_SECONDS, AUTO_PERSIST_SECONDS, TimeUnit.SECONDS);
    }

    /** 停止定期落盘并做最终 persist（服务端停止时调用；幂等）。 */
    public synchronized void shutdown() {
        ScheduledFuture<?> task = autoPersistTask;
        autoPersistTask = null;
        if (task != null) {
            task.cancel(false);
        }
        persist();
        store.close();
    }

    /** 有变更才落盘（定期任务用）。 */
    private void persistIfDirty() {
        if (persistedVersion.get() != changeVersion.get()) {
            persist();
        }
    }

    /** 全量落盘：保存快照并清空日志期间阻止并发变更，避免删掉尚未进快照的新日志。 */
    public void persist() {
        synchronized (persistLock) {
            synchronized (claimLock) {
                long snapshotVersion = changeVersion.get();
                Map<ChunkKey, UUID> snapshot = claimsSnapshotLocked();
                Map<UUID, ChunkReleaseReceipt> receipts =
                        Map.copyOf(releaseReceipts);
                Map<UUID, DisconnectClaimRecovery> recoveries =
                        Map.copyOf(disconnectRecoveries);
                journal.appendCheckpoint(snapshot);
                store.save(snapshot);
                journal.saveAuxiliaryState(receipts, recoveries, mergeDecisions);
                journal.clear();
                persistedVersion.accumulateAndGet(snapshotVersion, Math::max);
            }
        }
    }

    private Map<ChunkKey, UUID> claimsSnapshotLocked() {
        Map<ChunkKey, UUID> snapshot = new HashMap<>();
        for (Map.Entry<ChunkKey, ClaimInfo> entry : claims.entrySet()) {
            snapshot.put(entry.getKey(), entry.getValue().groupId());
        }
        return snapshot;
    }

    /** claimLock 内删除已终结组无法再确认的普通释放回执。 */
    private int removeReceiptsForGroupLocked(UUID groupId) {
        int before = releaseReceipts.size();
        releaseReceipts.values().removeIf(
                receipt -> groupId.equals(receipt.groupId()));
        return before - releaseReceipts.size();
    }

    private void markDirtyLocked() {
        changeVersion.incrementAndGet();
    }

    /** 只读诊断遍历不可反推授权。使用本轮映射引用，不持写锁扫描整个世界。 */
    public void visitClaims(BiConsumer<ChunkKey, UUID> visitor) {
        claims.forEach((key, info) -> visitor.accept(key, info.groupId()));
    }

    /** 仅显示最近十秒确实被其他组挡住、阻塞方仍持有同一授权的目标。 */
    public Set<ChunkKey> recentConflicts(String dimension) {
        Set<ChunkKey> result = new HashSet<>();
        long now = System.nanoTime();
        synchronized (claimLock) {
            deniedClaims.forEach((demand, denial) -> {
                if (dimension.equals(demand.requested().dimension()) && now - denial.nanos() < TimeUnit.SECONDS.toNanos(10)
                        && denial.owner() != null && claims.get(denial.blocker()) == denial.owner())
                    result.add(demand.requested());
            });
        }
        return result;
    }

    /** 当前占用总数（诊断/测试用）。 */
    public int size() {
        return claims.size();
    }
}
