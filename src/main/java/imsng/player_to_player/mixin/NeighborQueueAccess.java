package imsng.player_to_player.mixin;

import net.minecraft.world.level.redstone.CollectingNeighborUpdater;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 原版 count 在最外层 addAndRun 之前递增，在 runUpdates 的 finally 中归零。
 * 只在有待确认的交权请求时检查它，不改更新上限、栈或下一层的插入顺序。
 */
@Mixin(CollectingNeighborUpdater.class)
public interface NeighborQueueAccess {
    @Accessor("count")
    int player_to_player$updateCount();
}
