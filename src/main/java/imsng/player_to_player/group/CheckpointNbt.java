package imsng.player_to_player.group;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

import java.util.TreeMap;

/**
 * 只在协商过提前暂存的迁移流中使用。原版复合标签的映射在复制、反序列化后
 * 可能以不同顺序遍历，导致相同世界状态得到不同的压缩字节。对所有复合节点按键名
 * 固定输出顺序，列表和数组的顺序保持不动。沿用原版 NBT 类型和写入器。
 */
public final class CheckpointNbt {
    private CheckpointNbt() { }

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
