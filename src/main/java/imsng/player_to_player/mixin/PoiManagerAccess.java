package imsng.player_to_player.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 同坐标易主后必须重新判断兴趣点是否与方块一致。 */
@Mixin(PoiManager.class)
public interface PoiManagerAccess {
    @Accessor("loadedChunks")
    LongSet player_to_player$validated();
}
