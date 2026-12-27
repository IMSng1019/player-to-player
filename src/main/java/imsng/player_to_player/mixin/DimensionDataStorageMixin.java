package imsng.player_to_player.mixin;

import imsng.player_to_player.saveddata.SavedDataView;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.File;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** 记录实际加载维度数据时使用的原版工厂；不替换原版的首次读取、数据升级及缓存逻辑。 */
@Mixin(DimensionDataStorage.class)
public abstract class DimensionDataStorageMixin implements SavedDataView {
    @Shadow @Final private File dataFolder;
    @Shadow @Final private Map<String, SavedData> cache;
    @Unique private final Map<String, SavedData.Factory<?>> player_to_player$loaders = new HashMap<>();

    @Inject(method = "get", at = @At("RETURN"), cancellable = true)
    private <T extends SavedData> void player_to_player$remember(SavedData.Factory<T> factory, String id,
                                                               CallbackInfoReturnable<T> result) {
        if (!imsng.player_to_player.core.NodeContext.get().isServer()
                && !imsng.player_to_player.runtime.WorkerBootstrap.isWorker()) return;
        player_to_player$loaders.putIfAbsent(id, factory);
        if (imsng.player_to_player.runtime.WorkerBootstrap.isWorker()) {
            T local = result.getReturnValue();
            T applied = imsng.player_to_player.saveddata.WorldDataClient.onFirstRead(this, factory, id, local);
            if (local != applied) {
                cache.put(id, applied);
                result.setReturnValue(applied);
            }
        }
    }

    @Override public Path player_to_player$directory() {
        return dataFolder.toPath().toAbsolutePath().normalize();
    }

    @Override public Map<String, SavedData> player_to_player$values() { return cache; }

    @Override public Map<String, SavedData.Factory<?>> player_to_player$factories() {
        return player_to_player$loaders;
    }
}
