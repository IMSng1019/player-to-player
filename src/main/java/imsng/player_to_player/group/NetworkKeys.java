package imsng.player_to_player.group;

import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.Tag;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

/** 设备标识的规范化。只处理显式选择的标量，不能把物品栏或整个方块实体误发给其他组。 */
final class NetworkKeys {
    private NetworkKeys() { }

    /** 在读取规则时拆好路径。相同网络可以由不同方块实体的不同路径生成。 */
    static final class Selector {
        private final String family;
        private final List<String[]> paths;

        Selector(String family, List<String> paths) {
            this.family = family;
            this.paths = paths.stream().map(path -> path.split("\\.")).toList();
        }

        String extract(CompoundTag root) {
            var fields = new Tag[paths.size()];
            for (int i = 0; i < fields.length; i++) {
                Tag value = root;
                for (String field : paths.get(i)) {
                    if (!(value instanceof CompoundTag compound))
                        throw new IllegalArgumentException("网络键中间路径不是复合标签");
                    value = compound.get(field);
                    if (value == null) return null; // 尚未设置频道的设备没有公共默认频道
                }
                fields[i] = value;
            }
            return digest(family, fields);
        }
    }

    /**
     * 固定域、族名、元数、类型及长度共同参与摘要，不拼接带分隔符的显示字符串。
     * 不同宽度的整数统一为有符号 long，字符串和 UUID 保持独立类型。摘要仅用于比较，
     * 低熵频道仍可能被猜出，不能把这里当作秘密存储、认证或物品操作授权。
     */
    static String digest(String family, Tag... fields) {
        if (family.length() > 160 || fields.length < 1 || fields.length > 4)
            throw new IllegalArgumentException("网络键需要一至四个字段且族名最长 160 个字符");
        var bytes = new ByteArrayOutputStream(96);
        try (var output = new DataOutputStream(bytes)) {
            output.writeUTF("p2p:simulation-network/1");
            output.writeUTF(family);
            output.writeByte(fields.length);
            for (var field : fields) {
                switch (field.getId()) {
                    case Tag.TAG_STRING -> {
                        String text = field.getAsString();
                        if (text.length() > 256) throw new IllegalArgumentException("网络键文本超过 256 个字符");
                        if (text.isBlank()) return null;
                        output.writeByte(Tag.TAG_STRING);
                        output.writeUTF(text);
                    }
                    case Tag.TAG_BYTE, Tag.TAG_SHORT, Tag.TAG_INT, Tag.TAG_LONG -> {
                        output.writeByte(Tag.TAG_LONG);
                        output.writeLong(((NumericTag) field).getAsLong());
                    }
                    case Tag.TAG_INT_ARRAY -> {
                        var value = (IntArrayTag) field;
                        if (value.size() != 4) throw new IllegalArgumentException("网络键 UUID 必须是四个整数");
                        output.writeByte(Tag.TAG_INT_ARRAY);
                        int nonzero = 0;
                        for (int part : value.getAsIntArray()) {
                            nonzero |= part;
                            output.writeInt(part);
                        }
                        if (nonzero == 0) return null;
                    }
                    default -> throw new IllegalArgumentException("网络键只接受文本、整数或 UUID");
                }
            }
        } catch (IOException impossible) {
            throw new IllegalStateException("内存中编码网络键失败", impossible);
        }
        return Sha256.hex(bytes.toByteArray());
    }
}
