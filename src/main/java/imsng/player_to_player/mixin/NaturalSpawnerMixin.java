package imsng.player_to_player.mixin;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.metadata.NaturalSpawnBudget;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 只给受管计算服的自然生成轮次绑定所属维度。单人世界、中心无人模拟和其他服务器保持原版。 */
@Mixin(NaturalSpawner.class)
public abstract class NaturalSpawnerMixin {
    @Inject(method = "spawnForChunk", at = @At("HEAD"))
    private static void player_to_player$attachBudget(ServerLevel level, LevelChunk chunk,
            NaturalSpawner.SpawnState state, boolean friendly, boolean hostile, boolean persistent, CallbackInfo ci) {
        if (GroupRuntime.isManagedLevel(level))
            ((NaturalSpawnBudget.Binding) (Object) state).player_to_player$bindDimension(level);
    }
}
