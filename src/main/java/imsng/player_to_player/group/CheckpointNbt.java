package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.util.Arrays;
import java.util.TreeMap;

/**
 * 合并候选和备用副本的稳定编码。原版复合标签的映射在复制、反序列化后
 * 可能以不同顺序遍历，导致相同世界状态得到不同的压缩字节。对所有复合节点按键名
 * 固定输出顺序，列表和数组的顺序保持不动。沿用原版 NBT 类型和写入器。
 */
public final class CheckpointNbt {
    private CheckpointNbt() { }

    /** 额外比对的内存预算。超过上限的列仍可按原始压缩字节匹配，不扩大普通读取上限。 */
    public static final long REPLICA_NBT_LIMIT = 4L << 20;

    /**
     * 只用于已脱离世界、移交编码线程后不再修改的一份快照。大小从对象本身取得，
     * 不接受网络声明值，也不跨刻缓存。普通调用方仍需对每次输入独立测量。
     */
    static final class Measured {
        private final CompoundTag tag;
        private final int bytes;

        Measured(CompoundTag tag) {
            this.tag = tag;
            this.bytes = tag.sizeInBytes();
            if (bytes < 0) throw new IllegalArgumentException("区块大小计数溢出");
        }

        int bytes() { return bytes; }
        CompoundTag tag() { return tag; }
        String base(ChunkKey key) { return replicaBase(key, tag, bytes); }
    }

    /**
     * 预取和最终保存之间，原版通常只推进根节点的保存时刻和居住时间。
     * 仅对两者均为长整型且坐标正确的完整列计算其余内容的 SHA-256。深层同名字段、
     * 计划刻、实体、附加列和第三方数据全部参与比对。排序使用独立结构，不修改来源。
     * 直接将有序 NBT 写入摘要流，中心无需再次压缩整列，也不保留第二份未压缩载荷。
     */
    public static String replicaBase(ChunkKey key, CompoundTag tag) {
        return tag == null ? null : replicaBase(key, tag, tag.sizeInBytes());
    }

    private static String replicaBase(ChunkKey key, CompoundTag tag, int bytes) {
        if (bytes < 0 || bytes > REPLICA_NBT_LIMIT || !tag.contains("xPos", Tag.TAG_INT) || !tag.contains("zPos", Tag.TAG_INT)
                || tag.getInt("xPos") != key.x() || tag.getInt("zPos") != key.z()
                || !tag.contains("LastUpdate", Tag.TAG_LONG) || !tag.contains("InhabitedTime", Tag.TAG_LONG)
                || !tag.contains(ChunkState.KEY, Tag.TAG_COMPOUND)) return null;
        var hash = Sha256.newDigest();
        try (var output = new DataOutputStream(new BufferedOutputStream(
                new DigestOutputStream(OutputStream.nullOutputStream(), hash)))) {
            NbtIo.write(new OrderedRoot(tag, true), output);
        } catch (IOException | RuntimeException invalid) {
            // 可选优化不能让本可读取的权威列变为读取失败。
            return null;
        }
        return Sha256.toHex(hash.digest());
    }

    /** 完整时间帧必须包含两个时钟。原版负责根标签、字符串兼容处理和 gzip 封装。 */
    public static byte[] compress(CompoundTag tag) throws IOException {
        return compress(tag, false);
    }

    /**
     * 预同步时只拆分真正的根时钟。没有长整数 LastUpdate 就整列保留，避免把模组自定义
     * 同名字段或旧档的其他类型值当成可单独校正的时间。与完整检查点共用同一有序写入器。
     */
    static byte[] compressContent(CompoundTag tag) throws IOException {
        return compress(tag, tag.contains("LastUpdate", Tag.TAG_LONG));
    }

    private static byte[] compress(CompoundTag tag, boolean skipClocks) throws IOException {
        var bytes = new ByteArrayOutputStream(4096);
        NbtIo.writeCompressed(new OrderedRoot(tag, skipClocks), bytes);
        return bytes.toByteArray();
    }

    /**
     * 只在一次 NbtIo 写入内使用。排序时每层最多暂存该层的键，避免为每个区段、
     * 调色板和实体再建一棵 TreeMap 与 ListTag 对象树。不给调用方返回可修改的视图。
     * 根节点仍经原版 writeUnnamedTagWithFallback，保持其对超长字符串的处理。
     */
    private static final class OrderedRoot extends CompoundTag {
        private final CompoundTag source;
        private final boolean skipClocks;

        OrderedRoot(CompoundTag source, boolean skipClocks) {
            super(java.util.Map.of());
            this.source = source;
            this.skipClocks = skipClocks;
        }

        @Override public void write(DataOutput output) throws IOException {
            writeCompound(source, output, skipClocks);
        }
    }

    private static void writeCompound(CompoundTag tag, DataOutput out, boolean skipClocks) throws IOException {
        var fields = tag.getAllKeys();
        if (fields.size() <= 1) {
            for (String name : fields) writeField(tag, name, out, skipClocks);
        } else {
            String[] names = fields.toArray(new String[fields.size()]);
            Arrays.sort(names);
            for (String name : names) writeField(tag, name, out, skipClocks);
        }
        out.writeByte(Tag.TAG_END);
    }

    private static void writeField(CompoundTag tag, String name, DataOutput out, boolean skipClocks) throws IOException {
        if (skipClocks && ("LastUpdate".equals(name) || "InhabitedTime".equals(name))
                && tag.contains(name, Tag.TAG_LONG)) return;
        Tag item = tag.get(name);
        out.writeByte(item.getId());
        if (item.getId() == Tag.TAG_END) return;
        out.writeUTF(name);
        writeValue(item, out);
    }

    private static void writeValue(Tag value, DataOutput out) throws IOException {
        if (value instanceof CompoundTag compound) {
            // 深层同名字段属于实际状态，不允许省略。
            writeCompound(compound, out, false);
        } else if (value instanceof ListTag list) {
            // 与原版 ListTag.write 相同，从首项取类型，空列表写 END。不要修改来源的 type。
            byte type = list.isEmpty() ? Tag.TAG_END : list.get(0).getId();
            out.writeByte(type);
            out.writeInt(list.size());
            for (Tag element : list) {
                if (type == Tag.TAG_END || type != element.getId()) throw new IOException("非法 NBT 列表元素类型");
                writeValue(element, out);
            }
        } else {
            // 标量、字符串和三类数组原样交给各自的原版写入器。
            value.write(out);
        }
    }

    private static final class OrderedCompound extends CompoundTag {
        OrderedCompound() { super(new TreeMap<>()); }
    }

    public static CompoundTag ordered(CompoundTag tag) {
        var result = new OrderedCompound();
        for (String key : tag.getAllKeys()) result.put(key, orderedValue(tag.get(key)));
        return result;
    }

    private static Tag orderedValue(Tag value) {
        if (value instanceof CompoundTag nested) return ordered(nested);
        if (value instanceof ListTag items) {
            ListTag result = new ListTag();
            for (Tag item : items) result.add(orderedValue(item));
            return result;
        }
        // 已脱离游戏线程的只读标量和数组，编码过程不修改它们。
        return value;
    }
}
