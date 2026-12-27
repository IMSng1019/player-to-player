package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

/**
 * 计算实例的一次原子提交。每帧列出当前完整区块的全部键，遗漏的键从影子活动集合删除，
 * 不代表从中心存档删除。普通增量可引用紧邻且已确认的前一帧，丢帧时只允许从完整基线重新开始。
 * 独立进程的任期用随机实例 ID 区分，同名玩家再次升主不能接用前一条链。
 */
public final class TickFrame {
    public static final int MAX_WIRE = 64 << 20;
    public static final int MAX_COLUMNS = 4096;
    public static final int MAX_MEMBERS = 256;
    private final UUID owner, instance, transaction;
    private final long sequence, tick;
    private final String previous;
    private final List<Column> columns;
    private final Map<UUID, byte[]> players;

    TickFrame(UUID owner, UUID instance, UUID transaction, long sequence, long tick, String previous,
              Map<UUID, byte[]> players, List<Column> columns) {
        this.owner = Objects.requireNonNull(owner);
        this.instance = Objects.requireNonNull(instance);
        this.transaction = Objects.requireNonNull(transaction);
        if (sequence <= 0 || tick < 0 || !players.containsKey(owner) || players.size() > MAX_MEMBERS
                || columns.size() > MAX_COLUMNS || !(previous.isEmpty() || previous.length() == 64))
            throw new IllegalArgumentException("时间帧身份、序号或规模不合法");
        this.sequence = sequence;
        this.tick = tick;
        this.previous = previous;
        this.players = copyPlayers(players);
        this.columns = List.copyOf(columns);
        var keys = new java.util.HashSet<ChunkKey>();
        for (var item : columns) {
            if (!keys.add(item.key()) || (baseline() && item.clockOnly()))
                throw new IllegalArgumentException("重复区块或基线包含增量引用");
        }
    }

    public UUID owner() { return owner; }
    public UUID instance() { return instance; }
    public UUID transaction() { return transaction; }
    public long sequence() { return sequence; }
    public long tick() { return tick; }
    public String previous() { return previous; }
    public boolean baseline() { return previous.isEmpty(); }
    public List<Column> columns() { return columns; }
    public Map<UUID, byte[]> players() { return copyPlayers(players); }
    /** players 为不可变映射。只排后台物化时不再复制每位玩家的完整压缩载荷。 */
    public java.util.Set<UUID> playerIds() { return players.keySet(); }

    private static Map<UUID, byte[]> copyPlayers(Map<UUID, byte[]> source) {
        Map<UUID, byte[]> copy = new HashMap<>();
        source.forEach((key, bytes) -> {
            if (bytes.length == 0 || bytes.length > PlayerStateNbt.MAX_PLAYER_NBT_BYTES)
                throw new IllegalArgumentException("时间帧玩家数据超过上限");
            copy.put(key, bytes.clone());
        });
        return Map.copyOf(copy);
    }

    public static TickFrame decode(byte[] bytes) throws IOException { return TickWire.decode(bytes); }

    public byte[] encode() throws IOException { return TickWire.encode(this); }

    /** 时间引用只能落到真实的、有两个长整型时间字段的完整列。 */
    public static boolean supportsClocks(ChunkKey key, byte[] compressed) throws IOException {
        var tag = NbtIo.readCompressed(new ByteArrayInputStream(compressed), NbtAccounter.create(32L << 20));
        requireColumn(key, tag);
        return tag.contains("LastUpdate", Tag.TAG_LONG) && tag.contains("InhabitedTime", Tag.TAG_LONG);
    }

    public record Column(ChunkKey key, byte[] full, long updated, long inhabited) {
        public Column {
            Objects.requireNonNull(key);
            if (full != null && (full.length == 0 || full.length > ChunkDelta.MAX_PAYLOAD_BYTES))
                throw new IllegalArgumentException("时间帧列大小异常");
            full = full == null ? null : full.clone();
        }
        @Override public byte[] full() { return full == null ? null : full.clone(); }
        public boolean clockOnly() { return full == null; }

        /** 基线内容只能来自前序已确认帧，不能从未授权的本地旧 MCA 猜测。 */
        public byte[] restore(byte[] base) throws IOException {
            byte[] bytes = clockOnly() ? base : full;
            if (bytes == null) throw new IOException("时间帧缺少连续基线");
            var tag = NbtIo.readCompressed(new ByteArrayInputStream(bytes), NbtAccounter.create(32L << 20));
            requireColumn(key, tag);
            if (!clockOnly()) return bytes.clone();
            if (!tag.contains("LastUpdate", Tag.TAG_LONG) || !tag.contains("InhabitedTime", Tag.TAG_LONG))
                throw new IOException("时间增量引用了没有两个时钟的区块");
            tag.putLong("LastUpdate", updated);
            tag.putLong("InhabitedTime", inhabited);
            return CheckpointNbt.compress(tag);
        }
    }

    private static void requireColumn(ChunkKey key, CompoundTag tag) {
        if (!tag.contains("xPos", Tag.TAG_INT) || !tag.contains("zPos", Tag.TAG_INT)
                || key.x() != tag.getInt("xPos") || key.z() != tag.getInt("zPos")
                || !tag.contains(ChunkState.KEY, Tag.TAG_COMPOUND)
                || !List.of("minecraft:full", "full").contains(tag.getString("Status")))
            throw new IllegalArgumentException("时间帧区块不是已确认的完整列或坐标不一致");
        ChunkState.validate(new net.minecraft.world.level.ChunkPos(key.x(), key.z()), tag);
    }

    /** 模拟连续性只在中心回执后推进。失败不消耗序号，网络结果不明时原封重发 Prepared。 */
    public static final class Encoder {
        private final UUID owner, instance = UUID.randomUUID();
        private long sequence;
        private String parent = "";
        private Map<ChunkKey, String> bases = Map.of();

        public Encoder(UUID owner) { this.owner = Objects.requireNonNull(owner); }
        public long sequence() { return sequence; }

        public Prepared prepare(long tick, Map<UUID, byte[]> players, Map<ChunkKey, CompoundTag> active,
                                boolean full) throws IOException {
            return assemble(tick, players, ordered(active, CheckpointNbt.Measured::new), full, null);
        }

        Prepared prepareMeasured(long tick, Map<UUID, byte[]> players, Map<ChunkKey, CheckpointNbt.Measured> active,
                                 boolean full) throws IOException {
            return assemble(tick, players, ordered(active, Function.identity()), full, null);
        }

        private record Capture(ChunkKey key, CheckpointNbt.Measured snapshot) {
            String digest() { return snapshot.base(key); }
        }

        private static <T> List<Capture> ordered(Map<ChunkKey, T> active,
                                                  Function<T, CheckpointNbt.Measured> measure) throws IOException {
            if (active.size() > MAX_COLUMNS) throw new IOException("时间帧的完整区块超过数量上限");
            // 保持线上按完整键字符串排列的顺序，每列只生成一次排序键。校验不交给并行任务。
            var sorted = new TreeMap<String, Capture>();
            for (var entry : active.entrySet()) {
                ChunkKey key = entry.getKey();
                var tag = measure.apply(entry.getValue());
                requireColumn(key, tag.tag());
                if (sorted.put(key.asString(), new Capture(key, tag)) != null)
                    throw new IOException("时间帧区块的序列化坐标重复");
            }
            return new ArrayList<>(sorted.values());
        }

        /**
         * 从计算池发起。只分摊已脱离世界的 NBT 比对，每份标签由一个任务只读处理。
         * 至少 80 列才分配一份工作，每帧最多四份。单核、双核和小帧在当前编码线程完成。
         * 没有池内同步等待。即使任务派发被拒绝，也先收拢已经派发的部分，再报告整帧失败。
         */
        CompletableFuture<Prepared> prepareConcurrent(long tick, Map<UUID, byte[]> players,
                Map<ChunkKey, CheckpointNbt.Measured> active, boolean full, Executor executor, int processors)
                throws IOException {
            int lanes = Math.min(4, Math.min(processors - 1, active.size() / 80));
            if (lanes < 2) return CompletableFuture.completedFuture(prepareMeasured(tick, players, active, full));
            var columns = ordered(active, Function.identity());
            String[] digests = new String[columns.size()];
            var tasks = new ArrayList<CompletableFuture<Void>>(lanes);
            for (int lane = 0; lane < lanes; lane++) {
                int first = lane;
                try {
                    tasks.add(CompletableFuture.runAsync(() -> {
                        // 交错分派，避免生成密集区和大量空列分别集中到两个任务。
                        for (int i = first; i < columns.size(); i += lanes) digests[i] = columns.get(i).digest();
                    }, executor));
                } catch (RejectedExecutionException rejected) {
                    tasks.add(CompletableFuture.failedFuture(rejected));
                    break;
                }
            }
            return CompletableFuture.allOf(tasks.toArray(CompletableFuture<?>[]::new)).thenApply(ignored -> {
                try { return assemble(tick, players, columns, full, digests); }
                catch (IOException ex) { throw new CompletionException(ex); }
            });
        }

        /** 不论后台任务的完成顺序如何，比较上一帧、全量压缩、检查字节上限及组帧只有一条路径。 */
        private Prepared assemble(long tick, Map<UUID, byte[]> players, List<Capture> columns,
                                  boolean full, String[] digests) throws IOException {
            var next = new HashMap<ChunkKey, String>();
            var changes = new ArrayList<Column>(columns.size());
            boolean baseline = full || sequence == 0;
            long bytes = 0;
            for (int i = 0; i < columns.size(); i++) {
                var column = columns.get(i);
                ChunkKey key = column.key();
                CompoundTag tag = column.snapshot().tag();
                String value = digests == null ? column.digest() : digests[i];
                if (value != null) next.put(key, value);
                if (!baseline && value != null && value.equals(bases.get(key))) {
                    changes.add(new Column(key, null, tag.getLong("LastUpdate"), tag.getLong("InhabitedTime")));
                } else {
                    byte[] gzip = CheckpointNbt.compress(tag);
                    bytes += gzip.length;
                    if (bytes > MAX_WIRE) throw new IOException("完整时间帧超过大小上限");
                    changes.add(new Column(key, gzip, 0, 0));
                }
            }
            TickFrame frame = new TickFrame(owner, instance, UUID.randomUUID(), sequence + 1, tick,
                    baseline ? "" : parent, players, changes);
            return new Prepared(frame, TickWire.encode(frame), next);
        }

        public void confirm(Prepared pending, String digest) {
            if (!pending.digest.equals(digest)) throw new IllegalArgumentException("时间帧回执摘要错误");
            if (!instance.equals(pending.frame.instance) || pending.frame.sequence != sequence + 1)
                throw new IllegalStateException("时间帧不属于本次计算或回执乱序");
            bases = pending.bases;
            parent = digest;
            sequence++;
        }
    }

    public static final class Prepared {
        private final TickFrame frame;
        private final byte[] bytes;
        private final String digest;
        private final Map<ChunkKey, String> bases;
        private Prepared(TickFrame frame, byte[] bytes, Map<ChunkKey, String> bases) {
            this.frame = frame;
            this.bytes = bytes;
            digest = Sha256.hex(bytes);
            this.bases = Map.copyOf(bases);
        }
        public TickFrame frame() { return frame; }
        public byte[] wire() { return bytes.clone(); }
        public int byteCount() { return bytes.length; }
        byte[] fragment(int index) { return ExitPayloadProtocol.fragment(bytes, index); }
        public String digest() { return digest; }
    }

    /** 独立计算 JVM 使用的被动状态机。先构造下一帧，所有区块和玩家可用后才交换版本。 */
    public static final class Mirror {
        private final long capacity;
        private UUID session, owner;
        private long sequence, bytes;
        private String digest;
        // 新的时钟直接替换旧的两个 long，始终只引用最后一份完整压缩列，避免
        // 逐刻重压整个世界或在连续运行数小时后积累一条无限增长的引用链。
        private record Saved(byte[] base, boolean supportsClocks, Column clock) {
            byte[] read() throws IOException { return clock == null ? base.clone() : clock.restore(base); }
        }
        private Map<ChunkKey, Saved> chunks = Map.of();
        private Map<UUID, byte[]> players = Map.of();

        public Mirror(long capacity) { this.capacity = capacity; }

        public boolean apply(byte[] wire) throws IOException { return apply(null, wire); }

        /** expectedOwner 取自中心指派的租约，不能用对方载荷自报的身份为它授权。 */
        public synchronized boolean apply(UUID expectedOwner, byte[] wire) throws IOException {
            TickFrame frame = TickWire.decode(wire);
            if (expectedOwner != null && !expectedOwner.equals(frame.owner)) return false;
            String hash = Sha256.hex(wire);
            if (session != null && (!session.equals(frame.instance) || !owner.equals(frame.owner))) return false;
            if (frame.sequence <= sequence) return frame.sequence == sequence && hash.equals(digest);
            if (!frame.baseline() && (sequence + 1 != frame.sequence || !frame.previous.equals(digest))) return false;
            Map<ChunkKey, Saved> staged = new HashMap<>();
            long occupied = frame.players.values().stream().mapToLong(value -> value.length).sum();
            if (occupied > capacity) return false;
            for (var change : frame.columns) {
                Saved materialized;
                if (change.clockOnly()) {
                    Saved prior = chunks.get(change.key);
                    if (prior == null || !prior.supportsClocks) return false;
                    materialized = new Saved(prior.base, true, change);
                } else {
                    // 嵌套类直接取私有数组，不向调用方暴露可变视图。
                    materialized = new Saved(change.full, supportsClocks(change.key, change.full), null);
                }
                occupied += materialized.base.length;
                if (occupied > capacity) return false;
                staged.put(change.key, materialized);
            }
            chunks = Map.copyOf(staged);
            players = frame.players;
            session = frame.instance;
            owner = frame.owner;
            sequence = frame.sequence;
            bytes = occupied;
            digest = hash;
            return true;
        }

        public synchronized boolean contains(ChunkKey key) { return chunks.containsKey(key); }

        public byte[] chunk(ChunkKey key) throws IOException {
            Saved value;
            synchronized (this) { value = chunks.get(key); }
            return value == null ? null : value.read();
        }
        public synchronized byte[] player(UUID id) { return copy(players.get(id)); }
        private byte[] copy(byte[] value) { return value == null ? null : value.clone(); }
        public synchronized long sequence() { return sequence; }
        public synchronized int size() { return chunks.size(); }
        public synchronized long bytes() { return bytes; }
        public synchronized UUID owner() { return owner; }
        public synchronized UUID instance() { return session; }
        public synchronized String digest() { return digest; }
    }
}
