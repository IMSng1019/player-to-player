package imsng.player_to_player.group;

import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.UUID;

/**
 * 原版统计、进度各有一份独立的 UUID.json。计算服会在 ServerPlayer 构造阶段先读取它们，
 * 然后才加载 playerdata。因此先把两份原版数据随玩家帧提交，再在批准登录之前物化文件。
 * 完整的玩家 NBT 是恢复依据，不能从旧计算目录反向覆盖新主的权威记录。
 */
public final class PlayerProgress {
    public static final String KEY = "player_to_player:progress";
    public static final int MAX_BYTES = 2 << 20;
    // 此格式与仓库目标 1.20.4 同版。不能用旧版的进度解析器打开未来存档。
    private static final int DATA_VERSION = 3700;
    private static final byte[] EMPTY_STATS =
            ("{\"stats\":{},\"DataVersion\":" + DATA_VERSION + "}").getBytes(StandardCharsets.UTF_8);
    private static final byte[] EMPTY_ADVANCEMENTS =
            ("{\"DataVersion\":" + DATA_VERSION + "}").getBytes(StandardCharsets.UTF_8);

    private PlayerProgress() { }

    /** 在本机实际服务端线程读取，禁止从异步 IO 线程遍历进度表。 */
    public interface Advancements {
        byte[] player_to_player$advancements();
    }

    public interface Statistics {
        String player_to_player$statistics();
    }

    public static void capture(ServerPlayer player, CompoundTag tag) {
        byte[] stats = ((Statistics) player.getStats()).player_to_player$statistics()
                .getBytes(StandardCharsets.UTF_8);
        byte[] advancements = ((Advancements) player.getAdvancements()).player_to_player$advancements();
        if (stats.length > MAX_BYTES || advancements.length > MAX_BYTES)
            throw new IllegalStateException("玩家统计或进度超过单份 2 MiB 限制，拒绝截断");
        attach(tag, stats, advancements);
    }

    private static void attach(CompoundTag tag, byte[] stats, byte[] advancements) {
        var progress = new CompoundTag();
        progress.putInt("version", 1);
        progress.putByteArray("stats", stats);
        progress.putByteArray("advancements", advancements);
        tag.put(KEY, progress);
    }

    /** 仅从中心服当前世界读取旧格式。不存在也要声明空历史，防止误用新主硬盘上的旧副本。 */
    public static void importLegacy(Path world, UUID player, CompoundTag tag) throws IOException {
        PlayerStateNbt.verifyIdentity(tag, player);
        if (tag.contains(KEY)) {
            validate(tag);
            return;
        }
        byte[] stats = legacy(file(world, player, "stats"), EMPTY_STATS);
        byte[] advancements = legacy(file(world, player, "advancements"), EMPTY_ADVANCEMENTS);
        validateJson(stats, true);
        validateJson(advancements, false);
        attach(tag, stats, advancements);
    }

    private static byte[] legacy(Path path, byte[] empty) throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return empty.clone();
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES)
            throw new IOException("玩家进度文件异常或过大");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return in.readNBytes(MAX_BYTES + 1);
        }
    }

    static void validate(CompoundTag tag) throws IOException {
        if (!tag.contains(KEY)) return; // 可读旧档，不凭缺失字段删除已有文件。
        var data = tag.getCompound(KEY);
        if (!data.contains("version", Tag.TAG_INT) || data.getInt("version") != 1
                || !data.contains("stats", Tag.TAG_BYTE_ARRAY)
                || !data.contains("advancements", Tag.TAG_BYTE_ARRAY))
            throw new IOException("玩家进度缺少完整字段或版本不匹配");
        validateJson(data.getByteArray("stats"), true);
        validateJson(data.getByteArray("advancements"), false);
    }

    private static void validateJson(byte[] bytes, boolean stats) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw new IOException("玩家进度长度非法");
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes, text.getBytes(StandardCharsets.UTF_8)))
            throw new IOException("玩家进度不是有效 UTF-8");
        try {
            var object = JsonUtil.parseObject(text);
            if (object.has("DataVersion")) {
                int version = integer(object.get("DataVersion"));
                if (version < 0 || version > DATA_VERSION) throw new IOException("玩家进度数据版本不兼容");
            }
            if (stats) {
                // 早期统计格式没有 stats 根字段，交给原版 DataFixer 转换。
                if (!object.has("stats")) return;
                for (var group : object.getAsJsonObject("stats").entrySet())
                    for (var stat : group.getValue().getAsJsonObject().entrySet()) integer(stat.getValue());
            } else {
                for (var entry : object.entrySet()) {
                    if (entry.getKey().equals("DataVersion")) continue;
                    var progress = entry.getValue().getAsJsonObject();
                    if (progress.has("done") && !progress.getAsJsonPrimitive("done").isBoolean())
                        throw new IOException("进度完成标记无效");
                    if (progress.has("criteria")) for (var condition : progress.getAsJsonObject("criteria").entrySet()) {
                        if (!condition.getValue().getAsJsonPrimitive().isString())
                            throw new IOException("进度条件时间无效");
                    }
                }
            }
        } catch (RuntimeException invalid) {
            throw new IOException("玩家统计或进度 JSON 无效");
        }
    }

    private static int integer(com.google.gson.JsonElement number) {
        if (!number.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("需要整数");
        return Integer.parseInt(number.getAsString());
    }

    /**
     * 路径完全由本地世界、固定子目录及已授权的 UUID 生成。两个文件先全部校验，
     * 再逐文件原子替换。任何失败都不能把登录或交接标成成功，恢复时可重放同一份 NBT。
     */
    public static void install(Path world, UUID player, CompoundTag tag) throws IOException {
        if (!tag.contains(KEY)) return;
        PlayerStateNbt.verifyIdentity(tag, player);
        validate(tag);
        var stats = file(world, player, "stats");
        var advancements = file(world, player, "advancements");
        var data = tag.getCompound(KEY);
        replace(advancements, data.getByteArray("advancements"));
        replace(stats, data.getByteArray("stats"));
    }

    private static Path file(Path world, UUID player, String kind) throws IOException {
        if (world == null || player == null) throw new IOException("缺少玩家世界或身份");
        Path file = world.toAbsolutePath().normalize().resolve(kind).resolve(player + ".json");
        for (Path node = file; node != null; node = node.getParent()) ManagedPath.check(node);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("玩家进度路径不是普通文件");
        return file;
    }

    private static void replace(Path target, byte[] bytes) throws IOException {
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.size(target) == bytes.length
                && Arrays.equals(legacy(target, new byte[0]), bytes)) return;
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".p2p-progress-", ".tmp");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
