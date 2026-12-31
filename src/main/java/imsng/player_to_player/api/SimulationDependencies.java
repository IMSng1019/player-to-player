package imsng.player_to_player.api;

import imsng.player_to_player.group.MachineAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;

/** 跨区块、跨维度机器网络可以在模拟前主动声明依赖，无需实现合并协议或自行传送玩家。 */
public final class SimulationDependencies {
    private SimulationDependencies() { }

    /**
     * 无法预先知道其他设备坐标的模组可以按频道声明成员，例如私有电网的拥有者 UUID 和频段。
     * 与服主 simulationNetworks 的提取规则共用同一组有序字段。允许 1～4 个非空文本、整数或
     * 四个整数形式的 UUID。只在创建时读取传入标签，可缓存此句柄，频道变更时换用新句柄。
     * 此标识仅用于决定哪些区域需要共同演算，不是鉴权凭据。
     */
    public static Network network(ResourceLocation family, Tag... fields) {
        return new Network(MachineAccess.networkKey(family, fields));
    }

    public static final class Network {
        private final String key;
        private Network(String key) { this.key = key; }

        /**
         * 在服务端主线程按活跃设备续期，100 个演算刻未观察后过期。未启用此能力时不产生行为。
         * 调用不会加载远端、等待迁移或授予写权。实际传输前仍须通过 ready 核对已知端点，
         * 或将共享写入交给 GlobalData 的版本检查。
         */
        public void observe(ServerLevel level, BlockPos origin) {
            MachineAccess.observeNetwork(level, origin, key);
        }
    }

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
