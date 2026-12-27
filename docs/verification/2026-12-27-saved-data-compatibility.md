# 金织的世界存档与第三方模组兼容性调查

2026 年 12 月 27 日，调查基线 `578bf75`，金织 `1.2.0-beta.2`，协议 v15。Windows、Java 17、Minecraft 1.20.4、Fabric Loader 0.19.3、Fabric API 0.97.3+1.20.4。发行包 SHA-256 为 `06f28d98e7883b7c3c1640fb3f3f768674de7ea5a0a98e8712252087bd51b427`。

**结论**　可以按角色安装经过验证的整合包。涉及世界级进度、地图编号和多组共同修改的玩法时，当前版本有可复现的数据回退和分叉。**不建议把重要存档的整个 `world/data` 开放回传。** 仅设单组写入仍会发生回退。Lithium 0.12.1 的默认配置另有确定的启动冲突。

仓库没有提供特定业务模组的 `data.dat` 样本。下文用真实 Minecraft `SavedData`，保存 ID 取 `data`，生成 `world/data/data.dat`。同时测试了存档根下的 `world/data.dat`。若世界目录改名，文中的 `world` 要换成实际存档相对路径。只在隔离测试目录运行，没有接触玩家的现役世界。

## 一、已确认的写入可以被中心旧对象覆盖

**高风险，已在独立测试世界中重复复现。** 即便只有一个计算组获准回传，中心服里安装的同一个模组仍能保存旧对象。中心收到文件、下一份快照中包含新字节、已经运行的世界应用了新值，这三步需要分开检验。

第二轮使用真实 Fabric 中心服、两个同时在线的独立计算服 A 和 B，随后再启动计算服 C。父进程模拟客户端控制连接和本机 IPC。探针在服务器主线程通过 `getDataStorage().computeIfAbsent` 读取普通存档，通过 Fabric 持久附件 API 读取世界附件。中心初始主世界值为 10，下界为 110。回传表显式允许这两个主世界文件，单组写入树为 `world/data`。下表每项按 **普通进度 / Fabric 世界附件** 记录。

| 动作 | 中心磁盘 | 中心运行对象 | 其他计算端 |
| --- | --- | --- | --- |
| 开服并启动 A、B | 10 / 10 | 10 / 10 | A、B 均为 10 / 10 |
| A 保存 21，第一次调用轮询 | 10 / 10 | 10 / 10 | A 为 21 / 21 |
| 相同内容第二次轮询，A 的确认索引与中心文件摘要一致 | **21 / 21** | **10 / 10** | 已在线的 B 仍为 10 / 10，新目录按最新快照安装为 21 / 21 |
| B 独立写入 31 并轮询两次 | 21 / 21 | 10 / 10 | 两项冲突，B 本机保留了进度 31 的副本 |
| 中心执行原版全量保存，没有改动普通存档 | 21 / **10** | 10 / 10 | 世界附件已经回退 |
| 中心只把普通存档的另一个字段 `side` 从 0 加到 1，标脏并保存 | **10 / 10** | 10 / 10 | 进度也回退，`side` 为 1 |
| 再同步原先读到 21 的目录，另起 C，最后正常停服 | 10 / 10 | 停服前 10 / 10 | C 读到 10 / 10，`side` 为 1。原目录未产生冲突副本 |

普通存档被覆盖的条件是中心也持有旧对象并再次写盘。干净的普通对象在第一次全量保存时保住了 21。Fabric 世界附件在本例中有持久值，保存时会再次序列化，未额外调用标脏。A 的上传确认曾经有效。中心后来发布了旧值，已确认的本地副本与上次基线相同，刷新时会被视为没有本地改动。

- [中心处理器](../../src/main/java/imsng/player_to_player/server/EnvironmentUpdateServer.java#L94)通过[文件存储](../../src/main/java/imsng/player_to_player/env/EnvironmentUploadStore.java#L30)比对原摘要、写临时文件并替换磁盘目标，没有对运行中的 [DimensionDataStorage 缓存](https://mappings.dev/1.20.4/net/minecraft/world/level/storage/DimensionDataStorage.html)执行模组级更新。[单写者表](../../src/main/java/imsng/player_to_player/server/EnvironmentWriters.java#L23)约束经过上传处理器的计算组，管不到中心模组自己的保存。
- Fabric 1.20.4 在[创建各维度世界时](https://raw.githubusercontent.com/FabricMC/fabric-api/1.20.4/fabric-data-attachment-api-v1/src/main/java/net/fabricmc/fabric/mixin/attachment/ServerWorldMixin.java)挂接 [AttachmentPersistentState](https://raw.githubusercontent.com/FabricMC/fabric/1.20.4/fabric-data-attachment-api-v1/src/main/java/net/fabricmc/fabric/impl/attachment/AttachmentPersistentState.java)。本地依赖的实际实现也已核对。多个模组可以共享同一个 `fabric_attachments.dat`，开放整份文件会同时涉及这些模组。
- [计算实例在打开世界前刷新](../../src/main/java/imsng/player_to_player/runtime/WorkerProcess.java#L405)。已运行的计算实例不会借此重载内存对象。[合并先提交区块归属](../../src/main/java/imsng/player_to_player/server/MergeCoordinator.java#L771)，[旧主停服后再上传环境尾部](../../src/main/java/imsng/player_to_player/runtime/WorkerProcess.java#L936)。[上传异常会记录后继续退出](../../src/main/java/imsng/player_to_player/runtime/WorkerProcess.java#L1048)。因此区块和玩家交接成功不能作为这些文件已被新主应用的凭据。这一时序来自代码核对，上表没有模拟真人合并。

## 二、哪些文件实际参与交接

同一份发行包，第一次创建真实计算存档时，`carpet.conf`、`data/data.dat`、`data/map_widgets.dat`、`data/quests.json` 和根目录 `data.dat` 均与来源字节相同。在这五项中，`.p2p-saved-data.json` 只记录了 `carpet.conf` 和 `data/data.dat`。另用合成目录把中心版本从 10 改为 21，逐项复核复用同一存档的结果。

| 按存档根书写的路径 | 首次准备与后续行为 |
| --- | --- |
| `data/data.dat`、`data/<模组名>.dat` | 通过角色和路径检查后可在启动前刷新，默认不回传。没有专门解析任意模组文件的字段语义 |
| 存档根的 `data.dat`、`data/quests.json` | 初装可复制。复用原存档时仍为 10。只加回传白名单也不能把它们变成受管文件 |
| `data/other/quests.json`、`carpet.conf` | 可以刷新到 21。根目录只接纳规定的配置和 NBT 扩展名，子目录另有过滤 |
| `data/map_widgets.dat`、`data/other/map_mod.dat`、`data/other/scoreboard.dat` | 初装可复制，复用时仍为 10。原版排除规则匹配任意深度的末段文件名，误伤模组同名或以 `map_` 开头的文件 |
| `DIM-1/data/`、`DIM1/data/`、`dimensions/<命名空间>/<维度>/data/` | 环境扫描直接排除。下界实测中心值为 110，A、B、C 均没有收到。A 下界保存的 121 也未回传。此项只讨论维度独立文件，区块另有传输通路 |
| `level.dat`、`level.dat_old` | 走[世界元数据](../WORLD_METADATA.md)。已知字段有版本与应用确认。`Data` 中的未知扩展可保留，需要运行时写入或热应用时应注册 [MetadataAdapter](../../src/main/java/imsng/player_to_player/metadata/MetadataAdapter.java) |
| `playerdata/<UUID>.dat`、玩家统计与进度 | 有独立的玩家状态通路。模组另建的同 UUID 文件不会因此自动进入该通路 |
| `data/chunks.dat` | 显式强加载有独立的票据与区块日志处理，不能仅凭文件排除断定强加载失效 |

[首次骨架复制](../../src/main/java/imsng/player_to_player/metadata/MetadataFiles.java#L65)、[环境排除](../../src/main/java/imsng/player_to_player/env/EnvironmentPathPolicy.java#L24)、[受管路径判定](../../src/main/java/imsng/player_to_player/env/WorldSavedData.java#L49)和[允许回传的最终检查](../../src/main/java/imsng/player_to_player/server/EnvironmentUpdateServer.java#L102)是不同的步骤。文件名不匹配时可能没有任何冲突日志。

### 时间窗口、冲突与删除

- [默认回传表](../../src/main/java/imsng/player_to_player/config/GlobalConfig.java#L146)只有 `config`。文件级复测中，默认设置下主端把 10 改为 21，执行最终扫描后，中心仍是 10，同机重开仍是 21，无警告。到另一台机器上接管就可能读到不同版本。
- [后台任务](../../src/client/java/imsng/player_to_player/client/session/EnvironmentLiveUpdates.java#L43)每 10 秒触发检查。[轮询](../../src/main/java/imsng/player_to_player/env/EnvironmentUploads.java#L114)要求连续两次读到相同变化。直接调用 30 次，每次保存不同值，中心始终为 10，本地已为 40。再读一轮未变化的 40 后中心才变为 40。改为 41 后最终扫描可一次提交。这里测的是轮询次数，没有按墙钟等待 300 秒。
- 模组未把内存写入文件、主端突然掉线、不断改写、临时文件锁和大文件都会扩大未确认窗口。单文件及整批上限均不超过 8 MiB。用 8 MiB 加 1 字节样本测试，最终扫描正常返回，有一条警告，中心保留旧值。批内按文件确认，不保证多文件同时成功。
- [启动刷新](../../src/main/java/imsng/player_to_player/env/WorldSavedData.java#L149)的候选来自上次基线、未完成安装记录和本次中心清单。显式设置 `environmentDynamicPaths=["world/data"]` 且不可写时，已登记的本地值 21 会被备份并恢复为 10。仅本机新建、从未登记、中心也没有的 `data/new.dat` 仍以 22 留在活动目录，未被隔离。已登记文件在本地删除后如只来得及轮询一次，重开时会从中心恢复。此行为能修复缺失缓存，也会撤销未确认删除。
- 启动冲突查计算存档的 `.p2p-saved-data-conflicts/`，回传冲突查运行目录同级的 `environment-conflicts/`。冲突备份没有自动合并功能。遇到回退先停写并保全中心、旧主和新主副本，再按业务记录比对。

## 三、原版共享数据对模组的影响

两组分别用原版分配器申请编号、创建并保存原版地图，在同一计分项和同一命令存储键写不同值。即使把相关路径加入回传表，原版排除仍生效。

| 项目 | 计算组 A | 计算组 B | 中心与新组 C |
| --- | --- | --- | --- |
| 地图和 `idcounts.dat` | ID 0，`map_0.dat` 的 `xCenter` 为 2688 | ID 0，`map_0.dat` 的 `xCenter` 为 3968 | 没有收到这两份地图 |
| 计分项 `audit` 里的 `value` | 21 | 31 | 没有该计分项 |
| 命令存储 `audit:value` 的 `progress` | 21 | 31 | 没有该值 |

已经证实同号不同图、计分和命令存储分叉。跨组携带地图物品的最终画面未实测。依赖这些原版状态的数据包、任务系统和模组应单独验收。把 `idcounts.dat` 和 `map_*.dat` 放开互相覆盖不能解决分配冲突。

## 四、真实模组验证

从本机 Gradle 依赖缓存选取四个 1.20.4 兼容样本。另从 Modrinth 获取四个指定发行包，逐项核对发布的 SHA-512。所有样本都在临时目录运行。中心和计算服用正式重映射 JAR，控制连接仅走本机回环。渲染端用真实 KnotClient 在 `preLaunch` 检查 Loader 的选包和目标类变换，未进主菜单。

| 模组或接口 | 实际验证 | 结论边界 |
| --- | --- | --- |
| [Lithium 0.12.1](https://modrinth.com/mod/lithium/version/nMhjKWVE) | 默认配置下中心、计算服和渲染端均复现同一处 Mixin 冲突。关闭下述单项后复测通过 | 仅对应这版及实测配置，未验证其余优化下的全部红石时序 |
| [Carpet 1.4.128](https://modrinth.com/mod/carpet/version/yYzR60Xd) | 中心和计算服均记录从 [carpet.conf](https://github.com/gnembon/fabric-carpet/wiki/Carpet-Configuration) 加载了 1 条设置 | 验证了启动读取。在线规则、假人、脚本和全局计数器需单独验证 |
| [FerriteCore 6.0.3](https://modrinth.com/mod/ferrite-core/version/pguEMpy9)、[Cardinal Components API 5.4.0](https://modrinth.com/mod/cardinal-components-api/version/DObEjZD4) | 组合加载、计算服预热晋升、配置变更后冷启动、真实中心下的区块准备和停服通过 | 现场能看到 CCA 在主世界、下界和末地各自创建 `data/cardinal_world_components.dat`。未用真实业务组件验证跨组迁移。[世界组件](https://ladysnake.org/wiki/cardinal-components-api/modules/world)和[全局组件](https://ladysnake.org/wiki/cardinal-components-api/modules/level)需要分别检查 |
| [Vanish 1.5.4+1.20.4](https://github.com/DrexHD/Vanish) | 实际中心和计算服均加载，渲染端未选择。无前缀时独立中转目录也选中了它 | 启动通过，未实测隐身玩家切组。内嵌 [Player Data API](https://github.com/Patbox/PlayerDataAPI) 使用独立文件，详见下节 |
| Xaero’s Minimap 25.2.0、Xaero’s World Map 1.39.2 | 两者声明通用物理端，中心和计算服均进入服务端初始化第二阶段，渲染端选中 | 未验证地图界面、路径点、切服缓存和多人网络功能。这两款模组与上节的原版物品地图是不同测试 |
| Mod Menu 9.2.0 | 仅进入渲染清单，实际客户端 Loader 选中 | 未进行窗口或菜单交互 |
| Fabric 持久区块附件、[ChunkDataAdapter](../CHUNK_ADAPTERS.md) | 在原有分离场景加测附件。旧计算 JVM 在指定区块写 21，新 JVM 恢复 21，同时恢复机器能量 2718 | 两个真实计算 JVM，中心由协议夹具模拟。[区块附件经区块序列化](https://raw.githubusercontent.com/FabricMC/fabric/1.20.4/fabric-data-attachment-api-v1/src/main/java/net/fabricmc/fabric/mixin/attachment/ChunkSerializerMixin.java)，世界附件走另一条路径 |
| [GlobalData](../GLOBAL_DATA.md) | 真实中心和两组计算 JVM 并发争写同一修订号，只有一方成功。重试未重复生效，批量更新后余额 61，发放记录 39 | 需要模组显式注册。单份 128 KiB，最多 128 份，总额 2 MiB，每批最多 16 份。外部数据库、原版物品发放和世界变更不在这笔事务内 |

### Lithium 启动冲突和已验证的规避方法

1. 将金织、Fabric API 和 Lithium 0.12.1 放在隔离的 1.20.4 测试服。默认配置可通过分端依赖检查，打开世界时 `LevelChunkTicksMixin` 加载失败，中心未进入可服务状态。发行计算服的两种启动测试在子进程日志中也出现了同一异常，父进程最后报告就绪超时。只看最外层超时或启动器退出码会漏掉根因。
2. [金织对 unpack 的注入](../../src/main/java/imsng/player_to_player/mixin/LevelChunkTicksMixin.java#L38)用于恢复方块和流体计划刻的顺序。[Lithium 同版本的 ChunkTickSchedulerMixin](https://raw.githubusercontent.com/CaffeineMC/lithium/mc1.20.4-0.12.1/src/main/java/me/jellysquid/mods/lithium/mixin/world/tick_scheduler/ChunkTickSchedulerMixin.java)覆盖了同一方法。发行日志报 `InvalidInjectionException`，目标为 `class_6755.method_39364(J)V`。渲染端在清单检查无差异后，主动加载该类时同样失败。
3. 如需使用这个组合，按 [Lithium 配置说明](https://raw.githubusercontent.com/CaffeineMC/lithium/mc1.20.4-0.12.1/lithium-mixin-config.md)在所有加载这两个模组的实例中核对 `config/lithium.properties`。保留其他设置，以下单项只在实验副本修改。已在 JAR 内确认默认值为 `true`。

```properties
mixin.world.tick_scheduler=false
```

修改后，包含 Carpet、Lithium、FerriteCore、CCA 的两项发行计算服测试均通过。再加 Vanish、两款 Xaero 和 Mod Menu，实际完成中心发布、签名环境同步、计算服元数据确认、主世界登录区块准备、正常退出和目录释放。中心与计算服各加载七个样本，渲染端选中七个样本，计划刻目标类加载成功。未用这套组合进行真人红石交接。

### 两项容易误判的检查

- Vanish 与两款 Xaero 最初在模拟中心的发行计算服测试中两项失败，重启原因是 `DataPacks`。[测试夹具](../../src/test/java/imsng/player_to_player/runtime/WorkerProcessSmokeTest.java#L512)通过顶层 JAR 的 `data/` 推断启用包，漏掉了内嵌 `server_translations_api`。真实中心的权威清单同时含 `melius-vanish` 和 `server_translations_api`，下发后正常启动。不能把这两次失败认定为 Vanish 或 Xaero 的普遍不兼容。
- 真实样本中中心和计算服选择 `placeholder-api 2.3.0+1.20.3`，渲染端选择 `2.4.0-pre.1+1.20.4`。工具如实提醒，实际加载也确认版本不同。本轮未观察到由此造成的故障。对确实要求跨端同版的依赖，先统一依赖版本，再用 `lockstepMods` 核对。

## 五、分端与玩家附加文件

核对本地 Vanish 发行包的 `VanishManager` 和内嵌库，发现它注册了名为 `vanish` 的 JSON 存储，路径由世界根、`player-mod-data`、玩家 UUID 和文件名组成。[金织的玩家存档安装](../../src/main/java/imsng/player_to_player/group/PlayerStateFiles.java#L30)不自动收录这个目录。它可能按普通世界文件处理。

用虚构 UUID 和空 JSON 运行发行工具 `check`。把 `melius-vanish` 指定为仅中心服，同时设置 `shareUnknownConfigs=false` 后，JAR、`config/vanish.json` 和 `world/data/melius-vanish.dat` 只分给中心，但以下两条仍出现在两份玩家角色预览中。

- `world/player-mod-data/<UUID>/vanish.json`
- `world/data/data.dat`

[路径归属](../../src/main/java/imsng/player_to_player/env/pack/PackPlan.java#L243)主要按目录和模组名称推断。`shareUnknownConfigs` 只收紧配置类目录。[文本字段检查](../../src/main/java/imsng/player_to_player/env/EnvironmentSecrets.java#L21)不解析任意二进制 `.dat`。这里验证的是离线候选范围，没有传输真实玩家隐身记录，也没有断言该仅中心配置可通过所有启用数据包检查。

若确认这两类数据都只供中心使用，可将以下规则合入 `player-to-player/environment-rules.json`。复测预览，两条路径均仅剩 `SERVER`。若目录中还有计算服必需的数据，需要先拆开归属或提供业务接口。仅排除文件可能让计算服按缺省值运行。

```json
{
  "pathRoles": {
    "world/player-mod-data": ["server"],
    "world/data/data.dat": ["server"]
  }
}
```

## 六、建议的处理顺序

1. **先防止已确认进度回退。** 对每种世界级状态确定一个权威写入位置。中心正在持有的对象只能由适配器在服务器线程按版本更新，或将独占计算端的文件保存在与中心原版保存隔离的版本库。把必要状态的落盘与新主应用确认加入交接条件。绝不能在主线程等待远端 IO。
2. **处理原版跨组身份。** 集中分配地图编号并持久化地图内容，分别定义计分板、队伍和命令存储的修改、删除及订阅语义。把跨组携图、任务发奖、停服重进作为验收场景。
3. **收紧默认分发并完善路径分类。** 对重要玩家附加文件使用显式归属。审查未跟踪的只读目录新文件、原版前缀误排和按维度分开的存档。维度扩展要有明确的所有权，避免将整个维度目录作为普通文件同步。
4. **按数据位置选择接口。** 单区块附加数据优先走原版方块实体 NBT 或区块适配器。多人共享的小型状态使用已注册的全局文档。大规模经济、权限、任务数据库按模组自己的并发和缓存同步方案处理，例如 [LuckPerms 的多服同步要求](https://luckperms.net/wiki/Syncing-data-between-servers)。不要把数据库凭据随玩家计算环境分发。
5. **把真实组合加入发版检查。** 检查 Lithium 具体选项和可变换的目标类，避免用静默跳过注入掩盖红石顺序丢失。分别验证中心、中转、计算和渲染端。跨区块电网、专用网络端口、任意第三方票据和仅在内存保存的状态仍需专项验收。

## 七、复核范围

基线命令沿用仓库已有测试。宿主参数指向本机已经具备启动依赖与许可状态的隔离测试服。测试只取启动器、运行库、Fabric API 和既有许可状态，另建测试世界。

```powershell
.\gradlew.bat test --rerun build --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke -Pp2pMetadataSmoke -Pp2pRestartSmoke "-Pp2pHostEnvironment=<独立测试服根目录>"
```

全量构建用时 11 分 38 秒。Java 17 下 256 个测试类、1,414 项测试全部通过，无失败、错误或跳过。包含独立计算服 6 项、分离 5 项、元数据 3 项、重启助手 8 项和发行中心与中转联测 1 项。该次基线使用仓库自带的测试组合，不包含上文额外加入的第三方 JAR。

定向复测 68 项全部通过，覆盖 `WorldSavedDataTest`、`EnvSyncPairTest`、`EnvironmentUpdateServerTest`、`ChunkDataRegistryTest`、`ChunkStateTest`、`MetadataProcessSmokeTest` 和 `SplitMonitorProcessSmokeTest` 中的近距离分离交接。定向结果与全量测试重叠，不能相加。

打包前重新运行了三个独立探针，耗时 2 分 54 秒。三项均完成观测，存档回退和地图重号再次出现，区块交接保留了附件值。

世界存档实验基于 `MetadataProcessSmokeTest` 的控制桥，另行调用正式的 `EnvSyncClient` 和 `EnvironmentUploads`。分别读取计算服运行对象、压缩 NBT、确认基线以及新副本。区块附件实验基于分离测试的旧主与新主各一个 JVM。路径表、频繁保存和文件大小用本地文件探针核对，未把这些实验算入仓库原有测试数。没有改动金织运行代码、生产配置、协议版本、消息类型、Mixin 或 Fabric 元数据。
