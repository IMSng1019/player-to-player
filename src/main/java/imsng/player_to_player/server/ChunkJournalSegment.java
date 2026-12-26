package imsng.player_to_player.server;

import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.server.DurableChunkJournal.BatchKey;
import imsng.player_to_player.server.DurableChunkJournal.Entry;
import imsng.player_to_player.server.DurableChunkJournal.SeenBatch;
import imsng.player_to_player.util.Sha256;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 只读世界日志段。前段每个坐标只有一份完整的压缩 NBT，后段是排序的定长回执。
 * 区块索引只存文件偏移和长度。回执每页仅常驻一个定位键及少量筛选位，命中时仍从
 * 磁盘比对完整的所有者、事务号、批号和摘要。筛选位碰撞最多造成一次额外读取。
 * 整段摘要由 chunks.wal 中的目录保护，首次发布和每次启动都流式复核。
 */
final class ChunkJournalSegment {
    private static final int MAGIC = 0x50545347; // PTSG
    private static final int VERSION = 1;
    private static final int ENTRY_INFO = 16 + 8 + 8 + 4 + 32;
    private static final int RECEIPT_BYTES = 16 + 16 + 4 + 8 + 32 + 4 + 8;
    private static final int PAGE = 128;
    private static final int BUFFER = 128 * 1024;
    private static final HexFormat HEX = HexFormat.of();

    record Description(UUID id, long bytes, String digest) {
        Path file(Path directory) { return directory.resolve("chunks-" + id + ".segment"); }
    }

    private record Location(long position, int size) { }
    private record Receipt(BatchKey key, SeenBatch seen) { }
    final Description description;
    final Path path;
    private final Map<ChunkKey, Location> index = new java.util.LinkedHashMap<>();
    private final List<BatchKey> firstKeys = new ArrayList<>();
    private final BitSet filter = new BitSet();
    private int filterSize;
    private long receiptsAt;
    private int receiptCount;
    private int batches;

    private ChunkJournalSegment(Path directory, Description description) {
        this.description = description;
        path = description.file(directory);
    }

    int batchCount() { return batches; }
    boolean contains(ChunkKey key) { return index.containsKey(key); }
    Set<ChunkKey> keys() { return index.keySet(); }

    /** 短期打开，读完即关，Windows 上不会因陈旧读句柄阻止旧段回收。 */
    Entry read(ChunkKey key) {
        Location location = index.get(key);
        if (location == null) return null;
        try (FileChannel file = open(path)) {
            return read(file, key, location);
        } catch (IOException failure) {
            throw new UncheckedIOException("不能读取已确认的区块日志段 " + key.asString(), failure);
        }
    }

    private static Entry read(FileChannel file, ChunkKey key, Location location) throws IOException {
        ByteBuffer data = readAt(file, location.position(), ENTRY_INFO + location.size());
        UUID owner = uuid(data);
        long version = data.getLong(), epoch = data.getLong();
        if (data.getInt() != location.size()) throw new IOException("封存区块长度已变化");
        byte[] digest = new byte[32], value = new byte[location.size()];
        data.get(digest).get(value);
        // Entry 构造时校验 SHA-256，遇错必须让上游重试，不能将损坏解释成从未生成。
        return new Entry(owner, key, version, epoch, value, HEX.formatHex(digest));
    }

    private int filterIndex(int hash) {
        int spread = hash * 0x9e3779b9;
        return Math.floorMod(spread ^ (spread >>> 16), filterSize);
    }

    SeenBatch lookup(BatchKey key) {
        int hash = key.hashCode();
        if (receiptCount == 0 || !filter.get(filterIndex(hash))
                || !filter.get(filterIndex(Integer.rotateLeft(hash, 13)))) return null;
        int page = Collections.binarySearch(firstKeys, key);
        if (page < 0) page = -page - 2;
        if (page < 0) return null;
        int start = page * PAGE;
        int count = Math.min(PAGE, receiptCount - start);
        try (FileChannel file = open(path)) {
            ByteBuffer buffer = readAt(file, receiptsAt + (long) start * RECEIPT_BYTES, count * RECEIPT_BYTES);
            int lo = 0, hi = count - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                buffer.position(mid * RECEIPT_BYTES);
                Receipt item = decode(buffer);
                int comparison = item.key().compareTo(key);
                if (comparison == 0) return item.seen();
                if (comparison < 0) lo = mid + 1;
                else hi = mid - 1;
            }
            return null;
        } catch (IOException failure) {
            throw new UncheckedIOException("历史批次回执读取失败", failure);
        }
    }

    /** 文件受目录摘要约束，绝不按文件内容指定的路径读取。 */
    static ChunkJournalSegment load(Path directory, Description description, long epoch) throws IOException {
        var segment = new ChunkJournalSegment(directory, description);
        if (!Files.isRegularFile(segment.path, LinkOption.NOFOLLOW_LINKS)
                || Files.size(segment.path) != description.bytes()) throw new IOException("封存日志段缺失或大小不符");
        var digest = Sha256.newDigest();
        try (var file = open(segment.path);
             var in = new DataInputStream(new BufferedInputStream(
                     new DigestInputStream(Channels.newInputStream(file), digest), BUFFER))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION) throw new IOException("未知日志段格式");
            long offset = 8;
            byte[] scratch = new byte[BUFFER];
            Map<String, String> dimensions = new HashMap<>();
            while (true) {
                int bytes = in.readInt();
                offset += 4;
                if (bytes == 0) break;
                if (bytes < 0 || bytes > 65536) throw new IOException("日志段维度长度越界");
                byte[] name = new byte[bytes];
                in.readFully(name);
                String raw = new String(name, StandardCharsets.UTF_8);
                ChunkKey key = new ChunkKey(dimensions.computeIfAbsent(raw, k -> k), in.readInt(), in.readInt());
                offset += bytes + 8;
                in.readFully(scratch, 0, 16);
                long version = in.readLong(), written = in.readLong();
                int size = in.readInt();
                if (version < 0 || written <= 0 || written > epoch || size <= 0 || size > ChunkDelta.MAX_PAYLOAD_BYTES
                        || segment.index.put(key, new Location(offset, size)) != null)
                    throw new IOException("日志段区块重复或记录无效");
                // 必须读过载荷而非 skip，使段摘要覆盖每个字节；内存与区块总量无关。
                for (int left = size + 32; left > 0; ) {
                    int n = Math.min(left, scratch.length);
                    in.readFully(scratch, 0, n);
                    left -= n;
                }
                offset += ENTRY_INFO + size;
            }
            segment.receiptsAt = offset;
            long bytes = description.bytes() - offset;
            if (bytes < 0 || bytes % RECEIPT_BYTES != 0 || bytes / RECEIPT_BYTES > Integer.MAX_VALUE)
                throw new IOException("日志段回执区长度无效");
            segment.receiptCount = (int) (bytes / RECEIPT_BYTES);
            segment.filterSize = (int) Math.max(64, Math.min(1L << 29, 12L * segment.receiptCount));
            BatchKey previous = null;
            for (int i = 0; i < segment.receiptCount; i++) {
                in.readFully(scratch, 0, RECEIPT_BYTES);
                Receipt item = decode(ByteBuffer.wrap(scratch, 0, RECEIPT_BYTES));
                BatchKey key = item.key();
                if ((previous != null && key.compareTo(previous) <= 0) || key.sequence() < -2
                        || item.seen().epoch() <= 0 || item.seen().epoch() > epoch)
                    throw new IOException("日志段回执乱序或版本越界");
                if (i % PAGE == 0) segment.firstKeys.add(key);
                if (key.sequence() >= 0) segment.batches++;
                int hash = key.hashCode();
                segment.filter.set(segment.filterIndex(hash));
                segment.filter.set(segment.filterIndex(Integer.rotateLeft(hash, 13)));
                previous = key;
            }
            if (in.read() != -1 || !Sha256.toHex(digest.digest()).equals(description.digest()))
                throw new IOException("封存日志段校验失败 " + description.id());
        }
        return segment;
    }

    /**
     * 热段只保留最近一次写入。相邻段合并时按文件顺序取未被后段覆盖的坐标，
     * 每次仅读一格。历史批次号不能因区块被覆盖而丢弃，否则客户端重放会覆盖新值。
     */
    static Description write(Path directory, UUID id, List<ChunkJournalSegment> sources,
                             Map<ChunkKey, Entry> hot, Map<BatchKey, SeenBatch> receipts) throws IOException {
        var digest = Sha256.newDigest();
        Path path = new Description(id, 0, "").file(directory);
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             var out = new DataOutputStream(new BufferedOutputStream(
                     new DigestOutputStream(Channels.newOutputStream(channel), digest), BUFFER))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            for (int i = 0; i < sources.size(); ++i) {
                var segment = sources.get(i);
                // 防止运行中发生位损坏后重新签入新段。校验失败仍以原清单为准。
                if (!segment.description.digest().equals(Sha256.hexOfFile(segment.path)))
                    throw new IOException("待合并段已发生变化");
                try (var file = open(segment.path)) {
                    for (var item : segment.index.entrySet()) {
                        ChunkKey key = item.getKey();
                        if (hot.containsKey(key) || overridden(sources, i + 1, key)) continue;
                        writeEntry(out, read(file, key, item.getValue()));
                    }
                }
            }
            for (Entry entry : hot.values()) writeEntry(out, entry);
            out.writeInt(0);
            writeReceipts(out, sources, receipts);
            out.flush();
            channel.force(true);
            return new Description(id, channel.size(), Sha256.toHex(digest.digest()));
        }
    }

    private static boolean overridden(List<ChunkJournalSegment> sources, int from, ChunkKey key) {
        for (int i = from; i < sources.size(); ++i) if (sources.get(i).contains(key)) return true;
        return false;
    }

    private static void writeEntry(DataOutputStream out, Entry entry) throws IOException {
        byte[] name = entry.key().dimension().getBytes(StandardCharsets.UTF_8);
        out.writeInt(name.length);
        out.write(name);
        out.writeInt(entry.key().x());
        out.writeInt(entry.key().z());
        out.writeLong(entry.ownerId().getMostSignificantBits());
        out.writeLong(entry.ownerId().getLeastSignificantBits());
        out.writeLong(entry.version());
        out.writeLong(entry.durableEpoch());
        byte[] bytes = entry.payload();
        out.writeInt(bytes.length);
        out.write(HEX.parseHex(entry.sha256()));
        out.write(bytes);
    }

    /** 已有段使用有序游标归并，每段只保留一条待写回执，不把历史回执全部读回堆。 */
    private static void writeReceipts(DataOutputStream out, List<ChunkJournalSegment> sources,
                                      Map<BatchKey, SeenBatch> receipts) throws IOException {
        List<FileChannel> inputs = new ArrayList<>();
        try {
            var queue = new PriorityQueue<Cursor>((a, b) -> a.item.key().compareTo(b.item.key()));
            for (var source : sources) {
                if (source.receiptCount == 0) continue;
                FileChannel file = open(source.path);
                inputs.add(file);
                file.position(source.receiptsAt);
                queue.add(new Cursor(new DataInputStream(new BufferedInputStream(Channels.newInputStream(file), BUFFER))));
            }
            if (!receipts.isEmpty()) queue.add(new Cursor(new TreeMap<>(receipts).entrySet().iterator()));
            BatchKey previous = null;
            while (!queue.isEmpty()) {
                Cursor cursor = queue.remove();
                Receipt item = cursor.item;
                if (item.key().equals(previous)) throw new IOException("重复的耐久回执");
                out.write(encode(item));
                previous = item.key();
                if (cursor.next()) queue.add(cursor);
            }
        } finally {
            for (var input : inputs) input.close();
        }
    }

    private static final class Cursor {
        private DataInputStream file;
        private Iterator<Map.Entry<BatchKey, SeenBatch>> memory;
        private Receipt item;
        Cursor(DataInputStream in) throws IOException {
            file = in;
            if (!next()) throw new EOFException();
        }
        Cursor(Iterator<Map.Entry<BatchKey, SeenBatch>> entries) throws IOException {
            memory = entries;
            if (!next()) throw new EOFException();
        }
        boolean next() throws IOException {
            if (file != null) {
                byte[] data = file.readNBytes(RECEIPT_BYTES);
                if (data.length == 0) return false;
                if (data.length != RECEIPT_BYTES) throw new EOFException();
                item = decode(ByteBuffer.wrap(data));
            } else {
                if (!memory.hasNext()) return false;
                var entry = memory.next();
                item = new Receipt(entry.getKey(), entry.getValue());
            }
            return true;
        }
    }

    private static byte[] encode(Receipt item) {
        BatchKey key = item.key();
        SeenBatch seen = item.seen();
        return ByteBuffer.allocate(RECEIPT_BYTES)
                .putLong(key.ownerId().getMostSignificantBits()).putLong(key.ownerId().getLeastSignificantBits())
                .putLong(key.batchId().getMostSignificantBits()).putLong(key.batchId().getLeastSignificantBits())
                .putInt(key.sequence()).putLong(seen.epoch()).put(HEX.parseHex(seen.sha256()))
                .putInt(seen.deltaCount()).putLong(seen.bytes()).array();
    }

    private static Receipt decode(ByteBuffer buf) {
        BatchKey key = new BatchKey(uuid(buf), uuid(buf), buf.getInt());
        long epoch = buf.getLong();
        byte[] sha = new byte[32];
        buf.get(sha);
        return new Receipt(key, new SeenBatch(epoch, HEX.formatHex(sha), buf.getInt(), buf.getLong()));
    }

    private static UUID uuid(ByteBuffer buf) { return new UUID(buf.getLong(), buf.getLong()); }

    private static FileChannel open(Path file) throws IOException {
        return FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    private static ByteBuffer readAt(FileChannel file, long offset, int size) throws IOException {
        ByteBuffer result = ByteBuffer.allocate(size);
        while (result.hasRemaining()) {
            if (file.read(result, offset + result.position()) <= 0) throw new EOFException("日志段已截断");
        }
        return result.flip();
    }
}
