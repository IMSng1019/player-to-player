package imsng.player_to_player.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import imsng.player_to_player.client.group.WorldSwitcher;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 1.20.4 中 LocalPlayer.tick 本来就先检查脚下的列，但 ClientLevel.hasChunk 总会返回真。
 * 组服的首次生成与跨组传送可能比位置包慢数十刻。按占位的空列计算重力会令玩家先掉入
 * 地下，再被服务端拉回。只复用原版这一处分支，不修改整个客户端世界的区块查询语义。
 */
@Mixin(LocalPlayer.class)
public abstract class LocalPlayerTerrainMixin {
    @ModifyExpressionValue(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;hasChunkAt(II)Z"), require = 1, allow = 1)
    private boolean player_to_player$waitForTerrain(boolean present) {
        LocalPlayer player = (LocalPlayer) (Object) this;
        if (!present || !WorldSwitcher.isGroupGame(player.connection.getConnection())
                || !player.isAlive() || player.isSpectator() || player.isPassenger()) return present;
        // ChunkSource.hasChunk 以 create=false 只查实际缓存。不要用是否全空气判定，
        // 否则在末地虚空或整列没有方块的自定义维度中会永久停止移动。
        var pos = player.chunkPosition();
        return player.level().getChunkSource().hasChunk(pos.x, pos.z);
    }
}
