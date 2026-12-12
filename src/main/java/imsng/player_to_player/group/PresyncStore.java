package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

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
                    else {
                        PUBLISHED.put(key, latest);
                        // 没有玩家靠近的机器也需要继续推进。只有已提交的清单可以主动唤醒。
                        IdleTicketClient.transferred(key, latest);
                    }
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

    /**
     * ACK_TAIL 后中心可能先回 grant，稍后才发包含“仅占用、无快照”的完整移交清单。
     * 读取只须等待本键的快照，释放却必须等整笔归属发布，否则晚到的清单会复活已释放的键。
     * 没有接管窗口时返回 null，正常卸载无需额外的 future 和回调分配。
     */
    static synchronized CompletableFuture<Void> ownershipPublication() {
        return preparing == null ? null : preparing.publication.copy();
    }

    /**
     * PUBLISHED 只接收中心已提交到 WAL 的检查点。无检查点的继承占用无法证明有耐久基线，
     * 不能主动回收。只接受原版已完成生成、无待移交实体、兴趣点、票据、方块事件、计划刻、
     * 方块实体和后处理的地形。未知附属格式同样保留，交给以后真正的加载和卸载路径判断。
     */
    static synchronized boolean canReleaseTerrain(ChunkKey key) {
        if (preparing != null) return false;
        CompoundTag terrain = PUBLISHED.get(key);
        if (terrain == null || !terrain.contains("xPos", Tag.TAG_INT)
                || !terrain.contains("zPos", Tag.TAG_INT) || terrain.getInt("xPos") != key.x()
                || terrain.getInt("zPos") != key.z() || !"minecraft:full".equals(terrain.getString("Status"))
                || !terrain.contains("sections", Tag.TAG_LIST) || terrain.contains("UpgradeData")
                || terrain.contains("entities") || terrain.contains("below_zero_retrogen")) return false;
        CompoundTag state = terrain.getCompound(ChunkState.KEY);
        if (state.size() != 1 || !state.contains("version", Tag.TAG_INT) || state.getInt("version") != 1)
            return false;
        if (!emptyList(terrain, "block_ticks") || !emptyList(terrain, "fluid_ticks")
                || !emptyList(terrain, "block_entities")) return false;
        if (!(terrain.get("PostProcessing") instanceof ListTag sections)) return false;
        for (Tag section : sections) {
            if (!(section instanceof ListTag queue) || !queue.isEmpty()) return false;
        }
        return true;
    }

    private static boolean emptyList(CompoundTag tag, String field) {
        return tag.get(field) instanceof ListTag list && list.isEmpty();
    }

    private static void putBounded(Map<ChunkKey, CompoundTag> table, ChunkKey key, CompoundTag tag) {
        if (table.size() >= MAX_STAGED_CHUNKS && !table.containsKey(key))
            throw new IllegalStateException("预同步暂存超限，不能确认完整尾部: " + key.asString());
        table.put(key, tag);
    }

    static synchronized void put(ChunkKey key, CompoundTag tag) {
        putBounded(PUBLISHED, key, tag);
    }

    /** 中心已确认检查点，缓存只读一次。不得将旧接管缓存当成新修改再次上行。 */
    public static synchronized CompoundTag take(ChunkKey key) {
        return PUBLISHED.remove(key);
    }

    /** 中心服已经移交但 B 尚未实际读取的区块也属于 B，不能在再次迁移或退出时遗漏。 */
    static synchronized Set<ChunkKey> includeUnconsumed(Set<ChunkKey> claimed) {
        if (PUBLISHED.isEmpty()) return claimed;
        Set<ChunkKey> keys = new HashSet<>(claimed);
        keys.addAll(PUBLISHED.keySet());
        return Set.copyOf(keys);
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
