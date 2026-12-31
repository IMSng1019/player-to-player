# 多组共享的模组数据

`GlobalData` 用于多个计算组共同修改世界级 NBT 文档。只涉及单个区块的机器数据可用 [ChunkDataAdapter](CHUNK_ADAPTERS.md)。一个事务可以更新单份文档中的多个字段，也可以一起提交多份文档。数据库、背包和世界方块的变化不属于这笔事务。

中心与主角色都必须安装接入模组。在公共初始化入口调用一次注册方法。中心只接受来自当前世界、当前组主端和有效任期的变更，按操作号识别重试，按文档版本检测并发冲突。通道名用模组自己的命名空间。所有在线计算组都能读取已发布的内容，不适合存放凭据。

```java
import imsng.player_to_player.api.GlobalData;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class TeamBudget {
    private static final ResourceLocation ID = new ResourceLocation("example", "budget");

    public static void register() {
        GlobalData.register(ID, 1, (group, before, replacement) -> {
            // 只演示余额守恒。实际模组还须按中心持有的资源归属决定哪些组有权操作。
            if (replacement.isEmpty()) return false;
            CompoundTag value = replacement.get();
            int a = value.getInt("a"), b = value.getInt("b");
            return value.contains("a", 3) && value.contains("b", 3)
                    && a >= 0 && b >= 0 && (long) a + b == 100;
        });
    }

    public static CompletableFuture<GlobalData.Result> change(MinecraftServer server,
                                                               UUID operation, long expected, int a) {
        CompoundTag replacement = new CompoundTag();
        replacement.putInt("a", a);
        replacement.putInt("b", 100 - a);
        return GlobalData.compareAndSet(server, ID, expected, operation, Optional.of(replacement));
    }

    public static GlobalData.Snapshot view(MinecraftServer server) {
        return GlobalData.snapshot(server, ID);
    }
}
```

- 在活跃计算服主线程读取和发起操作。校验函数只检查数据，禁止等待 IO、调用其他事务或执行副作用。主线程禁止等待 future。需要操作世界对象的回调应通过服务器执行器调度。
- `snapshot` 返回本机已应用的镜像。未创建时修订号为 0。删除使用 `Optional.empty()` 并保留递增修订号。模式版本由模组注册，旧模组不能覆盖更高版本。通过一次显式提交迁移旧值。
- `COMMITTED` 表示已写入中心元数据日志。网络中断时，使用同一操作号、预期版本和目标值重试。`REPLAYED` 返回原始回执，即使其他组已经修改过数据，也不会把旧值重新应用。`CONFLICT` 返回当时的权威状态，重新计算后用新操作号提交。
- 每份值按 NBT 内存估算上限为 128 KiB。最多 128 份文档，总预算 2 MiB，仍受元数据快照总额限制。文档随元数据补丁、重连和任期变更传播，备份时保留完整世界和中心元数据目录。

## 同一刻读取相关文档

计算服收到新任期时，即使上一次检查仍可演算，下一次调用也可能已进入同步等待。对每刻运行的读者，可以在受管计算服主线程直接使用 `snapshotsIfReady` 读取 1 至 16 个已注册通道，免去先查询就绪标志再逐一调用 `snapshot` 的竞争窗口。

```java
var batch = GlobalData.snapshotsIfReady(server, java.util.Set.of(quest, receipt));
if (batch.isEmpty()) return; // 本刻没有可消费的镜像，输入仍留在队列里。
var snapshots = batch.orElseThrow();
var progress = snapshots.get(quest);
var claimed = snapshots.get(receipt);
```

外层 `Optional.empty()` 表示当下暂停演算、正在应用补丁或退出。成功返回时，所有文档来自同一个已应用的镜像。未创建的文档仍有修订号为 0 的条目，已删除的文档保留修订号，两者的 `value()` 都可能为空。非受管实例和非主线程调用仍会报错。单份 `snapshot` 沿用严格校验。成功读取后，提交仍须使用正确的版本和操作号。

## 多份文档的一次性提交

`compareAndSetAll` 支持同时更新 1 至 16 份已注册文档。例如先以所在组的身份检查任务能否完成，再同时登记任务状态和模组自己的奖励发放记录。示例假定 `quest` 和 `receipt` 都已注册，数据由调用方准备。

```java
static CompletableFuture<GlobalData.BatchResult> finish(
        MinecraftServer server, UUID operation,
        ResourceLocation quest, long questRevision, CompoundTag state,
        ResourceLocation receipt, long receiptRevision, CompoundTag payout) {
    return GlobalData.compareAndSetAll(server, operation, java.util.Map.of(
            quest, new GlobalData.Update(questRevision, Optional.of(state)),
            receipt, new GlobalData.Update(receiptRevision, Optional.of(payout))));
}
```

中心从同一份元数据读取所有版本，全部匹配后才调用每个通道的校验器。全部通过后只写一条日志、产生一个补丁。出现冲突时，`snapshots()` 包含本批涉及的所有当前版本，调用方可以依据这组结果重新计算。任一校验器拒绝、文档格式错误或总量超限都会使整批失败。

丢失回执时原样重发整批，操作号不能只配上原批次的一部分。重复请求会收到当时的整批回执，后续已提交的修改继续有效。地图键顺序不影响重放。

## 多份文档的联合约束

同一业务分散在多个通道时，中心可以在写入前用 `registerInvariant` 核对它们的组合。先注册全部通道，然后在公共初始化中注册一次规则。下例中 `ledger` 与 `payout` 是已注册的 `ResourceLocation`，各自的单通道校验器已检查 NBT 类型和金额范围。

```java
GlobalData.registerInvariant(new ResourceLocation("example", "conservation"),
        java.util.Set.of(ledger, payout), (group, before, after) -> {
            var balance = after.get(ledger).value();
            var paid = after.get(payout).value();
            if (paid.isEmpty()) return true;
            return balance.isPresent() && (long) balance.get().getInt("balance")
                    + paid.get().getInt("paid") == 100;
        });
```

规则覆盖 1 至 16 个已注册通道。每个规则标识只能注册一次，最多 128 条。任意请求只要写到其中一份，就必须通过该规则，包括只写一份的 `compareAndSet`。中心在同一把世界日志写锁内构造两组快照，`before` 是写入前的权威值，`after` 用本次提议覆盖相应通道。未修改的通道只参与核对，不递增版本、不进入本次回执。所有相关规则全部通过后，中心才向日志追加一条记录。

返回 `false` 时，提交的 future 以 `GlobalData.InvariantViolation` 失败。`rule()` 给出规则标识，处理异步异常时注意解开 `CompletionException`。网络超时或会话不匹配仍按结果未知处理，不能据此换新操作号重复发奖。版本冲突或重放历史回执不再次运行规则。回调必须是纯函数，不能执行 I/O、等待网络、修改世界或重入提交。

原版物品发放、外部数据库和文件操作均不在事务内。仅能向其他组公开的数据方可写入这些通道。

## 跨进程复测

```powershell
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 -Pp2pMetadataSmoke --tests "*MetadataProcessSmokeTest.centerAndTwoComputeGroupsConvergeRecoverGapsAndFreezeOnDisconnect"
```

本机使用独立中心和两个计算服 JVM，先让两组各以修订号 0 提交不同金额。结果是一组 `COMMITTED`、另一组 `CONFLICT`。再由其中一组对余额与发放记录同时提交，各组最终都读到余额 61 和已发放 39。重放同一批次得到 `REPLAYED`，用旧修订号提交另一组值得到 `CONFLICT`。两组的最终值均未被旧写入覆盖。再以最新修订号只提交余额 62，中心用原有发放值 39 核对后拒绝，并返回规则标识。之后原成功操作仍可重放。以上保证只覆盖已注册文档。
