package imsng.player_to_player.registry;

import com.google.gson.JsonObject;
import net.minecraft.resources.ResourceLocation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 区块的全局唯一键：维度 + 区块坐标。
 * <p>
 * 规范强调"注意不同维度都有区块"，因此维度标识（如 {@code minecraft:overworld}、
 * {@code minecraft:the_nether}）是键的一部分；跨维度（传送门）加载天然可表达。
 *
 * @param dimension 维度标识字符串（ResourceKey 的 location 全名）
 * @param x         区块 X 坐标（方块坐标 >> 4）
 * @param z         区块 Z 坐标
 */
public record ChunkKey(String dimension, int x, int z) {
    /** 世界日志与增量批次对维度名称使用同一 UTF-8 字节上限。 */
    public static final int MAX_DIMENSION_BYTES = 256;

    /** 先剔除显然过长的字符串，避免为无效请求分配大块编码缓冲区。 */
    public boolean hasEncodableDimension() {
        return dimension != null && !dimension.isBlank() && dimension.length() <= MAX_DIMENSION_BYTES
                && dimension.getBytes(StandardCharsets.UTF_8).length <= MAX_DIMENSION_BYTES;
    }

    /** 申请、探测、读写和释放必须使用同一套解析规则。非法帧交由各处理器按原协议拒绝。 */
    public static ChunkKey fromControlJson(JsonObject json) {
        try {
            return new ChunkKey(readDimension(json), readCoordinate(json, "x"), readCoordinate(json, "z"));
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** 原版会给简写补上 minecraft 命名空间，登记时若保留简写，同一存档就会有两把占用键。 */
    static String readDimension(JsonObject json) {
        var value = json.get("dimension");
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("缺少维度标识");
        }
        String dimension = value.getAsString();
        // 原版资源标识只允许 ASCII 字符，合法标识的字符数也就是其 UTF-8 字节数。
        var location = dimension.length() <= MAX_DIMENSION_BYTES ? ResourceLocation.tryParse(dimension) : null;
        if (location == null || dimension.endsWith(":") || !dimension.equals(location.toString())) {
            throw new IllegalArgumentException("维度标识必须包含有效的命名空间和路径");
        }
        return dimension;
    }

    /** 不能用 getAsInt 截掉小数或高位，否则错误的坐标会命中另一格已有的授权、回执或退出清单。 */
    static int readCoordinate(JsonObject json, String name) {
        var value = json.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("缺少区块整数坐标 " + name);
        }
        try {
            return value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("区块坐标超出整数范围 " + name, invalid);
        }
    }

    /**
     * 东西南北四个直接相邻区块（规范定义的"周围四个区块"，即申请时的缓冲检查范围；
     * 不含对角）。
     */
    public List<ChunkKey> neighbors4() {
        // 极值处只返回仍能表示的邻居，避免把整数两端当成相邻区块而触发错误合并。
        var neighbors = new ArrayList<ChunkKey>(4);
        if (x < Integer.MAX_VALUE) neighbors.add(new ChunkKey(dimension, x + 1, z)); // 东
        if (x > Integer.MIN_VALUE) neighbors.add(new ChunkKey(dimension, x - 1, z)); // 西
        if (z > Integer.MIN_VALUE) neighbors.add(new ChunkKey(dimension, x, z - 1)); // 北
        if (z < Integer.MAX_VALUE) neighbors.add(new ChunkKey(dimension, x, z + 1)); // 南
        return List.copyOf(neighbors);
    }

    /** 序列化为 "维度;x;z" 形式（注册表持久化与网络传输用）。 */
    public String asString() {
        return dimension + ";" + x + ";" + z;
    }

    /** 从 {@link #asString()} 的输出解析；格式非法抛 IllegalArgumentException。 */
    public static ChunkKey parse(String text) {
        int last = text.lastIndexOf(';');
        int mid = text.lastIndexOf(';', last - 1);
        if (mid <= 0 || last <= mid) {
            throw new IllegalArgumentException("非法 ChunkKey: " + text);
        }
        return new ChunkKey(
                text.substring(0, mid),
                Integer.parseInt(text.substring(mid + 1, last)),
                Integer.parseInt(text.substring(last + 1)));
    }
}
