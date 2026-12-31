# 金织 1.2.0-beta.2 联测说明

> 当前兼容性修复构建沿用 v15。升级前请阅读[实际适用范围与风险](PROJECT_REVIEW.md)和[分端部署指南](ENVIRONMENT_ROLES.md)。请全员退出，正常关闭进程，备份世界和金织数据后再统一更新。

| 2026-12-31 演算兼容性构建 | 当前文件 |
| --- | --- |
| JAR | `player_to_player-1.2.0-beta.2.jar` |
| SHA-256 | `574d813ac39ededf04ccd92244d2f2900f1f14f6a432a1d2bfa2ce5e3cee3312` |

本次增加[演算兼容策略](SIMULATION_COMPATIBILITY.md)、跨区域设备观察、[通用区块文档](CHUNK_ADAPTERS.md#通用区块文档)和[多文档联合校验](GLOBAL_DATA.md#多份文档的联合约束)。[运行与验证记录](verification/2026-12-31-simulation.md)列出了多组和保守单组的真实结果。版本号沿用 `1.2.0-beta.2`，以本表摘要区分构建。

Java 17 全量构建通过 1,596 项检查，无跳过。另在正式启动器与 25 个计算服附加模组的组合中完成 115 项检查。实机两端跨维度合并时，交权用时 208 ms，包含停服保存的完整冻结为 470 ms。三人设备链测试验证了单人迁出、两人共同迁出和原地合并。

- 新建中心默认开启 `automaticCompatibility`。老配置缺少此项时保持原有策略。显式 `singleComputeGroup=true` 优先。按实际 JAR 审核的可选规则放在中心的 `environment-rules.json` 中，字段为 `simulationScopes`。
- `Protocol.VERSION` 保持 15，既有编号不变。新增可选消息 `SIMULATION_LINKS(122)`，经 `HELLO` 和 `HELLO_ACK` 的 `simulationLinks=1` 协商。机器触发的合并使用 `dependencyFrom`，全局联合校验拒绝返回 `global_invariant`。若两端未协商，仍依靠原有区块冲突机制。
- 公共 Mixin 配置的物理服务端列表增加 `MachineTickerMixin`、`MachineLookupMixin`、`MachineTargetMixin`。它们观察方块实体演算与区块访问，不替换第三方模组逻辑。本轮没有修改金织的 `fabric.mod.json`，其它模组可以使用可选的 `custom.player_to_player:simulation` 声明。
- 原有区块适配器格式与世界日志格式不变。备份时务必保留世界和整个 `player-to-player/`，只复制 MCA 无法恢复全部附加数据。回退需一并恢复旧规则和之前的配套备份。

## 2026-12-31 前一轮混合模组修复

| 2026-12-31 本机联测构建 | 历史文件 |
| --- | --- |
| JAR | `player_to_player-1.2.0-beta.2.jar` |
| SHA-256 | `ca7855c2170c5c605b5dfc115771bbbfa0fb210ec3bd764f50a49098b5bb7fb0` |

详见[普通地形、性能模组和跨组交接实测](verification/2026-12-31-live-server.md)。此构建处理 Lithium 休眠方块实体导致的存档和演算崩溃、VMP 异步登录覆盖传送落点、环境配置误回传、交权时的指令应答和异常停服等待。保留了发现故障时的场景和修复后的实测时间。

Java 17 全量回归 1,570 项全部通过，没有跳过。28 个附加模组的同机实测覆盖旧存档、分离、合并、换主及全服冷启动。视距 6 时两次完整合并冻结为 487 和 506 毫秒。适合先在可信的小型试验服验证，仍会感到切换停顿。

- `fabric.mod.json` 新增 C2ME 的 5 项兼容声明。原有 Lithium 声明和 Mixin 清单不变。请核对运行日志中的实际禁用项，不要只看进程退出码。
- `Protocol.VERSION` 为 15，消息编号不变。指令路由能力升级为 2，支持传送发令人在换组后接收一次文字通知。混用旧客户端时退回原有反馈路径。
- 计算服使用 UTF-8。集成其他模组的共享文档时，可用 [GlobalData.snapshotsIfReady](GLOBAL_DATA.md) 在任期切换时推迟读取。
- [预卸载](CHUNK_JOURNAL.md#区块释放和占用回执)开始时即封住同坐标的普通上行，避免中心先释放占用、再拒绝掺入旧快照的整批区块。对在途写入的等待与最终快照压缩并行，不改变中心的授权检查和存档格式。
- [渲染和计算实例](ENVIRONMENT_RUNTIME.md#运行实例位置)改在 `player-to-player/instances/` 下安装，解决方块小镇将世界目录名中的加号读成空格、入服缺少 9,810 个注册项的问题。原世界名、存档、下载缓存、个人设置、目录锁和退出包不动，无需手动迁移。首次进入会重新生成实例，需预留空间。

## 2026-12-29 的历史构建

| 兼容性修复构建 | 历史文件 |
| --- | --- |
| JAR | `player_to_player-1.2.0-beta.2.jar` |
| SHA-256 | `d8604e387b8b656005467c735da89d8cd4a6f4dcce95377566c757f6b7199be1` |

- 中心可选 `singleComputeGroup`，默认关闭。[单组联测](verification/2026-12-29-single-group.md)说明换主和性能取舍。无人接管要求中心和计算角色的模组清单一致，可将 `simulateWhenEmpty` 设为 `false` 主动停用。
- 中心在多人组异常断主后保留 1.2 秒的退出交接窗口，优先接受有效的最终写回。仅有握手不能获得写权。见[重连与接任实测](verification/2026-12-29-recovery.md)。
- [玩家档案及在线冷却](DURABLE_TICKS.md)保护旧存档和普通重登语义。[世界文档](WORLD_DOCUMENTS.md)仍默认关闭跨组共享，新增标准世界附件热更新保护和只读世界标识核对。
- `Protocol.VERSION` 保持 15，既有消息编号不变。退出重连 HELLO 增加 `exitOnly` 用途标识，握手应答增加可选的 `singleComputeGroup`，成员表增加可选的 `playSession`，玩家 NBT 按需附加 `player_to_player:cooldowns`。游戏内新增仅用于本人进度显示的 S2C 频道 `player_to_player:cooldown_progress` 和用于确认初始地形已到的 C2S 空回执 `player_to_player:terrain_ready`。
- 客户端 Mixin 新增 `LocalPlayerTerrainMixin`，公共端新增 `ItemCooldownsAccess`、`ItemCooldownEntryAccess` 和 `LivingDamageAccess`。第二项允许调整冷却起点。既有 `ServerPlayerMixin` 还会接续原版登录保护。没有改变 `fabric.mod.json`。请复测修改玩家移动、原版冷却表、伤害判定、玩家存档与登录的模组。
- [三人合并](verification/2026-12-29-three.md)中，已断开旧服的副端可以提前通知旧主停服。沿用原消息编号，`MERGE_COMMIT` 为迁移副端增加可选的 `reportDeparture`，`MERGE_PROGRESS` 增加 `source_left` 阶段。最终落地仍单独确认。旧端仅发 `redirected` 时继续等待最终确认。
- [分离和换主的故障复测](verification/2026-12-29-handoff.md)覆盖原版退服时丢失角色通知、Windows 短暂占用安装日志及旧事务回滚。最终构建的[连续 20 轮记录](verification/2026-12-29-three.md#同一世界连续-20-轮)单列了交权、停服、登录和全员落地时间。
- [同种子负载对照](verification/2026-12-29-cost.md)按每个 Java 进程测量了原版专用服、金织中心和计算服的 CPU 时间，另列了统一 JVM 参数下的对照。
- [本次构建和复测命令](PROJECT_REVIEW.md#构建和联测证据)覆盖 1,517 项全量测试、正式启动器与 256 个合成模组、两段 10 分钟的回环压力测试。延长试验和正式启动器复测与原用例有重叠，单独记录。
- 旧世界文档修复包的摘要为 `ef1185c1276fde8f3db327b486cce89cc0f163604ee1d6cc8c44fb48360b674f`，其验证见[早期记录](verification/2026-12-27-world-documents.md)。本次联测见[双端分组、合并与接任](verification/2026-12-29-multiplayer.md)、[原版移动对照](verification/2026-12-29-movement.md)、[生存模式与连续受击](verification/2026-12-29-combat.md)及[珍珠、下界门与冷启动](verification/2026-12-29-portal.md)。

下文原有发行摘要与历史实测仅供早期同名构建对照。文件选择以实际校验值为准。

适用于 Minecraft Java 1.20.4、Java 17 和 Fabric。本次联测使用 Fabric Loader 0.19.3 与 Fabric API 0.97.3+1.20.4。控制协议为 **v15**，中心服、中转服和所有玩家端都要换成同一份 JAR。

联测包 `player_to_player-1.2.0-beta.2-test-kit.zip` 包含单个重映射模组、许可证、联测说明、关联文档、截图及 `SHA256SUMS.txt`。请用[包内校验步骤](FIELD_TEST.md#取得联测包)核对解压内容。

## 安装与回退

1. 等全员正常离线，确认最后一笔退出已提交和清理，正常停服。完整备份世界、隐藏的世界身份标记、`player-to-player/` 和实际使用的 MySQL 表。建议在隔离副本中先完成一次登录、合并、退出与重启。
2. 保留对应版本的 Fabric API，替换旧金织 JAR。不要在同一个 `mods` 目录保留两个版本。各端检查启动日志中 `mode`、`protocol` 和 `jar_sha256`，同名测试包也可能是不同构建。
3. 已有配置无需重建。首次建议按默认值运行，再按需要开启中心的 `durableTickCommits`。开启前确认组内玩家互相信任，选定的备用端会收到同组玩家存档。世界主机性能、磁盘和控制连接延迟都会影响每秒可确认的模拟步数。
4. 首次严格提交写入类型 7 日志后，不能用 v14 打开，关闭选项也不会把日志改回旧格式。回退时恢复同一时刻的整套备份。见[日志恢复](CHUNK_JOURNAL.md)和[世界元数据](WORLD_METADATA.md)。

## 改动

| 范围 | 可验证的行为 |
|---|---|
| 登录和退出 | 启用原版认证的中心核对物理服登录档案，旧主退出重连只可完成退出和必要的元数据操作。相邻冷启动重查落点。同一主端快速重建时撤销旧组报告。失联时先停止模拟，旧主只保留本机核对文件 |
| 连通性 | 直连中途失效时经加密备用路径补包，双向复查后切换。首次走中转也要核验对端公钥。见[已建立的连接换路和纯中转测试](verification/2026-12-27-live-relay.md) |
| 区块释放 | 同一连接的多项最终写回可以共享刷盘，仍按每次授权和每个操作号确认。冻结后可并行采集区块并等待最后的普通上行 |
| 玩家和世界状态 | [逐刻提交](DURABLE_TICKS.md)把当帧玩家和已采集完整区块共同持久化。玩家进度与统计随档交接，原版临时物品在严格模式下可恢复 |
| 备用与换主 | 选定副端通过可靠链路接收连续帧，在预热计算进程或客户端内存中应用。晋升时用中心当前数据核对候选。过期、缺失或内容不符的列重新向中心申请 |
| 大视距采集 | 计算服对单值区段保留原版格式，独立快照只测量一次大小。逐刻模式在大型帧下并行计算有序 NBT 摘要，再按固定顺序组帧 |
| 接管启动 | 新主可提前请求动态存档发布，仍等待在途写入和环境校验。旧副本在后台回收，目录锁保留到清理任务和旧进程都结束 |
| 合并耗时 | 主线程采集可及时唤醒，小帧合并传输。已退休写者在原版保存完成后可并行回收进程和登录新主，目录复用仍等旧进程真正退出 |
| 模组与原版逻辑 | [全局模组文档](GLOBAL_DATA.md)可单份或整批按版本提交。[区块适配器](CHUNK_ADAPTERS.md)保留分区状态。[自然生成限额](GLOBAL_SPAWNING.md)按维度和类别计算。[红石时序](REDSTONE_TRANSFERS.md)保留同源队列顺序 |
| 诊断 | 经认证的权限等级至少为 2 的管理员可在组内输入 `/p2p`。[面板截图](verification/2026-12-26-monitor-frames.png)中的中心确认和副本采样时间点不同。发行包还提供[离线汇总工具](FIELD_TEST.md) |

### 关键配置

| 配置 | 默认值 | 作用 |
|---|---:|---|
| `requirePlayBindingOffline` | `false` | 离线中心可显式要求原版登录姓名和 UUID 匹配。原版已开启认证的中心自动核对 |
| `p2pDirectFallback` | `true` | 中心和两端允许中转时，打洞成功后仍可使用同一可靠流的备用路径 |
| `p2pRelayUpgrade` | `true` | 最初只能中转时后台尝试直连。已成功升级的 UDP 端口中断后，允许在 90 秒内重新验证 |
| `durableTickCommits` | `false` | 中心控制本次会话的逐刻模式。关闭时保留普通异步上行 |
| `coordinateNaturalSpawns` | `true` | 中心协调多个计算组的原版自然生成额度 |
| `automaticPrimaryRecovery` | `true` | 中心和成员均允许时，按确认落点和玩家档案尝试异常接管 |
| `standbyCacheMiB` | 32 | 本机备用缓存上限，设为 0 停收 |
| `standbyUploadKiBPerSecond` | 256 | 本机备用流发送上限，设为 0 停发 |
| `workerPrewarmMinFreeBytes` | 4 GiB | 启动副端预热进程的本机空闲内存门槛，设为 0 禁用 |
| `prestageMergeCheckpoints` | `true` | 在普通合并冻结前预存候选区块 |

### 兼容性

新增控制消息 `TICK_COMMIT(119)`。v15 还涉及 HELLO 协商、状态报告与权限、全局文档协议、备用流、计算服内部预同步分帧和监控字段。玩家保存增加 `player_to_player:pending_items` 和 `player_to_player:progress`。旧档首次读取时按 UUID 导入独立进度与统计文件，随后这类文件不再进入公共环境清单。历史环境快照可能重新生成。动态文件及排除项见[环境说明](ENVIRONMENT_RUNTIME.md)。

[正式登录](CONTROL_LOGIN.md)在原版 PLAY 和 HELLO 中使用同一次配对值。退出重连凭据只保留在内存中。断线超过 90 秒、被新登录替换或中心重启后，旧连接不能凭旧配对恢复写权。中心无法确认退出时，应保留本地退出包并核对最后提交。离线兼容模式允许自报身份，请限制控制端口来源。配对不提供控制 TCP 的加密，也不能证明组内主机诚实执行逻辑。

`P2P_KEY_REPORT` 增加公钥附件，`P2P_RESULT` 协商备用路径，`P2P_USE_RELAY` 提供独立的 `relayContext`、对端公钥和指纹。缺少有效材料会拒绝连接。低层 `RelayClient` 的公开构造器现要求传入 `SessionCrypto`，直接依赖旧构造器的扩展需要重新编译和适配。正式使用时所有端必须更新至同一构建。

公共 Mixin 清单增加 `CommittedUpdateMixin`、`DurableInputMixin`、`LevelChunkTicksMixin`、`LevelClockAccess`、`NaturalSpawnerMixin`、`SpawnStateMixin`、`PlayerAdvancementsMixin`、`PlayerStatsMixin` 和 `PalettedContainerMixin`。已有玩家、区块和停服注入点也有变更。`PalettedContainerMixin` 只优化受管服主线程创建快照及交权停服存盘时的原版单值区段，未命中注入点或检测到自定义容器、多值区段时使用原版路径。`fabric.mod.json` 模板及客户端 Mixin 清单没有变化。

## 验证边界

- [本机实测](verification/2026-12-26-v15-local.md)涵盖两个图形客户端、主动换主、异常断主、落后 91 帧的候选、进度和物品、模拟 UDP 故障以及中转。256 个合成模组的双端实验另有[分离时的面板截图](verification/2026-12-27-monitor-bulk.png)。未使用异地公网节点和真实生产数据库。
- [合并分项](verification/2026-12-26-v15-merge.md)区分尾部确认、写权交还、完整冻结和重新可玩。测试中的 300 ms 目标按旧服完整冻结计算，不能保证任意机器、整合包或磁盘负载下达标。
- [存档全量核对](verification/2026-12-26-v15-local.md#停服后的全量核对)按地形、普通实体和兴趣点三类文件逐项对照 4,248 列。另有[非空工作站和实体](verification/2026-12-26-v15-local.md#非空兴趣点和实体随组交接)的写入、交接、冷启动、移除和再次启动验证。
- [视距 6 双端对照](verification/2026-12-27-v15-view6.md)保留各阶段所有轮次，另列出逐刻采集、压缩编码和原版存盘的验证方法。
- [回环长测](verification/2026-12-26-v15-soak.md)按合成玩家和真实控制连接计数。512 个合成模组验证加载规模和恢复，真实整合包的自定义存储、Mixin、性能和玩法仍需要[异地联测](FIELD_TEST.md)。
- 备用进程在正式授权前只应用状态，不打开正式世界或重复执行模组逻辑。恢复边界为中心已确认的数据。客户端预测、未提交的最后修改、任意外部副作用和跨全世界同一时刻回滚不在保证范围内。
- [运行诊断](TEST_LOGS.md)和[一致性说明](CONSISTENCY.md)列出了故障证据、恢复顺序和其他限制。

## 复查构建

```powershell
.\gradlew.bat test --rerun build --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke -Pp2pRestartSmoke -Pp2pMetadataSmoke
```

本次全量构建耗时 11 分 21 秒。250 个测试套件共 1,371 项，失败、错误及跳过均为 0。其中实际启动计算服、分离及元数据进程的三个冒烟测试套件分别执行了 6、5、3 项。512 个合成模组的规模测试和连续负载另外执行。使用 `.\gradlew.bat testKit` 可以从当前版本的重映射文件生成联测包。只有包内实际 JAR 的校验值与本页一致时，才可将本次实测结果与该文件对应。

| 发行文件信息 | 值 |
|---|---|
| 文件 | `player_to_player-1.2.0-beta.2.jar` |
| 字节数 | 2,185,039 |
| SHA-256 | `b0b51efbf20cdf13beab8f7ea9fbcc889137bab73fd8b400c74c99ceff2fab8e` |
| 类与配置 | 764 个项目类，Java 字节码版本 61。两份 Mixin 配置中的类均可找到 |

本表校验值对应本次重映射产物。复测前从压缩包解出 JAR，核对每个节点实际加载的文件。历史验证记录使用过同版本号的阶段构建，请按各记录中的时间、条件或摘要前缀区分。

### 怎样解读切换时长

下表汇总两名图形客户端、256 个合成模组、已生成地形、中心兼任加密中转和预热命中的本机测试。时长单位为毫秒，每格为 P50 / P95 / 最大值，采用最近秩。分离、合并分别从各自的起点计时。

| 视距与方式 | 轮次 | 分离冻结 | 合并冻结 | 交还写权 | 分离至可玩 | 合并至可玩 | 合并低于 300 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 3，逐刻 | 20 | 187 / 239 / 241 | 247 / 316 / 317 | 71 / 82 / 85 | 5221 / 5382 / 5385 | 1357 / 1651 / 1662 | 17 / 20 |
| 6，逐刻 | 8 | 193 / 308 / 308 | 300 / 399 / 399 | 109 / 221 / 221 | 5264 / 5605 / 5605 | 1962 / 2176 / 2176 | 3 / 8 |
| 6，异步 | 4 | 251 / 353 / 353 | 346 / 390 / 390 | 142 / 175 / 175 | 5042 / 5429 / 5429 | 1911 / 2020 / 2020 | 0 / 4 |

前两行使用本版 JAR。最后一行使用 `83ed9d03f3b7`，当时尚未并行计算逐刻摘要。异步模式默认开启，逐刻模式需在中心显式选择。两种模式的恢复边界和后台工作量不同。样本量、磁盘和并行负载也会影响结果，不能仅凭这三行比较两种模式的性能。

- 300 ms 目标按旧服完整冻结严格小于 300 ms 统计。视距 3 时 20 次分离均达标，17 次合并达标。三次较慢的合并用时 316、303 和 317 ms，交还写权为 85、82 和 71 ms。参见[全部轮次和停服分项](verification/2026-12-26-v15-local.md#b0b51efbf20c-构建的-20-轮连续往返)。
- 视距 6 时，逐刻模式 8 次分离有 7 次达标，合并有 3 次达标。两名玩家稳定同组采集 323 列时，97 秒内得到中心确认的模拟步数为 1,900。另一次独立的主端异常退出在 5,203 ms 后重新可玩，副本激活帧与旧主最后确认帧一致。参见[视距 6 原始记录和恢复检查](verification/2026-12-27-v15-view6.md)。
- 玩家重新可玩还要等待计算服启动或切换连接、登录和地形加载。旧服交还写权后仍要完成本地保存。额外延迟下，历史测试的完整合并冻结曾达到 1,058 ms。详见[各阶段定义和不同负载](verification/2026-12-26-v15-merge.md#计时边界)。
