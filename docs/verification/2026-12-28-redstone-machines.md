# 精密红石换主、物料穿门与原版对照

2026 年 12 月 28 日，Minecraft Java 版 1.20.4，Java 17。这里把**机器仍应加载的换主**与**失去原版票据后的卸载**分开测。后者仍会让一些机器失序。基础的活塞、中继器、侦测器、漏斗和火把对照见[精密红石的交接与普通卸载](../REDSTONE_TRANSFERS.md)。

## 测试环境

- 原版基准使用本地未安装 Fabric 的专用服，独立临时平坦世界。用 `/tick freeze`、`/tick step 1` 和 `/time query gametime` 确认实际游戏刻。用原版命令读方块、物品、速度和年龄，读取不到的内存字段另外对照同进程连续演算。
- [计算端回归](../../src/test/java/imsng/player_to_player/runtime/SplitMonitorProcessSmokeTest.java)实际运行独立 Fabric 专用服进程。父端模拟中心的认领和存储回包，可以延迟指定区块，或将上一个进程释放的区块原样交给下一个进程。测试覆盖热接收、冷接收和普通卸载。矿车的晚激活分支刻意控制原版活动表的加入次序，另保留没有人为改表的冷接收分支。
- [跨组联测](../../src/test/java/imsng/player_to_player/metadata/MetadataProcessSmokeTest.java)每次运行一个中心服和两个独立的计算服。父端通过本机回环代替图形客户端的控制与字节流转发。真实组表、写权申请、预同步、检查点和提交均参与。提交前检查接收组未提前收到物料，提交后核对旧主保持冻结，新主取得入口区块。另有一名处于末地死亡等待重生状态的测试玩家随同迁移。
- 下述刻数只计算实际游戏演算。网络等待、进程启动和玩家重连时间另计。这里没有测公网打洞成功率或保证 300 毫秒内完成交权。

## 同一轮演算中的冻结

[TurnBoundaryProbe](../../src/test/java/imsng/player_to_player/runtime/TurnBoundaryProbe.java) 从邻居通知、计划刻和方块事件回调中发起交权，期间主动轮询控制队列，模拟同步读区块时的重入。取消的请求没有造成迟到冻结。主世界、下界各两条计划刻和两个维度的活塞都走完同一轮后才确认冻结。两边进度均为 0.5，解冻后均为 1，下一刻石头到位。正常停止请求也在两维各执行一条计划刻后确认。

预同步发送线程和边界同步接收线程等待完成信号，分离与正常停服通过异步回调衔接。等待完整轮次超时会走失败处理。遇到断连或写权撤销仍须先停止写入。系统没有将 JVM 调用栈序列化，也没有重播已经执行的邻居通知。

## 独立组的计划刻重号

[MergeClockProbe](../../src/test/java/imsng/player_to_player/metadata/MergeClockProbe.java) 在两边分别启动一个活塞，在进度 0.5 时用原版冻结固定采样点。两边各排入三个 30 刻后到期的 `HIGH` 任务，子序号都为 81、82、83。来源组再排入一个同刻到期的 `VERY_HIGH` 任务。探针同时检查队列内容和实际方块回调。

- 接管组 H 保留 81、82、83。来源组 S 的三条同级任务按原有先后取得新的连续本地序号。此后的新任务继续使用更大的本地序号。
- 第 1 刻实际方块事件为 `H0 H1 H2 S0 S1 S2`。第 2 刻两台活塞都已将石头推到目的地。
- 第 30 刻计划刻实际执行顺序为 `S3 H0 H1 H2 S0 S1 S2`。高优先级仍先执行。

两个独立组没有共同的历史子序号。相同到期时间、相同优先级下保留接管组已排好的队列，再放本批外来任务，是这里采用的合并约定。不同来源之间没有足够的信息复原某个假想单进程中玩家操作的先后。

## 机器实体、振动与普通卸载

[MachineEntityProbe](../../src/test/java/imsng/player_to_player/runtime/MachineEntityProbe.java) 记录以下结果。

| 设置 | 实际观察 |
| --- | --- |
| 两排漏斗矿车位于 X=15.4 和 16.6，钻石在 X=16.0，第二排的矿车反向加入 | 第一排西侧吸到钻石，第二排东侧吸到。延后东列进入实体活动表的分支也保持此顺序 |
| 静止金锭经历 39 刻，加入第二个金锭并换主 | 下一刻合成数量为 2 的一叠。真正卸载读回后物品年龄按原版存档保留，实体刻计数重置为 0 |
| 物品落在石面上，移去支撑后立即换主 | 同一检查相位的四件物品都在首刻下落。真实卸载读回后各自使用本地新实体编号的相位 |
| 来源世界时间 100019，给感测体加入传播距离 3 的候选振动 | 接收端游戏时间远小于来源时，第一刻已开始传播，剩余 2 刻 |
| [定时区块适配器](../CHUNK_ADAPTERS.md) 保存剩余 3 刻 | 激活前没有递减。首个演算刻结束剩 2 刻，只收到一次恢复通知，普通重载没有再触发 |

原版基准另在 4 × 4 石面上逐行召唤 16 件零初速度物品，间距两格。全部着地一刻后撤掉支撑，四刻内累计下落 4、8、12、16 件。探针只选择其中同一轮应该下落的相位，以免新分配的数字 ID 恰好让总数正确，同时个别物品已经错刻。

## 下界门和末地门

下界门测试在一刻内登记物品接触，在下一次实体刻前熄灭其中一扇门。独立原版服仍完成已登记的穿越。换主后连续点亮的门和脉冲门均通过。冷下界测试将目标区块的回复延迟约两秒，入口物品等待时其他机器继续执行。搜索区域按原版所需的区块状态准备，等待不会预先放置正式传送门票据。

末地门有两种加载条件。仅有平台准备所需的区块时，[EndMachineProbe](../../src/test/java/imsng/player_to_player/runtime/EndMachineProbe.java) 观测到落沙和物品位于 (100.5, 50, 0.5)，落沙的时间为 1、竖直速度约为 -1.14，物品年龄为 0、水平速度为 1。即时通过、延迟授权、等待中交还再读回三组一致。另一扇门在等待期间被移除，待传送的物品恢复运动。这个延迟分支是分布式环境的处理约定。

额外用临时探针做了两项反向检查。

- 在原版召唤落沙时指定 `DropItem:0b`，入口漏斗保持为空。计算服的即时、延迟和中途交还三组均保留这种行为。落沙正常到达末地，入口没有额外产物。
- 延迟授权时，使用临时服务端玩家对象直接调用物品拾取。普通物品进入背包，等待穿门的物品保留在传送流程中。另将两件普通物品按相同间距放置，实测普通对照合成一叠。待穿门物品和相邻普通物品仍各为一件。没有模拟图形界面或玩家实际移动。

### 入口和出口由不同组加载

[PortalBridgeProbe](../../src/test/java/imsng/player_to_player/metadata/PortalBridgeProbe.java) 的四个场景都由物料触发真实的异组申请冲突。测试不替它注入冲突区块。每个场景都跑两种载荷，一叠 17 份红石粉和同时进门的 64 个满组，共 4096 份。满组可排除原版自动合堆对 UUID 跟踪的影响。

1. **主世界和下界之间的两个方向**分别运行。入口组点燃门，另一组持有出口。申请冲突发生在出口维度。接管后连续观察 12 刻，逐个核对原 UUID、物品类型、数量和传送冷却。总量保持为 17 或 4096，源世界没有同一实体。脉冲门另测熄灭后立刻把入口底座换为漏斗。门已尝试换维而出口未就绪时，漏斗无法额外收走这批物品。
2. **末地接收机**由来源组在主世界 (772, 174, 4) 设置末地门，落沙从正上方以竖直速度 -1.1 下落，红石粉从西侧以水平速度 1 进入。接收组事先持有末地平台的实体演算票。在 (103, 50, 0) 处的石头支撑面上放橡木压力板，南侧接红石灯，东侧两格放黑曜石挡住物品。平台本身仍由原版重建。
3. **末地门下加漏斗**，入口侧再放一台读取漏斗的比较器。落沙碰到门的同时触地，竖直速度变成 0，抵达末地后从静止下落。原版入口侧的着地分支仍生效，漏斗收到 1 个沙子。比较器从第 3 刻开始输出 1。过门的红石粉全部到达目的地。

| 从物料到达末地起 | 无支撑的落沙 | 有漏斗支撑的落沙 | 入口比较器 | 末地压力板 | 末地红石灯 |
| --- | --- | --- | --- | --- | --- |
| 第 1–2 刻 | 已落在 (100, 49, 0) | 下落 | 0 | 关 | 灭 |
| 第 3–6 刻 | 保持 | 下落 | 1 | 开 | 亮 |
| 第 7–22 刻 | 保持 | 已落在 (100, 49, 0) | 1 | 开 | 亮 |
| 第 23–26 刻 | 保持 | 保持 | 1 | 关 | 亮 |
| 第 27–30 刻 | 保持 | 保持 | 1 | 关 | 灭 |

独立原版服与跨组接收端逐刻核对了这 30 刻的物品年龄、位置、数量、沙子、压力板和灯。64 个满组也在同一刻到达，逐个 UUID 和数量相符。第一刻物品的 X 为 101.5，第五刻到达 104.875。与仅准备平台的测试相比，此处出口已有实体演算票，所以到达当刻原版还会执行一次末地实体更新。

## 用原版专用服复现末地基准

在独立的 1.20.4 临时平坦世界执行下列控制台命令。这会改变入口、出口及平台附近的方块。先冻结并取得原版强加载票据，等两侧的 `if loaded` 都成功，再步进 4 刻让初始加载结束。

```text
tick freeze
gamerule doMobSpawning false
forceload add 768 0
execute in minecraft:the_end run forceload add 100 0
execute if loaded 772 174 4 run say ready
execute in minecraft:the_end if loaded 100 50 0 run say ready
tick step 4t
```

等待步进结束后搭建装置。命令里的坐标是原版对照服的绝对坐标。压力板和灯位于平台重建区域以外。

```text
execute in minecraft:the_end run fill 103 49 -1 108 52 1 air
execute in minecraft:the_end run setblock 103 49 0 stone
execute in minecraft:the_end run setblock 103 50 0 oak_pressure_plate
execute in minecraft:the_end run setblock 103 50 1 redstone_lamp
execute in minecraft:the_end run setblock 105 50 0 obsidian
setblock 772 174 4 end_portal
setblock 772 165 4 stone
summon falling_block 772.5 175.0 4.5 {Tags:["sandy"],BlockState:{Name:"minecraft:sand"},Time:0,Motion:[0.0d,-1.1d,0.0d]}
summon item 771.5 174.45 4.5 {Tags:["dust"],Item:{id:"minecraft:redstone",Count:17b},NoGravity:1b,Motion:[1.0d,0.0d,0.0d]}
```

复测入口触地分支时，在搭建入口的 `setblock 772 174 4 end_portal` 之前额外执行以下四行。每刻加读 `data get block 772 173 4 Items` 和 `data get block 772 173 5 OutputSignal`，核对沙子数量和比较器信号。

```text
setblock 772 172 4 stone
setblock 772 172 5 stone
setblock 772 173 4 hopper
setblock 772 173 5 comparator[facing=north]
```

复测批量场景时，从干净的临时世界开始，保留一条落沙召唤命令。将最后一条物品召唤命令改为 `Count:64b`，在同一冻结点连续执行 64 次。下面的 `limit=1` 读数只显示其中一叠，批量核对可用 `execute in minecraft:the_end as @e[tag=dust,distance=0..1000] run data get entity @s Pos` 等命令读取所有实体。

每次执行一次 `tick step 1t`，确认 `time query gametime` 比上次恰好多 1 后，执行下面的读数命令。连续采样 30 刻。

```text
execute in minecraft:the_end run data get entity @e[tag=dust,limit=1,distance=0..1000] Age
execute in minecraft:the_end run data get entity @e[tag=dust,limit=1,distance=0..1000] Pos
execute in minecraft:the_end run data get entity @e[tag=dust,limit=1,distance=0..1000] Item
execute in minecraft:the_end if block 100 49 0 sand run say landed
execute in minecraft:the_end if block 103 50 0 oak_pressure_plate[powered=true] run say powered
execute in minecraft:the_end if block 103 50 1 redstone_lamp[lit=true] run say lit
```

## 正式环境复核

本机使用 Fabric 正式服务端启动器，在独立临时目录安装当前构建的金织、Fabric API 和重映射到 intermediary 的观测模组。逐份比较中心、两台计算服与构建目录中的金织 JAR。额外的启动与取样脚本只在构建目录中运行，下面的仓库命令走 Loom 开发环境。

- 11 个计算服进程覆盖更新边界、末地门、机器实体和基础红石对照。基础机器的 143 项采样均相符。抽查本地 MCA 时没有遗留交接字段。
- 本轮发行版跑了 9 次跨组合并，每次包含 1 个中心进程和 2 个计算进程，分别检查源端和接收端的写权、中心提交记录及机器输出。四组末地测试分别与按文档命令重新生成的原版基准对照，共 120 个游戏刻。
- 另测中心独占无人强加载区块后交回。发行版这轮收到的掉落物实体刻数与原版存档年龄均为 185，四刻运动相位为 2，传送门票据剩余 115 刻。每次等待时长会变，回归比较的是同一实体的两个计数以及有效剩余寿命。
- 从发行版计算端取 16 份实际释放的压缩区块，使用 `7e89b06`、`e427b20` 和本版的区块校验逻辑分别读取。所有样本通过，校验前后 NBT 内容相同。样本含一份 `extraLive`、四条等待末地授权的实体记录和自定义倒计时。此项仅验证格式读取，旧计算端无法复原新增状态。

### 本机换主耗时

表中两列时间分别取旧主的 `freeze_stage phase=authority_retired` 和中心的 `merge_committed total_ms`。前者从确认冻结开始计时，后者从建立本次合并会话开始计时。两个区间有重叠，不能相加。均未包含玩家重连、所有后续区块加载和旧进程停服。

| 场景 | 红石粉份数 | 旧主冻结到交出写权（毫秒） | 中心建立会话到提交（毫秒） |
| --- | ---: | ---: | ---: |
| 末地门下有漏斗 | 4096 | 243 | 382 |
| 末地门下有漏斗 | 17 | 212 | 320 |
| 末地门下无支撑 | 4096 | 137 | 417 |
| 末地门下无支撑 | 17 | 145 | 258 |
| 下界返回主世界 | 4096 | 163 | 289 |
| 下界返回主世界 | 17 | 196 | 339 |
| 主世界进入下界 | 4096 | 133 | 254 |
| 主世界进入下界 | 17 | 183 | 300 |
| 计划刻重号 | — | 194 | 302 |

每次提交涉及 25 列区块数据和 704 列仅交接占用的记录。这是本机回环的一轮观测。另一次开发环境的 4096 份入口漏斗测试中，旧主冻结到交出写权耗时 333 毫秒。公网或大型存档仍需单独测量，300 毫秒不能视为上限。

## 如何复测

本次全量构建启用了计算服、重启、元数据和正式宿主检查。261 个测试类的 1460 项测试均通过，失败、错误和跳过均为 0。另用正式发行环境重跑计算进程和分端环境的 7 项冒烟测试，全部通过。这 7 项是不同运行环境的复测，不计作新增用例。

只复测本文相关装置可使用以下命令。离线模式需要本机已缓存构建依赖。

```powershell
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke --tests "*SplitMonitorProcessSmokeTest.transferWaitsForNeighborChainAndEveryDimensionInTheTick" --tests "*SplitMonitorProcessSmokeTest.machineEntitiesKeepTickOrderAndCrossNetherPortalOnTheSameTick" --tests "*SplitMonitorProcessSmokeTest.fallingSandAndFastItemsWaitForEndPermissionWithoutMissingThePortal"
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 -Pp2pMetadataSmoke --tests "*MetadataProcessSmokeTest.liveMergeKeepsHostAndIncomingRedstoneClocksDistinct" --tests "*MetadataProcessSmokeTest.portalItemTriggersARealMergeWithTheOtherGroupsNetherExit" --tests "*MetadataProcessSmokeTest.returningPortalItemsUseTheOverworldSearchArea" --tests "*MetadataProcessSmokeTest.sandAndItemsDriveAnEndReceiverThroughARealGroupMerge" --tests "*MetadataProcessSmokeTest.landingSandAndSourceComparatorSurviveARealGroupMerge" --tests "*MetadataProcessSmokeTest.centerTicksForcedChunkWithoutPlayersAndReturnsItOnRoleRequest"
```

测试目录中的 `build/split-probe/<时间>/redstone-result.txt`、`build/metadata-smoke/<时间>/machine-result.txt` 和 `build/metadata-smoke/<时间>/idle-result.json` 留存实际观察值。回归断言已写入探针，无需单独启动原版服。以上覆盖指定机器、已授权区块及成功交权。未覆盖任意刷沙机整机、第三方调度器、骑乘树内每个乘客的内存状态或随机事件完全重演。
