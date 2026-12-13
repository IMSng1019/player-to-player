package imsng.player_to_player.mixin;

import imsng.player_to_player.metadata.MetadataOriginalData;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 拦住启动期间的额外保存及恢复失败时原版的停服保存，避免冲突现场被关闭流程覆盖。 */
@Mixin(LevelStorageSource.LevelStorageAccess.class)
public abstract class MetadataStorageMixin {
    @Inject(method = "saveDataTag(Lnet/minecraft/core/RegistryAccess;Lnet/minecraft/world/level/storage/WorldData;Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At("HEAD"), cancellable = true)
    private void player_to_player$waitForRecovery(CallbackInfo ci) {
        var access = (LevelStorageSource.LevelStorageAccess) (Object) this;
        if (MetadataOriginalData.savesDeferred(access.getLevelPath(LevelResource.ROOT))) ci.cancel();
    }
}
