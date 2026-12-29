package imsng.player_to_player.group;

import imsng.player_to_player.mixin.ItemCooldownEntryAccess;
import imsng.player_to_player.mixin.ItemCooldownsAccess;
import imsng.player_to_player.netproto.CooldownProgressPacket;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemCooldowns;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 玩家正常退出时，原版不持久化 ItemCooldowns。但只换游戏隧道时仍是同一次在线游戏，
 * 不能通过切主端跳过盾牌、末影珍珠或模组物品的冷却。每份快照携带总长和剩余游戏刻，
 * 不按系统时间扣减停服、冻结和网络等待，也不把来源进程的绝对计数器带给下一台机器。
 */
public final class PlayerCooldowns {
    static final String KEY = "player_to_player:cooldowns";
    private static final int LIMIT = 4096;
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("player_to_player/cooldowns");

    public interface Holder {
        PlayerCooldowns player_to_player$cooldowns();
        int player_to_player$spawnTicks();
        void player_to_player$limitSpawnTicks(int maximum);
    }

    private final PlayerProtection protection = new PlayerProtection();
    private UUID session;
    private CompoundTag pending;
    private boolean sizeReported;

    /** 原版读取玩家 NBT 时还没有可发送游戏包的连接，只暂存，不在 load 回调里重放。 */
    public void load(CompoundTag player) {
        if (session == null) pending = player.contains(KEY, Tag.TAG_COMPOUND) ? player.getCompound(KEY).copy() : null;
    }

    /** 只有当次实际登录可以消费一次。成员移除或名字相同的另一条登录都没有继承旧状态的资格。 */
    public static void joined(ServerPlayer player) {
        var state = ((Holder) player).player_to_player$cooldowns();
        if (state.session != null || player.connection == null) return;
        state.session = LocalPermissions.playSession(player.getUUID());
        // 游戏连接和父进程的成员名单走两条通路，任何顺序都可能出现。没有确切编号时保留
        // 待恢复值，等名单应用到本次玩家实例再尝试。绑定后不再跟随同 UUID 的下一次登录。
        if (state.session == null) return;
        var saved = state.pending;
        state.pending = null;
        if (saved == null || !player.isAlive() || player.wonGame) return;
        state.protection.restore(player, saved, state.session);
        var live = player.getCooldowns();
        for (var entry : forSession(saved, state.session)) {
            var item = BuiltInRegistries.ITEM.getOptional(entry.item()).orElse(null);
            // 其它模组可能在更早的登录回调里主动设置了更长的限制，不能缩短它。
            if (item == null || !(live instanceof ItemCooldownsAccess access)) continue;
            int now = access.player_to_player$clock();
            if (access.player_to_player$cooldowns().get(item) instanceof ItemCooldownEntryAccess existing
                    && (long) existing.player_to_player$end() - now >= entry.remaining()) continue;
            if ((long) now + entry.remaining() > Integer.MAX_VALUE) continue;
            live.addCooldown(item, entry.remaining());
            if (entry.total() > entry.remaining() && restoreProgress(live, entry)) {
                try {
                    ServerPlayNetworking.send(player, entry);
                } catch (RuntimeException unavailable) {
                    // 补充频道只校正图标，不能因为一个显示包失败而阻止后续物品的到期时间恢复。
                    LOGGER.debug("冷却进度未送达，保留原版时长包", unavailable);
                }
            }
        }
    }

    /** 游戏隧道与成员表独立。回执先到也只做标记，由后到的一方完成一次核对。 */
    public static void terrainReady(ServerPlayer player) {
        if (player.connection == null || !player.isAlive() || player.wonGame) return;
        var state = ((Holder) player).player_to_player$cooldowns();
        state.protection.arrived();
        state.protection.reconcile(player);
    }

    /** 附加信息绝不创建新冷却，也不改变到期时间。校正时必须仍然是同一长度的原版新条目。 */
    public static boolean restoreProgress(ItemCooldowns live, CooldownProgressPacket entry) {
        var item = BuiltInRegistries.ITEM.getOptional(entry.item()).orElse(null);
        if (item == null || !(live instanceof ItemCooldownsAccess access)
                || !(access.player_to_player$cooldowns().get(item) instanceof ItemCooldownEntryAccess value)) return false;
        int start = value.player_to_player$start(), end = value.player_to_player$end();
        if ((long) end - start != entry.remaining() || end < 0 || end <= access.player_to_player$clock()) return false;
        value.player_to_player$setStart(end - entry.total());
        return true;
    }

    public void save(ServerPlayer player, CompoundTag destination) {
        if (session == null || !player.isAlive() || player.wonGame) return;
        var data = new CompoundTag();
        protection.save(player, data);
        var items = new CompoundTag();
        if (player.getCooldowns() instanceof ItemCooldownsAccess access) saveItems(access, items);
        // 即使没有冷却中的物品，也要记住原先的登录保护已经到期。
        if (items.isEmpty() && data.isEmpty()) return;
        data.putInt("version", 1);
        data.putUUID("session", session);
        data.put("items", items);
        destination.put(KEY, data);
    }

    private void saveItems(ItemCooldownsAccess access, CompoundTag items) {
        var active = access.player_to_player$cooldowns();
        if (active.isEmpty()) return;
        if (active.size() > LIMIT) {
            // 对整包物品同时设冷却的模组，宁可沿用原版重登行为，也不能让附加功能阻断背包存盘。
            if (!sizeReported) LOGGER.warn("活跃物品冷却超过 {} 条，本次不保存物品冷却表", LIMIT);
            sizeReported = true;
            return;
        }
        int now = access.player_to_player$clock();
        active.forEach((item, value) -> {
            if (!(value instanceof ItemCooldownEntryAccess raw)) return;
            long remaining = (long) raw.player_to_player$end() - now;
            long total = (long) raw.player_to_player$end() - raw.player_to_player$start();
            if (remaining <= 0 || total < remaining || total > Integer.MAX_VALUE) return;
            var id = BuiltInRegistries.ITEM.getKey(item);
            if (id != null && id.toString().length() <= 512)
                items.putIntArray(id.toString(), new int[]{(int) total, (int) remaining});
        });
    }

    static List<CooldownProgressPacket> forSession(CompoundTag saved, UUID current) {
        if (current == null || !saved.hasUUID("session") || !current.equals(saved.getUUID("session"))) return List.of();
        return decode(saved);
    }

    static void validate(CompoundTag player) throws IOException {
        if (!player.contains(KEY)) return;
        try {
            decode(player.getCompound(KEY));
        } catch (RuntimeException invalid) {
            throw new IOException("玩家在线冷却记录无效", invalid);
        }
    }

    private static List<CooldownProgressPacket> decode(CompoundTag saved) {
        if (!saved.hasUUID("session") || !saved.contains("version", Tag.TAG_INT) || saved.getInt("version") != 1
                || !saved.contains("items", Tag.TAG_COMPOUND)) throw new IllegalArgumentException("冷却记录格式错误");
        PlayerProtection.validate(saved);
        var items = saved.getCompound("items");
        if (items.size() > LIMIT) throw new IllegalArgumentException("活跃物品冷却过多");
        var result = new ArrayList<CooldownProgressPacket>(items.size());
        for (String name : items.getAllKeys()) {
            var id = ResourceLocation.tryParse(name);
            int[] span = items.getIntArray(name);
            if (id == null || name.length() > 512 || !name.equals(id.toString()) || span.length != 2)
                throw new IllegalArgumentException("冷却条目不完整");
            result.add(new CooldownProgressPacket(id, span[0], span[1]));
        }
        return result;
    }
}
