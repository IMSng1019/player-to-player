package imsng.player_to_player.mixin;

import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.Map;

/** 直立和壁挂红石火把共用这一张弱键表。仅读写当前维度、当前交权区块的记录。 */
@Mixin(RedstoneTorchBlock.class)
public interface RedstoneTorchAccess {
    @Accessor("RECENT_TOGGLES")
    static Map<BlockGetter, List<RedstoneTorchBlock.Toggle>> player_to_player$toggles() {
        throw new AssertionError();
    }
}
