# 金织 1.2.0-beta.1

适用于 Minecraft Java 1.20.4、Fabric 和 Java 17。建议先在测试世界验证目标整合包和网络。

## 升级前必读

1. 等所有玩家正常离线，确认最后一笔退出已提交并清理，正常停服。备份整个世界和 `player-to-player/`，包括隐藏的世界标记。使用 MySQL 时一并备份对应表。
2. 中心服、中转服和玩家端统一替换为同一发行 JAR。使用 `player_to_player-1.2.0-beta.1.jar`，保留相应的 Fabric API。确认环境清单内主、副角色使用相同版本。
3. 有意延后日志格式迁移时，首次启动前在中心总配置中设置 `chunkJournalSegmentMiB` 为 0。默认达到 64 MiB 后后台整理。一旦首次封段成功，旧程序无法读取新目录。此时回退须恢复升级前的整套备份。详见[区块日志与恢复](CHUNK_JOURNAL.md)。
4. 启动后检查中心、计算服和中转日志。两人先在同一区域登录，再测试远离后分组、重新靠近合并、主端退出和正常重进。建议使用已知数量的箱子物品和各自背包作对照。

## 本版进展

| 阶段 | 已交付 | 仍需注意 |
|---|---|---|
| P0 写回与存档 | 玩家上传序号跨计算进程保持有效，按成员任期校验。修复区块中间写入丢回执后恢复原值的漏传。增加封段、归并和恢复前检查 | 需保留最新区块和历史幂等回执，存储仍会增长。详见[写回和存储验证](verification/2026-12-26-storage.md) |
| P1 接管与合并 | 不同玩家最多四路并行写回。断主可基于中心确认的玩家和落点接管。单组选择一个备用端预取，支持预热和时间校正。合并可提前暂存并校验最终态 | 备用端保留压缩副本，尚无全服逐 Tick 影子重放。未确认的最后修改可能丢失。完整冻结未稳定达到 300 ms |
| P2 调度与兼容 | 根据可用内存、计算服 Tick、写入积压和控制往返耗时调整选主。跨组查询显式强加载票据。提供[第三方区块数据接口](CHUNK_ADAPTERS.md) | 两组直接合并时仍从正在运行的两名主客户端中选接管人。仅顶层 `/forceload query` 及其坐标形式使用新查询。全局刷怪上限、第三方票据和跨组数据库事务不在本版保证内 |
| P3 管理工具 | 组世界中输入 `/p2p`，查看分组、区块地图、负载、待写入样本、冲突与交接状态 | 只读。要求原版登录与控制会话配对且权限等级至少为 2。图中通道数可能包括预同步和备用连接 |

## 管理员配置

| 参数 | 默认值 | 作用 |
|---|---:|---|
| `automaticPrimaryRecovery` | `true` | 中心服与玩家端共同启用异常接管，中心仍要检查成员、存档和落点 |
| `workerPrewarmMinFreeBytes` | 4 GiB | 副端有足够物理内存时提前启动等待授权的计算进程，设为 0 关闭 |
| `standbyCacheMiB` | 32 | 本机接收的只读区块缓存容量，设为 0 停止接收 |
| `standbyUploadKiBPerSecond` | 256 | 主端备用复制的发送限速，设为 0 停止发送 |
| `prestageMergeCheckpoints` | `true` | 允许在冻结前发送候选数据，中心与玩家端可关闭。带宽较快时收益会变小 |
| `primaryScoreMarginPercent` | 15 | 减少分数接近时的主动换主。断主时在门槛内优先预热进程和已有副本 |
| `chunkJournalSegmentMiB` | 64 | 中心活动日志的封段门槛，不限制总磁盘占用 |

## 协议与兼容

控制协议从 v13 升至 **v14**。新增 `FORCELOAD_QUERY(117)` 和 `MONITOR_SNAPSHOT(118)`，新增 Fabric 玩家登录配对通道 `player_to_player:monitor_login`。合并预同步流新增 `CHUNK_CLOCKS(9)`，用于同时校正根节点保存时刻和居住时间。计算服随原有区块状态保留版本化模组字段。未修改 Mixin 声明和 `fabric.mod.json` 模板，构建版本由 `gradle.properties` 传入。

## 如何验收

在 Windows 上用仓库的 Gradle Wrapper。第一条在 Java 17 下运行全套检查和多进程测试。第二条可选，验证真实的 Fabric 发行启动器。把尖括号内的内容替换为独立测试服根目录。测试从该目录复制启动器、游戏依赖和 Fabric API，使用本次构建的模组，另建临时世界。

```powershell
.\gradlew.bat test --rerun build -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke -Pp2pRestartSmoke -Pp2pMetadataSmoke
.\gradlew.bat test build "-Pp2pWorkerProductionEnvironment=<测试服根目录>" --tests "*WorkerProcessSmokeTest" --tests "*RuntimeLaunchCommandTest" --tests "*RuntimeInstallationTest"
```

查看 `build/reports/tests/test/index.html`。同一目录的报告随后会被新一轮测试替换。实机切换时，`checkpoint_reuse` 是合并前暂存复用量，`standby_reuse` 是备用副本复用量，`phase=playable` 才表示客户端可操控。

## 本地验证结果

2026 年 12 月 26 日，Windows，Java 17。使用提交 `b3e51b0` 的代码重新执行第一条完整构建命令并额外使用 `--offline`，耗时 11 分 58 秒，221 套测试中 1,245 项通过，零跳过、零失败、零错误。包含 3 项跨服元数据、5 项分离和重生、6 项计算进程生命周期以及 8 项重启助手测试。

使用同一份 JAR、隔离测试服的 Fabric 发行启动器和 Java 17 执行第二条命令，耗时 2 分 46 秒，30 项通过，无跳过。这些场景与全量回归部分重叠。另已编译[适配器文档](CHUNK_ADAPTERS.md)中的完整 Java 示例。

重映射 JAR 大小为 1,940,943 字节。本次产物的 SHA-256 为 `9d6aa4550c9f67f92b359564189fbb24cdeaf82d1404d2452c1cbbfa9aed0d44`。已核对版本、归档校验、两份 Mixin 清单与模组内 660 个类的 Java 17 目标版本。

本版第五轮中转实测只发出一条跨组传送指令，2,604 ms 收到成功回执。合并暂存复用 115 / 121 列，冻结至尾部确认 470 ms，旧服完整冻结 1,055 ms，从合并计划到旧主恢复可玩 3,222 ms。这些指标起止不同，不能直接相加。停服后独立读取日志和原版 MCA 核对两个箱子，完整方块实体 NBT 一致。

## 验证资料

- [实机中转、模拟映射下的 UDP 直连、异常断主、跨组强加载与重启](verification/2026-12-26-live.md)
- [接管的必要条件、选主及时间校正](verification/2026-12-26-primary-recovery.md)
- [合并快照回放与带宽对照](verification/2026-12-26-merge-prestage.md)
- [监控预览](verification/2026-12-26-monitor.png)、[小窗口预览](verification/2026-12-26-monitor-compact.png)和[两组实机画面](verification/2026-12-26-monitor-live.png)
- [日志位置与阶段耗时](TEST_LOGS.md)和[联机一致性的已知边界](CONSISTENCY.md)

测试在本机独立进程和隔离存档中运行。尚未验证公网复杂 NAT、真实 MySQL、物理断电、大型整合包与跨日负载，不建议直接替换唯一生产存档。
