package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 每个计算进程只服务一个世界，同一时刻只能准备一笔接管。接收线程独占未提交的 NBT，
 * 区块加载链只能从已发布表取数据。即便下一笔合并失败，前一次尚未消费的继承区块仍保留。
 * 所有表操作共用类锁，唤醒 future 在锁外进行，避免加载回调与归属锁交叉等待。
 */
public final class PresyncStore {
    static final int MAX_STAGED_CHUNKS = 4096;
    private static final Map<ChunkKey, CompoundTag> PUBLISHED = new HashMap<>();
    private static Pending preparing;

    private PresyncStore() { }

    /** 接收器在发 ACK_TAIL 前登记等待门。之后中心服可能先回授予，再推送 COMMIT。 */
    static final class Pending {
        private final Map<ChunkKey, CompoundTag> chunks = new HashMap<>();
        private final CompletableFuture<Void> publication = new CompletableFuture<>();

        void stage(ChunkKey key, CompoundTag tag) {
            putBounded(chunks, key, tag);
        }

        boolean contains(ChunkKey key) {
            return chunks.containsKey(key);
        }

        void updateTime(ChunkKey key, long lastUpdate) {
            CompoundTag tag = chunks.get(key);
            if (tag == null) throw new IllegalStateException("预同步时间增量缺少基线: " + key);
            tag.putLong("LastUpdate", lastUpdate);
        }

        void prepare() {
            synchronized (PresyncStore.class) {
                if (preparing != null) throw new IllegalStateException("仍有未提交的预同步事务");
                long additional = chunks.keySet().stream().filter(k -> !PUBLISHED.containsKey(k)).count();
                if (additional + PUBLISHED.size() > MAX_STAGED_CHUNKS)
                    throw new IllegalStateException("合并后的预同步暂存超限");
                preparing = this;
            }
        }

        void publish(Set<ChunkKey> inherited) {
            synchronized (PresyncStore.class) {
                if (preparing != this) throw new IllegalStateException("预同步事务已失效");
                // 快照期间 A 可能已释放部分区块，甚至转给第三组，只能认可中心服提交清单。
                // 清单中没有对应 NBT 的未生成区块仍走原来的中心服查询/生成流程。
                for (ChunkKey key : inherited) {
                    CompoundTag latest = chunks.get(key);
                    if (latest == null) PUBLISHED.remove(key);
                    else PUBLISHED.put(key, latest);
                }
                preparing = null;
                chunks.clear();
            }
            publication.complete(null);
        }

        void discard() {
            synchronized (PresyncStore.class) {
                if (preparing == this) preparing = null;
                chunks.clear();
            }
            // ABORT 未改变原归属，释放与本次合并无关的正常申请，让它们按中心服答复继续。
            publication.complete(null);
        }

        void fail(Throwable error) {
            // 中心服已提交而本地发布出错，保留门禁，禁止回退读取旧档或按种子生成。
            publication.completeExceptionally(error);
        }
    }

    public static synchronized CompletableFuture<Void> awaitPublication(ChunkKey key) {
        return preparing != null && preparing.chunks.containsKey(key)
                ? preparing.publication.copy() : CompletableFuture.completedFuture(null);
    }

    private static void putBounded(Map<ChunkKey, CompoundTag> table, ChunkKey key, CompoundTag tag) {
        if (table.size() >= MAX_STAGED_CHUNKS && !table.containsKey(key))
            throw new IllegalStateException("预同步暂存超限，不能确认完整尾部: " + key.asString());
        table.put(key, tag);
    }

    static synchronized void put(ChunkKey key, CompoundTag tag) {
        putBounded(PUBLISHED, key, tag);
    }

    public static CompoundTag take(ChunkKey key) {
        CompoundTag tag;
        synchronized (PresyncStore.class) {
            tag = PUBLISHED.remove(key);
        }
        if (tag != null) {
            // 读取已完成但 FULL holder 还未交付时也可能退出或再次迁移。先登记未确认版本，
            // 此后主线程新存盘会自然覆盖。上行内部做防御性复制，不能与 DataFixer 共享可变标签。
            ChunkClaimClient claims = GroupRuntime.claims();
            ChunkUploadService uploads = GroupRuntime.uploads();
            if (claims != null && claims.isClaimed(key) && uploads != null) uploads.enqueue(key, tag);
        }
        return tag;
    }

    /** 中心服已经移交但 B 尚未实际读取的区块也属于 B，不能在再次迁移或退出时遗漏。 */
    static synchronized Set<ChunkKey> includeUnconsumed(Set<ChunkKey> claimed) {
        if (PUBLISHED.isEmpty()) return claimed;
        Set<ChunkKey> keys = new HashSet<>(claimed);
        keys.addAll(PUBLISHED.keySet());
        return Set.copyOf(keys);
    }

    /** 非消费式快照。尾部成功之前仍允许原组恢复，不能提前摘掉其唯一副本。 */
    static synchronized CompoundTag unconsumed(ChunkKey key) {
        CompoundTag tag = PUBLISHED.get(key);
        return tag == null ? null : tag.copy();
    }

    public static synchronized int size() {
        return PUBLISHED.size();
    }

    /** 限世界实例拆除时使用，单笔事务取消只能调用自己的 discard。 */
    public static void clear() {
        Pending previous;
        synchronized (PresyncStore.class) {
            previous = preparing;
            preparing = null;
            PUBLISHED.clear();
        }
        if (previous != null) previous.fail(new IllegalStateException("预同步世界已关闭"));
    }
}
