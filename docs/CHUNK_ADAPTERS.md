# 第三方模组的区块附加数据

从控制协议 v14 开始，计算服可以使用 `imsng.player_to_player.api.ChunkDataAdapter`。它适用于按维度和区块独占的状态，例如机器的额外计数器。已由原版方块实体 NBT 保存的数据无需重复注册。多组需要合写的经济与任务状态可接入 [GlobalData](GLOBAL_DATA.md)。跨区块电网的实时模拟和外部数据库仍需相应的协调方案。

## 注册示例

以下示例按 Fabric 1.20.4 和 Mojang 映射编写。把接口放在公共源集，使用不同于其他模组的命名空间。若本模组是可选依赖，只在确认已安装后加载适配器类。

```java
import imsng.player_to_player.api.ChunkDataAdapter;
import net.fabricmc.api.ModInitializer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

public final class MachineAdapter implements ModInitializer, ChunkDataAdapter {
    // 示例只保存一个计数，世界实例和维度由 ServerLevel 隔离。
    private final Map<ServerLevel, Map<Long, Integer>> energy = new WeakHashMap<>();

    public void onInitialize() {
        ChunkDataAdapter.register(new ResourceLocation("example", "energy"), 1, this);
    }

    public Optional<CompoundTag> save(ServerLevel level, ChunkPos pos) {
        Integer value = energy.getOrDefault(level, Map.of()).get(pos.toLong());
        if (value == null) return Optional.empty();
        CompoundTag data = new CompoundTag();
        data.putInt("energy", value);
        return Optional.of(data);
    }

    public void load(ServerLevel level, ChunkPos pos, int version, Optional<CompoundTag> data) {
        unload(level, pos);
        if (data.isEmpty()) return;
        if (version != 1 || !data.get().contains("energy", 3))
            throw new IllegalArgumentException("无法读取机器能量");
        energy.computeIfAbsent(level, ignored -> new HashMap<>())
                .put(pos.toLong(), data.get().getInt("energy"));
    }

    public void unload(ServerLevel level, ChunkPos pos) {
        var values = energy.get(level);
        if (values != null) values.remove(pos.toLong());
    }
}
```

## 生命周期和存档

- 在 Fabric 初始化时注册一次。首次读写区块后登记集合固定。回调按标识排序，卸载和回滚按相反顺序。若某个加载回调抛出异常，会清理已调用的适配器，包括出错的那一个。
- 回调运行在世界主线程。加载发生在原版地形解码之前，不能假定此时已经有 LevelChunk。只操作本模组的数据，不要在回调中同步加载区块或等待网络。保存可能重复执行，应当无副作用。
- 没有数据时加载参数是版本 0 和空 Optional。保存返回空 Optional 表示删除。附加数据发生变化时，请把对应的已加载区块标记为需要保存。用当前版本保存，读取旧数据时由适配器升级。发现比本机新且已注册的版本会拒绝安装，避免用旧逻辑覆盖。
- 附加数据保存在区块快照 `player_to_player:state` 的 `adapters` 中。每个 ID 有独立整数 `version` 和复合 `data`。每列最多 128 个 ID，合计按 NBT 的内存估算限制为 4 MiB，仍受整个区块的传输上限约束。未安装某个适配器的中间计算端保留它的原始字段。
- 中心使用区块 WAL 保管扩展。单独导出原版 MCA 或从原版备份重新导入的世界不保证有这些字段。原有 P2P 状态必须一并备份。

## 本轮检查

2026 年 12 月 26 日，Java 17。合成测试验证未注册状态透传、版本升级、显式清除、回调失败回滚、标签预算和非法标识。真实分离探针在旧计算 JVM 的内存中设置机器能量 2718，新进程通过版本 3 的适配器恢复相同数值，同时核对原有矿车、物品和工作站。测试工作服的中心端由协议夹具代替。该场景及相关检查共 18 项通过。

```powershell
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke --tests "*SplitMonitorProcessSmokeTest.nearbySeparatedRenderAreasCommitWithTheObservedViewDistance" --tests "*ChunkDataRegistryTest" --tests "*ChunkStateTest"
```
