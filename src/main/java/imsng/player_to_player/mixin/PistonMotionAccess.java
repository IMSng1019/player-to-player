package imsng.player_to_player.mixin;

import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 原版 NBT 的 progress 取自 progressO，load 会把两个字段同时重置为旧值。
 * 在线交接只补回当前进度和短脉冲判定用的时间，不触碰原版加载的 progressO。
 */
@Mixin(PistonMovingBlockEntity.class)
public interface PistonMotionAccess {
    @Accessor("progress")
    void player_to_player$progress(float value);

    @Accessor("lastTicked")
    void player_to_player$lastTicked(long value);
}
