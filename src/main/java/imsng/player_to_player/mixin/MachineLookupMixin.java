package imsng.player_to_player.mixin;

import imsng.player_to_player.group.MachineAccess;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 很多机器先判断远端是否加载，未加载时不会请求方块实体。只采样这类不加载区块的查询，
 * 让分属不同主端的设备也能相遇。单次探测不会触发合并，具体资格仍由中心检查。
 */
@Mixin(ServerChunkCache.class)
abstract class MachineLookupMixin {
    @Shadow @Final private ServerLevel level;

    @Inject(method = {"hasChunk", "getChunkNow"}, at = @At("HEAD"))
    private void player_to_player$sample(int x, int z, CallbackInfoReturnable<?> callback) {
        MachineAccess.accessed(level, x, z, false);
    }

    /** 直接读远处方块状态时也会从该入口取得完整列。只观察重复需求，不触碰生成中的中间列。 */
    @Inject(method = "getChunk", at = @At("HEAD"))
    private void player_to_player$full(int x, int z, ChunkStatus status, boolean required,
                                       CallbackInfoReturnable<ChunkAccess> callback) {
        if (status == ChunkStatus.FULL) MachineAccess.accessed(level, x, z, false);
    }
}
