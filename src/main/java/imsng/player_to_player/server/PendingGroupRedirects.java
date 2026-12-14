package imsng.player_to_player.server;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 新组就绪前暂存跟随成员。每次登记拥有独立对象，即使主客户端和成员名单完全相同，
 * 也属于另一轮交接；定时器必须携带该轮登记对象，不能仅凭可复用的组UUID结束等待。
 */
final class PendingGroupRedirects {
    static final class Entry {
        // 每一轮独立计时。组 UUID 可能复用，不能按组累计到上轮交接的等待时间。
        private final long registeredNanos = System.nanoTime();
        private final Set<UUID> members;
        private Entry(Set<UUID> members) { this.members = Set.copyOf(members); }
        long waitedMillis() { return (System.nanoTime() - registeredNanos) / 1_000_000; }
        Set<UUID> members() { return members; }
        Set<UUID> currentMembers(UUID group, java.util.function.Function<UUID, UUID> groupOf) {
            // READY/超时到达时原成员可能已退出、重新连接或迁入另一组；旧通知不能
            // 越过当前权威归属把新世界切走。发送者还需在实际send前再核对一次归属。
            Set<UUID> current = new java.util.HashSet<>();
            for (UUID member : members) {
                if (group.equals(groupOf.apply(member))) current.add(member);
            }
            return Set.copyOf(current);
        }
    }

    private final Map<UUID, Entry> pending = new ConcurrentHashMap<>();

    Entry register(UUID group, Set<UUID> members) {
        Entry entry = new Entry(members);
        pending.put(group, entry);
        return entry;
    }

    Entry ready(UUID group) { return pending.remove(group); }

    Entry expire(UUID group, Entry expected) {
        // Entry刻意保留对象身份语义，不按成员集合比较；同组同成员的新分离也不能被旧timer删除。
        // ConcurrentHashMap条件删除与就绪消费线性化，只有一个分支能够取走本轮成员。
        return pending.remove(group, expected) ? expected : null;
    }

    void clear() { pending.clear(); }
}
