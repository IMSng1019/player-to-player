package imsng.player_to_player.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 原版 Toggle 不公开坐标与时间。读取时不触发方块更新，也不调用原版的计数逻辑。 */
@Mixin(RedstoneTorchBlock.Toggle.class)
public interface TorchToggleAccess {
    @Accessor("pos")
    BlockPos player_to_player$position();

    @Accessor("when")
    long player_to_player$when();
}
