package imsng.player_to_player.group;

import imsng.player_to_player.mixin.LivingDamageAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;

/**
 * 原版 1.20.4 每次构造 ServerPlayer 都从 60 刻登录保护开始计时。玩家在同一次控制登录里
 * 更换计算服时，旧保护可能已经结束。新端尚未拿到地形时保留原版保护，恢复操作后才去掉
 * 重复获得的部分。客户端只能通知本人已落地，不能提交剩余时长或延长任何保护。
 */
final class PlayerProtection {
    private static final int LOGIN_TICKS = 60;
    private static final int HURT_TICKS = 20;
    private static final String SPAWN = "spawnProtection";
    private static final String HURT = "hurtImmunity";
    private static final String DAMAGE = "lastHurt";

    // 未收到本次权威名单和旧版没有记录均保留原版行为。零明确表示旧计时已经结束。
    private int inherited = -1;
    private boolean arrived;

    static boolean resumes(CompoundTag saved, UUID session) {
        return session != null && saved.hasUUID("session") && session.equals(saved.getUUID("session"))
                && saved.contains(SPAWN, Tag.TAG_INT);
    }

    static void validate(CompoundTag saved) {
        if (saved.contains(SPAWN) && (!saved.contains(SPAWN, Tag.TAG_INT)
                || saved.getInt(SPAWN) < 0 || saved.getInt(SPAWN) > LOGIN_TICKS))
            throw new IllegalArgumentException("登录保护时间无效");
        if (!saved.contains(HURT) && !saved.contains(DAMAGE)) return;
        if (!saved.contains(SPAWN) || !saved.contains(HURT, Tag.TAG_INT)
                || saved.getInt(HURT) < 1 || saved.getInt(HURT) > HURT_TICKS
                || !saved.contains(DAMAGE, Tag.TAG_FLOAT) || !validDamage(saved.getFloat(DAMAGE)))
            throw new IllegalArgumentException("受伤保护记录不完整");
    }

    private static boolean validDamage(float value) {
        return Float.isFinite(value) && value >= 0;
    }

    /** 只在与 NBT 同一控制登录的服务端线程中调用，死亡重生和重新进服不进入这里。 */
    void restore(ServerPlayer player, CompoundTag saved, UUID session) {
        if (!resumes(saved, session)) return;
        validate(saved);
        int current = ((PlayerCooldowns.Holder) player).player_to_player$spawnTicks();
        if (current <= 0 || current > LOGIN_TICKS) return;
        inherit(saved.getInt(SPAWN));
        // 原版受到下一击时用 lastHurt 计算差额。只恢复计数、不恢复数值会重复扣血。
        // 若新服已经记录了更晚的一次受击，绝不覆盖。名单迟到时扣除新服实际走过的玩家刻。
        int left = saved.getInt(HURT) - (LOGIN_TICKS - current);
        if (left > 0 && player.invulnerableTime == 0 && player instanceof LivingDamageAccess access) {
            access.player_to_player$setLastHurt(saved.getFloat(DAMAGE));
            player.invulnerableTime = left;
        }
        reconcile(player);
    }

    void save(ServerPlayer player, CompoundTag saved) {
        int current = ((PlayerCooldowns.Holder) player).player_to_player$spawnTicks();
        // 超出原版范围的计时可能由其他模组管理。不要截断后再当成原版状态传播。
        if (current > LOGIN_TICKS) return;
        saved.putInt(SPAWN, forSave(current));
        if (player.invulnerableTime <= 0 || player.invulnerableTime > HURT_TICKS
                || !(player instanceof LivingDamageAccess access)) return;
        float previous = access.player_to_player$lastHurt();
        if (validDamage(previous)) {
            saved.putInt(HURT, player.invulnerableTime);
            saved.putFloat(DAMAGE, previous);
        }
    }

    void reconcile(ServerPlayer player) {
        var access = (PlayerCooldowns.Holder) player;
        int current = access.player_to_player$spawnTicks();
        int left = apply(current);
        if (left < current) access.player_to_player$limitSpawnTicks(left);
    }

    void inherit(int remaining) { inherited = remaining; }
    void arrived() { arrived = true; }

    /** 尚未落地又发生交接时，只保存本轮真实剩余量，不能把临时加载保护接力传下去。 */
    int forSave(int current) {
        if (current <= 0) return 0;
        if (inherited < 0 || current > LOGIN_TICKS) return current;
        return Math.max(0, inherited - (LOGIN_TICKS - current));
    }

    /** 名单和游戏回执任意先后。两者齐备才消费一次，原版倒数到负数时不重新置零。 */
    int apply(int current) {
        if (!arrived || inherited < 0) return current;
        int left = current <= 0 ? current : forSave(current);
        inherited = -1;
        return left;
    }
}
