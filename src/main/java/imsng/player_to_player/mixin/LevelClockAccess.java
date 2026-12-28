package imsng.player_to_player.mixin;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.redstone.NeighborUpdater;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/** 只在中心授权的区块安装时恢复原版演算次序，不修改昼夜时间或游戏时间。 */
@Mixin(Level.class)
public interface LevelClockAccess {
    @Accessor("neighborUpdater")
    NeighborUpdater player_to_player$neighborUpdater();

    @Accessor("subTickCount")
    long player_to_player$order();

    @Accessor("subTickCount")
    void player_to_player$order(long value);

    @Accessor("blockEntityTickers")
    List<TickingBlockEntity> player_to_player$tickers();

    @Accessor("pendingBlockEntityTickers")
    List<TickingBlockEntity> player_to_player$pendingTickers();
}
