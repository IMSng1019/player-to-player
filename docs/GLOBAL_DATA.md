# 多组共享的模组数据

`GlobalData` 用于多个计算组都可能修改的一份世界级 NBT 文档。只涉及单个区块的机器数据可用 [ChunkDataAdapter](CHUNK_ADAPTERS.md)。一个事务可同时替换文档内的多个字段，例如两个账户余额。跨文档、数据库、背包和世界方块之间没有联合事务。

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
