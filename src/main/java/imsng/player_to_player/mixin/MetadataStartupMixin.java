package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.metadata.MetadataOriginalData;
import imsng.player_to_player.runtime.WorkerBootstrap;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.Main;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.WorldData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** 只处理独立服务器入口的首次重写，普通单机、代理、其他模组单独打开的存档均不受影响。 */
@Mixin(Main.class)
public abstract class MetadataStartupMixin {
    @WrapWithCondition(method = "main", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;saveDataTag(Lnet/minecraft/core/RegistryAccess;Lnet/minecraft/world/level/storage/WorldData;)V"))
    private static boolean player_to_player$keepOriginalData(LevelStorageSource.LevelStorageAccess access,
                                                              RegistryAccess registry, WorldData world) {
        // 新建世界要正常建立 level.dat，计算进程则已经由父进程安装好完整的权威快照。
        if (!access.hasWorldData()) return true;
        if (WorkerBootstrap.isWorker()) return false;
        if (!NodeContext.get().isServer()) return true;
        MetadataOriginalData.deferSaves(access.getLevelPath(LevelResource.ROOT));
        return false;
    }
}
