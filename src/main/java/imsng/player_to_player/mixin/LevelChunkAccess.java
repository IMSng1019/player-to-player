package imsng.player_to_player.mixin;

import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 原版 runPostLoad 成功后会清空此字段。只读，不主动触发实体创建或改变加载等级。 */
@Mixin(LevelChunk.class)
public interface LevelChunkAccess {
    @Accessor("postLoad")
    LevelChunk.PostLoadProcessor player_to_player$postLoad();
}
