package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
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
     * 预取和最终保存之间，原版通常只推进根节点的保存时刻和居住时间。
     * 仅对两者均为长整型且坐标正确的完整列计算其余内容的 SHA-256。深层同名字段、
     * 计划刻、实体、附加列和第三方数据全部参与比对。排序使用独立结构，不修改来源。
     * 直接将有序 NBT 写入摘要流，中心无需再次压缩整列，也不保留第二份未压缩载荷。
     */
    public static String replicaBase(ChunkKey key, CompoundTag tag) {
        if (tag == null || !tag.contains("xPos", Tag.TAG_INT) || !tag.contains("zPos", Tag.TAG_INT)
                || tag.getInt("xPos") != key.x() || tag.getInt("zPos") != key.z()
                || !tag.contains("LastUpdate", Tag.TAG_LONG) || !tag.contains("InhabitedTime", Tag.TAG_LONG)
                || !tag.contains(ChunkState.KEY, Tag.TAG_COMPOUND) || tag.sizeInBytes() > REPLICA_NBT_LIMIT) return null;
        CompoundTag base = ordered(tag);
        base.remove("LastUpdate");
        base.remove("InhabitedTime");
        var hash = Sha256.newDigest();
        try (var output = new DataOutputStream(new BufferedOutputStream(
                new DigestOutputStream(OutputStream.nullOutputStream(), hash)))) {
            NbtIo.write(base, output);
        } catch (IOException | RuntimeException invalid) {
            // 可选优化不能让本可读取的权威列变为读取失败。
            return null;
        }
        return Sha256.toHex(hash.digest());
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
