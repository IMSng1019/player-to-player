package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

/**
 * 玩家状态 NBT 的统一编解码与边界校验。
 * <p>
 * 主客户端切换前收到的玩家数据来自物理服务器，但仍必须在写入本地存档前验证：
 * 无效维度或坐标会让原版集成服务器以默认位置创建玩家，正是本次实测中
 * 玩家落到 {@code (0, 0, 0)} 并黑屏的直接原因。
 */
public final class PlayerStateNbt {

    public static final String RESPAWN_REQUESTED = "player_to_player:respawn_requested";
    /** 仅用于存放玩家取出后尚未放回物品栏的菜单输入。旧档没有该字段。 */
    public static final String PENDING_ITEMS = "player_to_player:pending_items";
    public static final String END_RETURN = "player_to_player:end_return";

    /** 死亡画面和已点击重生必须区分。仅后者能在登录后自动执行原版重生。 */
    public enum Presence { IN_WORLD, DEAD, RESPAWNING, RETURNING_FROM_END }

    /**
     * Pos 始终保留原版真实坐标。玩家仍在线不代表实体仍在世界中，死亡动画结束、通关字幕
     * 期间原版会撤销玩家票。只允许身份完整且没有待恢复载具的明确状态脱离旧区块迁移。
     * 旧存档缺少 Health 时 getFloat 会返回 0，绝不能据此把存活玩家误判为死者。
     */
    public static Presence presence(CompoundTag tag) {
        if (!tag.hasUUID("UUID") || !tag.contains("Health", Tag.TAG_FLOAT) || tag.contains("RootVehicle"))
            return Presence.IN_WORLD;
        float health = tag.getFloat("Health");
        if (!Float.isFinite(health)) return Presence.IN_WORLD;
        if (health == 0 && !tag.contains(END_RETURN)) {
            return flag(tag, RESPAWN_REQUESTED) ? Presence.RESPAWNING : Presence.DEAD;
        }
        // seenCredits 是永久成就，单独使用会令所有再次进入末地的玩家被传回主世界。
        if (health > 0 && flag(tag, END_RETURN) && flag(tag, "seenCredits")
                && "minecraft:the_end".equals(tag.getString("Dimension"))) return Presence.RETURNING_FROM_END;
        return Presence.IN_WORLD;
    }

    private static boolean flag(CompoundTag tag, String key) {
        return tag.contains(key, Tag.TAG_BYTE) && tag.getByte(key) == 1;
    }

    /** 三端共用同一迁移条件。无落点需求也要完整验证身份和坐标，且不会凭玩家记录授予区块。 */
    public static Optional<ChunkKey> requiredAnchor(CompoundTag tag, UUID player) throws IOException {
        verifyIdentity(tag, player);
        ChunkKey location = anchor(tag);
        return presence(tag) == Presence.IN_WORLD ? Optional.of(location) : Optional.empty();
    }

    /** 玩家 NBT 解压上限；正常玩家数据通常只有数 KB。 */
    public static final long MAX_PLAYER_NBT_BYTES = 16L * 1024 * 1024;

    private PlayerStateNbt() {
    }

    /** 解压并验证物理服务器下发的玩家状态。 */
    public static CompoundTag decodeValidated(byte[] gzipNbt) throws IOException {
        if (gzipNbt == null || gzipNbt.length == 0) {
            throw new IOException("玩家 NBT 为空");
        }

        CompoundTag tag;
        try (ByteArrayInputStream input = new ByteArrayInputStream(gzipNbt)) {
            tag = NbtIo.readCompressed(input,
                    NbtAccounter.create(MAX_PLAYER_NBT_BYTES));
        } catch (IOException | RuntimeException e) {
            throw new IOException("玩家 NBT 解压或解析失败", e);
        }
        validate(tag);
        PlayerProgress.validate(tag);
        PlayerCooldowns.validate(tag);
        return tag;
    }

    /** 目标玩家确定时统一使用此入口。暂存和最终发布都必须检查，不能等到 WAL 已提交才拒绝。 */
    public static CompoundTag decodeForPlayer(byte[] gzipNbt, UUID player) throws IOException {
        var tag = decodeValidated(gzipNbt);
        verifyIdentity(tag, player);
        return tag;
    }

    /** 旧档可能未携带 UUID；有该字段时必须与目标玩家一致，且类型符合原版约定。 */
    public static void verifyIdentity(CompoundTag tag, UUID player) throws IOException {
        if (tag.contains("UUID") && (!tag.hasUUID("UUID") || !player.equals(tag.getUUID("UUID"))))
            throw new IOException("玩家存档 UUID 与目标身份不符: " + player);
    }

    /** 迁移双方统一按原版向下取整，避免负坐标的玩家出生到未交接的相邻区块。 */
    public static ChunkKey anchor(CompoundTag tag) throws IOException {
        validate(tag);
        ListTag pos = tag.getList("Pos", Tag.TAG_DOUBLE);
        return new ChunkKey(tag.getString("Dimension"),
                (int) Math.floor(pos.getDouble(0) / 16.0), (int) Math.floor(pos.getDouble(2) / 16.0));
    }

    /** 按原版玩家文件格式编码为 gzip NBT。 */
    public static byte[] encode(CompoundTag tag) throws IOException {
        if (tag == null) {
            throw new IOException("玩家 NBT 不能为空");
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream(16 * 1024);
        NbtIo.writeCompressed(tag, output);
        return output.toByteArray();
    }

    private static void validate(CompoundTag tag) throws IOException {
        if (tag == null) {
            throw new IOException("玩家 NBT 根标签缺失");
        }
        if (!tag.contains("Dimension", Tag.TAG_STRING)
                || tag.getString("Dimension").isBlank()) {
            throw new IOException("玩家 NBT 的 Dimension 不是有效字符串");
        }

        if (tag.contains(PENDING_ITEMS)) {
            // 中心未必装有计算服的全部物品，校验原版 1.20.4 结构，保留不认识的模组标签。
            if (!(tag.get(PENDING_ITEMS) instanceof ListTag items) || items.size() > 256
                    || !items.isEmpty() && items.getElementType() != Tag.TAG_COMPOUND)
                throw new IOException("待归还物品列表非法");
            for (int i = 0; i < items.size(); i++) {
                var stack = items.getCompound(i);
                String id = stack.getString("id");
                if (id.isBlank() || id.length() > 512 || !stack.contains("Count", Tag.TAG_BYTE)
                        || stack.getByte("Count") <= 0 || stack.contains("tag") && !stack.contains("tag", Tag.TAG_COMPOUND))
                    throw new IOException("待归还物品内容非法");
            }
        }
        Tag rawPos = tag.get("Pos");
        if (!(rawPos instanceof ListTag pos)
                || pos.getElementType() != Tag.TAG_DOUBLE
                || pos.size() != 3) {
            throw new IOException("玩家 NBT 的 Pos 必须包含三个 double 坐标");
        }
        for (int i = 0; i < 3; i++) {
            if (!Double.isFinite(pos.getDouble(i))) {
                throw new IOException("玩家 NBT 的 Pos 包含非有限坐标");
            }
        }
    }
}
