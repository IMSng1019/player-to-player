package imsng.player_to_player.mixin;

import imsng.player_to_player.group.PlayerProgress;
import net.minecraft.stats.ServerStatsCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** 使用原版注册表和版本号生成内存快照。正常统计请求和本地保存不受影响。 */
@Mixin(ServerStatsCounter.class)
public abstract class PlayerStatsMixin implements PlayerProgress.Statistics {
    @Shadow protected abstract String toJson();

    @Override public String player_to_player$statistics() {
        return toJson();
    }
}
