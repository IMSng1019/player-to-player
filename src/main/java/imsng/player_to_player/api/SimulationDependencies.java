package imsng.player_to_player.api;

import imsng.player_to_player.group.MachineAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/** 跨区块、跨维度机器网络可以在模拟前主动声明依赖，无需实现合并协议或自行传送玩家。 */
public final class SimulationDependencies {
    private SimulationDependencies() { }

    /**
     * 在受管服主线程的当前演算刻调用。源列必须归当前组且实际加载。
     * 两列都可在本组使用时才返回 true，仅对本次同步调用有效，不能作为异步任务的写权限。
     * 目标归其他组时异步请求汇合。目标未加载时不申请区块、不制造常加载票。
     * 返回 false 时保留本次输入，下一演算刻重查，不能在主线程等待、扣物品或提前写入。
     * 持续的网络需要每刻续期。停止报告后约 100 个演算刻移除该边，再按玩家距离重新计时。
     */
    public static boolean ready(ServerLevel source, BlockPos origin, ServerLevel target, BlockPos destination) {
        return MachineAccess.ready(source, origin, target, destination);
    }
}
