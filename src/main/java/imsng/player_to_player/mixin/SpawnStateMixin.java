package imsng.player_to_player.mixin;

import imsng.player_to_player.metadata.NaturalSpawnBudget;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 不改原版的密度与局部玩家判断。包内每个实体重新看实时计数，避免只剩一个名额却放行整群。 */
@Mixin(NaturalSpawner.SpawnState.class)
public abstract class SpawnStateMixin implements NaturalSpawnBudget.Binding {
    @Unique private String player_to_player$dimension;

    @Override public void player_to_player$bindDimension(ServerLevel level) {
        if (player_to_player$dimension == null)
            player_to_player$dimension = level.dimension().location().toString();
    }

    @Unique
    private boolean player_to_player$allowed(MobCategory category) {
        if (player_to_player$dimension == null) return true;
        int count = ((NaturalSpawner.SpawnState) (Object) this).getMobCategoryCounts().getInt(category);
        return NaturalSpawnBudget.allows(player_to_player$dimension, category, count);
    }

    @Inject(method = "canSpawnForCategory", at = @At("HEAD"), cancellable = true)
    private void player_to_player$category(MobCategory category, ChunkPos chunk, CallbackInfoReturnable<Boolean> cir) {
        if (!player_to_player$allowed(category)) cir.setReturnValue(false);
    }

    @Inject(method = "canSpawn", at = @At("HEAD"), cancellable = true)
    private void player_to_player$member(EntityType<?> type, BlockPos pos, ChunkAccess chunk,
                                         CallbackInfoReturnable<Boolean> cir) {
        if (!player_to_player$allowed(type.getCategory())) cir.setReturnValue(false);
    }
}
