# 第三方模组的区块附加数据

从控制协议 v14 开始，计算服可以使用 `imsng.player_to_player.api.ChunkDataAdapter`。它适用于按维度和区块独占的状态，例如机器的额外计数器。已由原版方块实体 NBT 保存的数据无需重复注册。多组需要合写的经济与任务状态可接入 [GlobalData](GLOBAL_DATA.md)。跨区块设备可借助[演算依赖](SIMULATION_COMPATIBILITY.md)请求同组处理。外部数据库仍需独立协调。

## 通用区块文档

只需保存一个小型 NBT 文档时，可以用 `imsng.player_to_player.api.ChunkDocument`。它负责按世界、维度与区块隔离记录，自动标记待保存的列。备份时应包含中心的[区块日志](CHUNK_JOURNAL.md)，仅复制原版 MCA 不含完整附加状态。数据与地形使用同一份区块快照，正常存盘、卸载、预同步及退出交接共用既有的读写链。每份内容按 NBT 内存估算最多 16 KiB，仍受后文的整列总预算限制。

在公共初始化时注册一次。这里假设 `buffer` 是调用方保存的句柄。

```java
var buffer = ChunkDocument.register(new ResourceLocation("example", "buffer"));
```

在受管计算服主线程里按需读取与写入。下例的 `pos` 为 `ChunkPos`。

```java
var reading = buffer.readIfReady(level, pos);
if (reading.isEmpty()) return;
var old = reading.orElseThrow();
var data = old.value().orElseGet(CompoundTag::new);
data.putLong("joules", Math.addExact(data.getLong("joules"), 1));
var status = buffer.compareAndSet(level, pos, old.revision(), Optional.of(data));
```

- `readIfReady` 外层为空时，这一刻尚无安全的访问条件。它不会隐式加载地形。已加载但从未写入的文档修订号为 0，内容为空。
- `APPLIED` 表示本地标脏成功，实际落盘时机与方块相同。`CONFLICT` 需要重新读取并计算。`UNAVAILABLE` 应保留输入，在后续演算刻重试。
- 传 `Optional.empty()` 表示删除，修订号继续递增。写入值和返回值是独立副本。注册标识与 `ChunkDataAdapter` 共用，不能重复使用。
- 文档只负责一列的状态。需要检查两端是否已在同一组时使用 [SimulationDependencies](SIMULATION_COMPATIBILITY.md#模组主动检查远端)。跨文档原子写入使用 [GlobalData](GLOBAL_DATA.md)。不要用这个接口保存外部系统的密码或访问凭证。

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

## 机器倒计时随在线交接继续

使用独立调度器的机器可改为实现 `ChunkDataAdapter.Timed`。原来只实现 `ChunkDataAdapter` 的适配器不需要修改。使用原版计划刻的机器仍让原版保存待办任务，不要再用这个接口补排一次。

1. `save` 保存剩余游戏刻数。正在等候接管时直接写入原先的剩余数。若已经开始运行，则写入到期刻减当前游戏时间，最低为 0。不要保存来源 JVM 的绝对截止时刻。
2. `load` 解码数据后调用本实例的 `awaitingActivation(level, pos)`。返回真时先保管剩余数，调度器应当跳过此列。返回假时沿用模组自己的普通读档规则。空载荷和未写入定时标记的旧存档不等待回调。
3. 交接列具备原版演算资格时调用一次 `resume(ServerLevel level, ChunkPos pos, long lastCompletedTick)`。将到期刻设为 `lastCompletedTick + remaining`，再解除调度器对该列的等待。回调内只更新本模组的状态，实际动作由本模组在正常演算阶段执行。不要在回调中等待外部服务、读取未加载区块或重新广播已有事件。
4. 若激活前又被交还，`resume` 可以一次都不发生。和普通适配器一样，在 `unload` 释放对应世界和列的引用。

回调在维度主线程执行。此时同批列的原版计划刻都已解包，本刻尚未开始收集到期任务。先按打包的区块坐标、再按适配器标识排序。剩余 1 刻的任务应在本次演算到期，不能额外再等 1 刻。适配器只在其保存结果非空时写入自己的可选 `timed` 标记，其他适配器的存在不会改变本实例的判断。

[MachineEntityProbe](../src/test/java/imsng/player_to_player/runtime/MachineEntityProbe.java) 同时验证倒计时、感测体和漏斗矿车。在线保留 3 刻的计时器在接管后的第一刻剩 2 刻，无论另一列是否延迟到达都只恢复一次。随后真正卸载并读回，回调次数仍为 1。

## 标准 Fabric 附件对照

2026 年 12 月 29 日，Java 17 与 1.20.4 Fabric API。使用两个不同的命名空间分别注册金织定时适配器和原生持久附件。定时适配器只写入自身的 `delay`，附件由 Fabric 的 `Codec.INT` 独立保存。在真实计算 JVM 中验证了以下路径，测试中心由协议夹具提供。

- `MachineEntityProbe` 给区块、幽匿感测体、过门物品分别挂入 801、802、803。换一台计算进程读取后逐个核对，物品通过下界门、延迟出口授权后仍为 803。区块真正卸载再加载后，前两项也保持不变。
- `SplitMonitorProcessSmokeTest.nearbySeparatedRenderAreasCommitWithTheObservedViewDistance` 还在重建的玩家对象上核对原生持久附件。两名玩家使用不同的值，附带对应玩家的背包和坐标断言。
- 不落盘的临时附件不会因上述机制自动跨 JVM 迁移。对正在运行的维度热更新时，会保留该维度自己的临时值，见[世界附件](WORLD_DOCUMENTS.md#fabric-世界附件)。

## 本轮检查

2026 年 12 月 26 日，Java 17。合成测试验证未注册状态透传、版本升级、显式清除、回调失败回滚、标签预算和非法标识。真实分离探针在旧计算 JVM 的内存中设置机器能量 2718，新进程通过版本 3 的适配器恢复相同数值，同时核对原有矿车、物品和工作站。测试工作服的中心端由协议夹具代替。该场景及相关检查共 18 项通过。

```powershell
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke --tests "*SplitMonitorProcessSmokeTest.nearbySeparatedRenderAreasCommitWithTheObservedViewDistance" --tests "*ChunkDataRegistryTest" --tests "*ChunkStateTest"
```
