package imsng.player_to_player.mixin;

import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 只在中心授权的区块安装时向前保留计划刻序号，不修改昼夜时间或游戏时间。 */
@Mixin(Level.class)
public interface LevelClockAccess {
    @Accessor("subTickCount")
    long player_to_player$order();

    @Accessor("subTickCount")
    void player_to_player$order(long value);
}
