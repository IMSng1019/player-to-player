package imsng.player_to_player.mixin;

import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 只在连续登录的玩家交接时读取上一次伤害量，供原版短时间内重复受击的差额判定使用。 */
@Mixin(LivingEntity.class)
public interface LivingDamageAccess {
    @Accessor("lastHurt") float player_to_player$lastHurt();
    @Accessor("lastHurt") void player_to_player$setLastHurt(float value);
}
