package imsng.player_to_player.server;

import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.util.ThreadPools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 组客户端表（服务端，Phase 2；规范"组客户端：一个主客户端及其所属的副客户端"）。
 * <p>
 * 维护 组 → 主客户端 + 成员 的权威视图，供角色指派（{@link RoleAssignHandler}）
 * 与断连清理使用。<b>Phase 1/2 约定 groupId == 主客户端 clientId</b>（与
 * {@code NodeContext.groupId}、{@code ChunkRegistry.releaseAll} 的口径一致）；
 * 表结构仍显式存 primaryClientId 字段，为 Phase 3 合并时"主客户端迁移、
 * groupId 延续"预留演化空间。
 * <p>
 * 线程模型：组表与反向索引使用同一把锁，查询不会观察到合并只更新了一半的索引。
 */
public final class GroupTable {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/group-table");

    /** 组信息：主客户端 + 全部成员（含主客户端自身）。 */
    public record GroupInfo(UUID groupId, UUID primaryClientId, Set<UUID> members) {
    }

    /** groupId → 组信息。 */
    private final Map<UUID, GroupInfo> groups = new ConcurrentHashMap<>();
    /** clientId → 所属 groupId（反向索引）。 */
    // 同一个 UUID 经并组、再分离后可以重新成为同名组的主端，甚至沿用原 TCP 连接。
    // 以“这一次成员归属”持有上行顺序表。成员离组即撤销写权，旧 IO 任务只持有旧对象，
    // 不能把旧序号带进新任期。未换组的接管方及其成员则必须保持原序号。
    private record Membership(UUID group, PlayerUploadOrder uploads, ControlConnection readyHost) { }
    private final java.util.function.LongSupplier durableEpoch;

    public GroupTable() { this(() -> 0); }

    GroupTable(java.util.function.LongSupplier durableEpoch) { this.durableEpoch = durableEpoch; }

    private Membership newMembership(UUID group) {
        return new Membership(group, new PlayerUploadOrder(durableEpoch.getAsLong()), null);
    }
    private final Map<UUID, Membership> memberToGroup = new ConcurrentHashMap<>();

    /** 写路径互斥锁。 */
    private final Object lock = new Object();
    // 只在组表事务锁内变更。组解散后可在同一 Tick 内按相同 UUID 重建，
    // 比较主端名单会漏掉这种换代，旧任期的额度、睡眠与安全报告必须同时失效。
    private volatile long primaryRevision;

    public long primaryRevision() { return primaryRevision; }

    /** 仅在已提交合并后给让出方原连接一次有界停服收尾机会，随组表生命周期回收。 */
    final EnvironmentTails environmentTails = new EnvironmentTails();

    final class EnvironmentTails {
        // 两分钟只存摘要回执，不保留文件字节。限制单次交接的内存，超限返回明确错误给客户端。
        private static final int MAX_RECEIPTS = 131072;
        private record Receipt(String signature, String result) { }
        private record Tail(GroupInfo group, UUID merge, long opened, Map<String, Receipt> receipts) { }
        private final Map<ControlConnection, Tail> pending = new java.util.WeakHashMap<>();

        void open(ControlConnection connection, GroupInfo group, UUID merge) {
            synchronized (lock) {
                // mergeGroups 的返回值是通知快照，真正的组实例仍是接管方的原对象。
                GroupInfo active = groups.get(group.groupId());
                if (connection == null || active == null || !isFollower(connection.peerId(), active)) return;
                pending.put(connection, new Tail(active, merge, System.nanoTime(), new java.util.HashMap<>()));
                // 即使断线后再也没有 finish 请求，也不让存活的连接长期持有收尾回执。
                var original = new java.lang.ref.WeakReference<>(connection);
                ThreadPools.scheduler().schedule(() -> {
                    synchronized (lock) {
                        var old = original.get();
                        Tail tail = pending.get(old);
                        if (tail != null && tail.merge().equals(merge)) pending.remove(old);
                    }
                }, 2, java.util.concurrent.TimeUnit.MINUTES);
            }
        }

        private boolean isFollower(UUID client, GroupInfo group) {
            return client != null && group == groups.get(group.groupId()) && group.groupId().equals(groupOf(client))
                    && !client.equals(group.primaryClientId());
        }

        /** 授权仅属于原连接、合并事务和当前组对象。脱离原组即撤销，重新加入也不能恢复旧授权。 */
        boolean permit(ControlConnection connection, String merge) {
            synchronized (lock) {
                Tail tail = pending.get(connection);
                if (tail == null || !tail.merge().toString().equals(merge)) return false;
                if (!isFollower(connection.peerId(), tail.group())
                        || System.nanoTime() - tail.opened() > java.util.concurrent.TimeUnit.MINUTES.toNanos(2)) {
                    pending.remove(connection);
                    return false;
                }
                return true;
            }
        }

        /**
         * 文件写入已由快照管理器串行化。只在写入成功或发生确定冲突后消费路径权限。
         * ACK 丢失后的相同请求返回原回执，绝不再次执行写入或删除，避免覆盖接管者后来的修改。
         * 文件摘要和磁盘操作均在锁外完成，不能把主线程的组表访问堵在文件上传上。
         */
        String apply(ControlConnection connection, String merge, String path, String signature,
                     java.util.function.Supplier<String> write) {
            String key = Sha256.hex(path.toLowerCase(java.util.Locale.ROOT));
            Tail tail;
            synchronized (lock) {
                if (!permit(connection, merge)) return "not_primary";
                tail = pending.get(connection);
                Receipt prior = tail.receipts().get(key);
                if (prior != null) return prior.signature().equals(signature) ? prior.result() : "not_primary";
                if (tail.receipts().size() >= MAX_RECEIPTS) return "tail_limit";
            }
            String status = write.get();
            if ("applied".equals(status) || "unchanged".equals(status) || "conflict".equals(status)) {
                synchronized (lock) {
                    tail.receipts().put(key, new Receipt(signature, "applied".equals(status) ? "unchanged" : status));
                }
            }
            return status;
        }

        private void invalidate(UUID client) {
            pending.keySet().removeIf(connection -> connection != null && client.equals(connection.peerId()));
        }

        void finish(ControlConnection connection, String merge) {
            synchronized (lock) {
                if (permit(connection, merge)) pending.remove(connection);
            }
        }
    }

    /** 环境准入检查与角色写入共享同一组表事务，避免观察到merge/split的中间空表。 */
    <T> T withMutationLock(java.util.function.Supplier<T> action) {
        synchronized (lock) { return action.get(); }
    }

    /**
     * 创建一个以该客户端为主客户端的新组（groupId == primaryClientId）。
     * 该客户端若已在其他组中，先移出（重复 ROLE_REQUEST / 快速重进的防御）。
     */
    public GroupInfo createGroup(UUID primaryClientId) {
        synchronized (lock) {
            removeClientLocked(primaryClientId);
            GroupInfo info = new GroupInfo(primaryClientId, primaryClientId,
                    ConcurrentHashMap.newKeySet());
            info.members().add(primaryClientId);
            groups.put(primaryClientId, info);
            memberToGroup.put(primaryClientId, newMembership(primaryClientId));
            ++primaryRevision;
            LOGGER.info("组已创建: groupId={} (主客户端)", primaryClientId);
            return info;
        }
    }

    /**
     * 把客户端加入既有组作为副客户端。
     *
     * @return false = 组不存在（调用方应改走建组路径）
     */
    public boolean addSecondary(UUID groupId, UUID clientId) {
        synchronized (lock) {
            GroupInfo info = groups.get(groupId);
            if (info == null) {
                return false;
            }
            removeClientLocked(clientId);
            // removeClientLocked 可能解散了 clientId 自己当主的空组，重查目标组仍在
            info = groups.get(groupId);
            if (info == null) {
                return false;
            }
            info.members().add(clientId);
            memberToGroup.put(clientId, newMembership(groupId));
            LOGGER.info("副客户端 {} 加入组 {}", clientId, groupId);
            return true;
        }
    }

    /**
     * 客户端离线/退出时的清理：副客户端只摘成员；主客户端离线则整组解散
     * （Phase 2 无迁移 —— 组内副客户端的隧道会随主客户端下线自然断开，
     * 它们重新加入世界时走全新的角色指派；Phase 3 在此处接入算力再分配）。
     *
     * @return 若该客户端是主客户端，返回被解散的组 ID；否则返回 null
     */
    public UUID removeClient(UUID clientId) {
        synchronized (lock) {
            return removeClientLocked(clientId);
        }
    }

    /** 锁内清理实现（见 {@link #removeClient}）。 */
    private UUID removeClientLocked(UUID clientId) {
        environmentTails.invalidate(clientId);
        Membership old = memberToGroup.remove(clientId);
        if (old == null) {
            return null;
        }
        UUID groupId = old.group();
        GroupInfo info = groups.get(groupId);
        if (info == null) {
            return null;
        }
        if (info.primaryClientId().equals(clientId)) {
            // 主客户端离线：整组解散，成员反向索引一并清理
            groups.remove(groupId);
            ++primaryRevision;
            for (UUID member : info.members()) {
                if (groupId.equals(groupOf(member))) memberToGroup.remove(member);
            }
            LOGGER.info("组 {} 已解散（主客户端 {} 离线，{} 名成员）",
                    groupId, clientId, info.members().size());
            return groupId;
        }
        info.members().remove(clientId);
        LOGGER.info("副客户端 {} 离开组 {}", clientId, groupId);
        return null;
    }

    /** 查客户端所属组；无归属返回 null。 */
    public UUID groupOf(UUID clientId) {
        synchronized (lock) {
            Membership member = memberToGroup.get(clientId);
            return member == null ? null : member.group();
        }
    }

    /** 入队时捕获，写盘前在同一把组表锁下按对象身份复核。玩家离组再返回也视为新任期。 */
    PlayerUploadOrder playerUploads(UUID primary, UUID player) {
        synchronized (lock) {
            Membership member = memberToGroup.get(player);
            if (member == null || !primary.equals(primaryOf(member.group()))) return null;
            return member.uploads();
        }
    }

    /**
     * 游戏隧道开放与区块获权是两件事。就绪只属于本次入组和本条控制连接。
     * 新主接任、同 UUID 重建组或重新登录都会失效，重发就绪通知不能重置玩家上传序号。
     */
    boolean markWorldReady(ControlConnection host) {
        synchronized (lock) {
            UUID primary = host.peerId();
            if (primary == null || !primary.equals(primaryOf(primary))) return false;
            var membership = memberToGroup.get(primary);
            if (membership == null || !primary.equals(membership.group())) return false;
            memberToGroup.put(primary, new Membership(primary, membership.uploads(), host));
            return true;
        }
    }

    boolean worldReady(UUID primary, ControlConnection host) {
        synchronized (lock) {
            var member = memberToGroup.get(primary);
            return host != null && member != null && member.readyHost() == host;
        }
    }

    /** 查组的主客户端；组不存在返回 null。 */
    public UUID primaryOf(UUID groupId) {
        synchronized (lock) {
            GroupInfo info = groups.get(groupId);
            return info != null ? info.primaryClientId() : null;
        }
    }

    /**
     * 记录申请入队时的组实例。旧主并组后即使再以相同 UUID 独立建组，旧队列里的
     * 申请也不能得到授权。调用方须在区块注册表的写锁内复核，和合并使用相同锁序。
     */
    public BooleanSupplier primaryAuthority(UUID primary) {
        if (primary == null) return () -> false;
        synchronized (lock) {
            GroupInfo expected = groups.get(primary);
            if (expected == null || !primary.equals(expected.primaryClientId())) return () -> false;
            return () -> {
                synchronized (lock) { return expected == groups.get(primary); }
            };
        }
    }

    /**
     * 在已完成的会话检查内提交一次依赖当前主任期的短事务。事务内不能重新进入区块注册表写锁，
     * 防止与合并持有的锁序相反。排队期间同 UUID 重建的组也不得提交上一轮的修改。
     */
    public <T> T commitAsPrimary(BooleanSupplier authority, java.util.concurrent.Callable<T> action) throws Exception {
        synchronized (lock) {
            if (!authority.getAsBoolean()) throw new IllegalStateException("提交时主端任期已改变");
            return action.call();
        }
    }

    /** 组成员快照（防御性拷贝）；组不存在返回空集。 */
    public Set<UUID> membersOf(UUID groupId) {
        synchronized (lock) {
            GroupInfo info = groups.get(groupId);
            return info != null ? Set.copyOf(info.members()) : Set.of();
        }
    }

    /**
     * 合并两组（Phase 3，规范"合并"）：groupA 与 groupB 的全部成员并入一个新组，
     * 主客户端为 newPrimary（算力分配的胜者）。<b>groupId 约定延续 Phase 1/2 口径
     * （groupId == 新主客户端 clientId）</b>——注册表迁移（{@code ChunkRegistry.migrateAll}）
     * 与断连清理（releaseAll(peerId)）都依赖该口径，不在本期打破。
     *
     * @return 合并后的组信息；任一组不存在或 newPrimary 不在两组成员内返回 null
     */
    public GroupInfo mergeGroups(UUID groupA, UUID groupB, UUID newPrimary) {
        return mergeGroups(groupA, groupB, newPrimary, ignored -> {});
    }

    private GroupInfo mergeGroups(UUID groupA, UUID groupB, UUID newPrimary,
                                  Consumer<Set<UUID>> beforePublish) {
        synchronized (lock) {
            GroupInfo a = groups.get(groupA);
            GroupInfo b = groups.get(groupB);
            if (a == null || b == null || groupA.equals(groupB)) {
                return null;
            }
            if (!a.members().contains(newPrimary) && !b.members().contains(newPrimary)) {
                return null; // 新主必须来自合并双方（防状态漂移）
            }
            GroupInfo merged = new GroupInfo(newPrimary, newPrimary,
                    ConcurrentHashMap.newKeySet());
            merged.members().addAll(a.members());
            merged.members().addAll(b.members());
            // 两组在此之前始终原样可用。预检和归属 WAL 任一个失败都不能拆掉旧组。
            Set<UUID> members = Set.copyOf(merged.members());
            beforePublish.accept(members);
            // 接管方原本就能继续申请区块，保留它的组实例与已排队的合法申请；
            // 仅让出方的授权立即失效。通知端拿到独立快照，不受后续加退组影响。
            GroupInfo continuing = groups.get(newPrimary);
            if (!groupA.equals(newPrimary)) groups.remove(groupA);
            if (!groupB.equals(newPrimary)) groups.remove(groupB);
            if (continuing != null) continuing.members().addAll(members);
            else groups.put(newPrimary, merged);
            for (UUID member : merged.members()) {
                if (continuing == null || !newPrimary.equals(groupOf(member))) {
                    memberToGroup.put(member, newMembership(newPrimary));
                }
            }
            ++primaryRevision;
            LOGGER.info("组已合并: {} + {} → {} (主客户端 {}, {} 名成员)",
                    groupA, groupB, newPrimary, newPrimary, merged.members().size());
            return new GroupInfo(newPrimary, newPrimary, members);
        }
    }

    /**
     * 预建连接的成员集合必须与提交时一致。校验和并组共用组表锁，防新成员恰在
     * 检查后加入而没有预建隧道。变更时返回 null，原组保留，下次计划重新准备。
     */
    public GroupInfo mergePreparedGroups(UUID groupA, UUID groupB, UUID newPrimary,
                                          UUID sourceGroup, Set<UUID> preparedSourceMembers) {
        synchronized (lock) {
            GroupInfo source = groups.get(sourceGroup);
            if (source == null || !source.members().equals(preparedSourceMembers)) return null;
            return mergeGroups(groupA, groupB, newPrimary);
        }
    }

    /**
     * 正式接管只允许两个现任主客户端之间的 A → B。退出预约也在本锁内发布，
     * 所以截止到 WAL 落盘前，都能拦下准备阶段之后才发生的退出或成员变化。
     * 调用方先持有注册表写锁，beforePublish 只做本次提交的预检与归属写入。
     */
    public GroupInfo mergeIntoPrimary(UUID source, UUID target, Set<UUID> preparedMembers,
                                      Predicate<UUID> unavailable, Consumer<Set<UUID>> beforePublish) {
        synchronized (lock) {
            if (!source.equals(primaryOf(source)) || !target.equals(primaryOf(target))
                    || !groups.get(source).members().equals(preparedMembers)
                    || unavailable.test(source) || unavailable.test(target)) return null;
            return mergeGroups(source, target, target, beforePublish);
        }
    }

    /**
     * 组分离（Phase 3，规范"分离"）：把 departing 成员集从原组摘出，
     * 组成以 newPrimary 为主的新组（groupId == newPrimary）。
     * <p>
     * 单端分离是 departing 只有一个成员的特例。原组主客户端不允许被分走
     * （规范语义：分离的是"渲染区域无交集的副客户端"；主客户端迁移走合并流程）。
     *
     * @return 新组信息；原组不存在 / departing 含原组主 / newPrimary 不在 departing
     *         内时返回 null（调用方回 ERROR）
     */
    public GroupInfo splitGroup(UUID groupId, Set<UUID> departing, UUID newPrimary) {
        synchronized (lock) {
            GroupInfo info = groups.get(groupId);
            if (info == null || departing == null || departing.isEmpty()
                    || !departing.contains(newPrimary)
                    || departing.contains(info.primaryClientId())
                    || !info.members().containsAll(departing)) {
                return null;
            }
            info.members().removeAll(departing);
            departing.forEach(environmentTails::invalidate);
            GroupInfo fresh = new GroupInfo(newPrimary, newPrimary,
                    ConcurrentHashMap.newKeySet());
            fresh.members().addAll(departing);
            groups.put(newPrimary, fresh);
            for (UUID member : departing) {
                memberToGroup.put(member, newMembership(newPrimary));
            }
            ++primaryRevision;
            LOGGER.info("组已分离: {} 名成员离开组 {} 组成新组 {}（主客户端 {}）",
                    departing.size(), groupId, newPrimary, newPrimary);
            return fresh;
        }
    }

    /**
     * 非正常断主只有中心可发布接任。上层已持有注册表锁，在组表锁内复核原组和
     * 每个成员控制连接。先完成耐久撤销，后建立空占用的新组，失效的旧申请不可复活。
     */
    public boolean replaceLostPrimary(UUID source, UUID successor, Set<UUID> remaining,
                                      BooleanSupplier confirmed, Runnable revoke) {
        synchronized (lock) {
            GroupInfo current = groups.get(source);
            if (current == null || !source.equals(current.primaryClientId()) || remaining.contains(source)
                    || !remaining.contains(successor) || groups.containsKey(successor)
                    || current.members().size() != remaining.size() + 1
                    || !current.members().containsAll(remaining) || !confirmed.getAsBoolean()) return false;
            revoke.run();
            // 所有 splitGroup 前置条件均在本锁内完成验证，期间不会另有加退组插入。
            splitGroup(source, remaining, successor);
            removeClientLocked(source);
            return true;
        }
    }

    /** 排空期间成员变化必须重新准备，不能让新加入者的加载需求被悄悄拆走。 */
    public GroupInfo splitPreparedGroup(UUID groupId, Set<UUID> departing,
                                         UUID newPrimary, Set<UUID> preparedMembers) {
        synchronized (lock) {
            GroupInfo current = groups.get(groupId);
            if (current == null || !current.members().equals(preparedMembers)) return null;
            return splitGroup(groupId, departing, newPrimary);
        }
    }

    /** 登录预检只需判断是否还有在线组，不要为每次握手拷贝整个主端列表。 */
    boolean hasGroups() {
        synchronized (lock) { return !groups.isEmpty(); }
    }

    /** 组是否存在。 */
    public boolean exists(UUID groupId) {
        synchronized (lock) { return groups.containsKey(groupId); }
    }

    /**
     * 全部在线组的主客户端快照（Phase 4 指令/聊天分发用：服务端把消息下放给
     * "其他的主客户端"）。防御性拷贝，调用方可自由过滤。
     */
    public Map<UUID, UUID> primariesSnapshot() {
        synchronized (lock) {
            Map<UUID, UUID> result = new java.util.HashMap<>();
            for (GroupInfo info : groups.values()) {
                result.put(info.groupId(), info.primaryClientId());
            }
            return result;
        }
    }

    /** 同一把锁内一次复制组与成员，防止两次查询之间恰逢分离，导致在线目录重复或漏人。 */
    Map<UUID, GroupInfo> groupsSnapshot() {
        synchronized (lock) {
            Map<UUID, GroupInfo> snapshot = new java.util.TreeMap<>();
            for (GroupInfo group : groups.values()) {
                snapshot.put(group.groupId(), new GroupInfo(group.groupId(), group.primaryClientId(),
                        Set.copyOf(group.members())));
            }
            return snapshot;
        }
    }

    /** 清空全表（服务停止时调用）。 */
    public void clear() {
        synchronized (lock) {
            if (!groups.isEmpty()) ++primaryRevision;
            groups.clear();
            memberToGroup.clear();
        }
    }
}
