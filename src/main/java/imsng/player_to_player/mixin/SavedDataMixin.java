package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.saveddata.SavedDataBarrier;
import imsng.player_to_player.saveddata.DocumentSnapshots;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Path;

/** 记录标脏次数并保护最终写盘，保留模组对 save(CompoundTag) 的注入及原版脏标记语义。 */
@Mixin(SavedData.class)
public abstract class SavedDataMixin implements DocumentSnapshots.Versioned {
    @Unique private long player_to_player$revision;

    @Inject(method = "setDirty(Z)V", at = @At("HEAD"))
    private void player_to_player$changed(boolean dirty, CallbackInfo ci) {
        if (dirty) player_to_player$revision++;
    }

    @Override public long player_to_player$dataVersion() { return player_to_player$revision; }

    @WrapOperation(method = "save(Ljava/io/File;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/CompoundTag;Ljava/nio/file/Path;)V"))
    private void player_to_player$writeCurrent(CompoundTag nbt, Path path, Operation<Void> original) {
        SavedDataBarrier.write((SavedData) (Object) this, path, nbt, () -> original.call(nbt, path));
    }
}
