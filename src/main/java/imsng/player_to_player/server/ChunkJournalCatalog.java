package imsng.player_to_player.server;

import imsng.player_to_player.util.Sha256;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * chunks.wal 的可选段目录，后面仍是已有的逐帧 WAL。整个目录与新增尾部在同卷
 * 原子替换，磁盘上只有一个提交点。旧文件不需要预先迁移，旧程序把新魔数识别为
 * 超过单帧上限的长度并拒绝打开，避免把已封存记录误当空世界。
 */
record ChunkJournalCatalog(List<ChunkJournalSegment> segments, long epoch, int headerBytes) {
    private static final int MAGIC = 0x50544347; // PTCG
    private static final int VERSION = 1;
    private static final int HEADER_SIZE = 4 + 4 + 4 + 8;
    private static final int DESCRIPTOR_SIZE = 16 + 8 + 32;
    private static final int MAX_SEGMENTS = 32;
    private static final HexFormat HEX = HexFormat.of();
    static final ChunkJournalCatalog EMPTY = new ChunkJournalCatalog(List.of(), 0, 0);

    /** 还存在段文件或待发布清单时，不允许把无法识别的原文件当成全新世界。 */
    static boolean hasCompactionFiles(Path wal) throws IOException {
        if (!Files.notExists(wal.resolveSibling("chunks.wal.next"), LinkOption.NOFOLLOW_LINKS)) return true;
        try (var files = Files.newDirectoryStream(wal.getParent(), "chunks-*.segment")) {
            return files.iterator().hasNext();
        }
    }

    static ChunkJournalCatalog recover(Path wal) throws IOException {
        if (Files.isSymbolicLink(wal)) throw new IOException("拒绝打开链接日志");
        if (Files.notExists(wal) || Files.size(wal) < 4) {
            // 没有清单就无法判明段文件属于哪个已提交版本，更不能当作全新世界。
            if (hasCompactionFiles(wal)) throw new IOException("缺少区块日志段目录，不允许跳过已有数据");
            return EMPTY;
        }
        try (var file = FileChannel.open(wal, StandardOpenOption.READ)) {
            ByteBuffer prefix = ByteBuffer.allocate(HEADER_SIZE);
            prefix.limit(4);
            read(file, prefix);
            if (prefix.getInt(0) != MAGIC) return EMPTY;
            prefix.limit(HEADER_SIZE);
            read(file, prefix);
            int count = prefix.getInt(8);
            long epoch = prefix.getLong(12);
            if (prefix.getInt(4) != VERSION || count <= 0 || count > MAX_SEGMENTS || epoch <= 0)
                throw new IOException("日志段目录无效");
            ByteBuffer data = ByteBuffer.allocate(HEADER_SIZE + DESCRIPTOR_SIZE * count);
            data.put(prefix.array());
            read(file, data);
            ByteBuffer checksum = ByteBuffer.allocate(32);
            read(file, checksum);
            if (!Sha256.hex(data.array()).equals(HEX.formatHex(checksum.array())))
                throw new IOException("日志段目录摘要错误");
            data.position(HEADER_SIZE);
            List<ChunkJournalSegment> segments = new ArrayList<>();
            var ids = new HashSet<UUID>();
            for (int i = 0; i < count; i++) {
                UUID id = new UUID(data.getLong(), data.getLong());
                long size = data.getLong();
                byte[] sha = new byte[32];
                data.get(sha);
                if (!ids.add(id) || size < 12) throw new IOException("重复或无效的日志段");
                var description = new ChunkJournalSegment.Description(id, size, HEX.formatHex(sha));
                segments.add(ChunkJournalSegment.load(wal.getParent(), description, epoch));
            }
            return new ChunkJournalCatalog(List.copyOf(segments), epoch, data.capacity() + 32);
        }
    }

    /** 只归并相邻且规模相近的段。新一小批写入不会每次都复制整个旧世界。 */
    int firstToMerge(long incoming) {
        int first = segments.size();
        while (first > 0) {
            long previous = segments.get(first - 1).description.bytes();
            if (first < MAX_SEGMENTS && previous > 2L * incoming) break;
            incoming = Math.addExact(incoming, previous);
            --first;
        }
        return first;
    }

    ChunkJournalCatalog appendSegment(ChunkJournalSegment segment, int first, long watermark) {
        List<ChunkJournalSegment> next = new ArrayList<>(segments.subList(0, first));
        next.add(segment);
        return new ChunkJournalCatalog(List.copyOf(next), watermark,
                HEADER_SIZE + DESCRIPTOR_SIZE * next.size() + 32);
    }

    /** 先完整写入并强制刷盘新目录，旧 WAL 至少保留到尾部也刷盘成功。 */
    void prepare(Path next) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(headerBytes);
        data.putInt(MAGIC).putInt(VERSION).putInt(segments.size()).putLong(epoch);
        for (var segment : segments) {
            var item = segment.description;
            data.putLong(item.id().getMostSignificantBits()).putLong(item.id().getLeastSignificantBits());
            data.putLong(item.bytes()).put(HEX.parseHex(item.digest()));
        }
        var digest = Sha256.newDigest();
        digest.update(data.array(), 0, data.position());
        data.put(digest.digest()).flip();
        try (var file = FileChannel.open(next, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
            while (data.hasRemaining()) file.write(data);
            file.force(true);
        }
    }

    /** 只复制在日志锁内取得的完整长度，半条记录和随后可能回滚的在途写入不能进入新文件。 */
    static void copyTail(Path wal, Path next, long start, long end) throws IOException {
        if (end < start) throw new IOException("压缩期间源日志被截断");
        if (start == end) return;
        try (var input = FileChannel.open(wal, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             var output = FileChannel.open(next, StandardOpenOption.WRITE, StandardOpenOption.APPEND,
                     LinkOption.NOFOLLOW_LINKS)) {
            while (start < end) {
                long n = input.transferTo(start, end - start, output);
                if (n <= 0) throw new EOFException("无法完整复制 WAL 尾部");
                start += n;
            }
            output.force(true);
        }
    }

    /** 不支持同卷原子替换时保留旧日志，不能退回先删后写。 */
    static void publish(Path wal, Path next) throws IOException {
        Files.move(next, wal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Unix 还需刷新目录项。Windows 的 Java 文件通道不允许直接打开目录。 */
    static void syncDirectory(Path directory) throws IOException {
        if (java.io.File.separatorChar == '/') {
            try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        }
    }

    private static void read(FileChannel file, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) if (file.read(buffer) <= 0) throw new EOFException("日志段目录不完整");
    }
}
