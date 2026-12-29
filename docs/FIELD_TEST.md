# v15 异地联测步骤

此方案供已获授权的独立测试节点使用。本阶段[已有结果](verification/2026-12-26-v15-local.md)来自单机隔离环境。真实公网、运营商 NAT 和目标整合包的数据需要分开记录。

## 取得联测包

在项目根目录使用 `.\gradlew.bat build testKit`。压缩包位于 `build/distributions/player_to_player-1.2.0-beta.2-test-kit.zip`。在独立目录解压，先阅读 `README.txt` 和 [本版说明](RELEASE-1.2.0-beta.2.md)。将实际 JAR 的 SHA-256 与组织者提供的值核对，在每个参与节点重复此步骤。可用 PowerShell 检查解压后所有文件是否与包内清单一致。

```powershell
Get-Content -LiteralPath .\SHA256SUMS.txt -Encoding UTF8 | ForEach-Object {
    $hash, $file = $_ -split '  ', 2
    $actual = (Get-FileHash -Algorithm SHA256 -LiteralPath $file -ErrorAction Stop).Hash
    if ($actual -ne $hash) { throw "校验失败 $file" }
}
```

包内校验清单用于发现损坏或混包。请从可信渠道单独核对组织者给出的摘要。自建版本与发行记录不同会在包内注明，仍需按本页重新收集验证数据。

## 准备

1. 将中心、可选的独立中转、至少两台不同网络的客户端都升级到同一份 v15 JAR。记下 Java、Fabric Loader、Fabric API、模组版本、JAR SHA-256、游戏视距与模拟距离。给每台机器取一个代号。
2. 新建测试世界或使用脱敏副本。备份世界、`player-to-player/` 和相关数据库表。中心保留真实登录验证，只让受信成员连接。核对[物理服登录配对](CONTROL_LOGIN.md)的 `play_bound` 事件，离线兼容模式需单独标明。先核对环境清单及排除项，不分发账号、密钥、日志、权限表或数据库文件。只给测试成员临时管理权限。
3. 使用已批准的游戏、控制和中转入口。按部署配置检查 `controlPort`、`relayPort`、`serverActsAsRelay` 和 `relayServerAddress`。不要公开本机计算服的端口。记录各节点的时区和钟差，统一轮次起止时间。传输原始日志前先脱敏。
4. 先用默认配置建立对照。再正常停服，在中心设 `durableTickCommits=true` 后重启，客户端保持 `automaticPrimaryRecovery=true`。分别记录 `standbyCacheMiB`、`standbyUploadKiBPerSecond`、`workerPrewarmMinFreeBytes`。为一次失败留够备份和回退时间。

## 分组实验

每轮只改变一个条件。分别标记每次连接的探测结果、实际传输、是否预热、玩家数、完整区块数、未决写入、CPU、剩余内存、网络往返时间和上下行预算。不要把 NAT 分类推断当作直连成功证据。

| 实验 | 操作 | 应核对的现象 |
|---|---|---|
| IPv4 直连 | 两个宽带网络分别担任主端，再交换方向 | 同一会话的 `punch_ready`、`verified`、`channel_open` 和实际游戏数据。游戏与备用流分别记录 |
| 双栈 | 保持 `p2pIpv6` 开启，换用有原生 IPv6 的节点，再对照关闭后的路线 | 核对实际 `family` 及最终传输。没有 IPv6 能力的节点不得计作 IPv6 成功 |
| 运营商共享出口或移动网络 | 使用独立测试网络上的热点成员，双方各主动加入一次 | 记录探测失败、`relay_ready`、是否发生 `upgrade_direct` 或 `upgrade_fallback`，核对能否完成实际交互 |
| 仅中转 | 在测试网络的隔离策略中仅禁用测试节点间 UDP，保留控制和中转通路。分别使用中心兼任和独立中转 | 两条流均经中转，备用副本数量继续变化。恢复 UDP 后另测重新建链和升级 |
| 直连中途失效 | 中心与两端均保留 `p2pDirectFallback=true`，准备中转。先核对双方已直连并有 `direct_backup_ready`，再只中断已建立的测试 UDP 流。依次试单向、双向、只恢复小包、完全恢复 | 在游戏内改一件物品并由另一端核对，检查同一会话的 `direct_fallback`、`direct_restored`、副本进度。检查期间没有第二次登录、通道替换或重复交付。另做一端关闭开关的对照 |
| 带宽与时延 | 使用测试网络已有的限速能力，逐级增加延迟、抖动、少量丢包，再限制主端上行 | 观察 `tick_confirmed`、`standby_tick`、`shadow_applied`、`tick_mode_end`，记录主动暂停、吞吐和可玩性。一次只对一种通道施加条件 |
| 角色变更 | 两名玩家相邻冷启动，向不同区域移动，等待分离，再相互靠近。单独重复跨维度、传送和边界电路 | 中心只有一位写者。以中心提交和实际重新可玩为准。校验命令只执行一次、区块在授权前不可进入 |
| 退出中断 | 在站点的隔离测试环境中，仅于 `exit_protected` 之后断开一次合成主端的控制连接，原版登录的中心保持运行 | 对照 `play_bound exit_only=true`、`exit_reconnected` 与退出事务号。若已转本地隔离，保留退出包和中心最后确认点供复核 |
| 正常退出与异常掉线 | 使用测试账号在背包、箱子、机器各写入唯一标记。先正常退出，再用新的测试存档断开主端。另做备用链路落后时断主的对照 | 在中心核对 `recovery_prepare`、`recovery_committed`，在新主核对 `shadow_activated`、`shadow_restore` 与 `phase=playable`。旧主重进后也要核对总量，旧退出包不能覆盖新状态 |
| 取消与重连 | 在快照、尾部确认之前分别取消本次测试交接。另测控制连接断开 | 未提交不得换主，控制不确定时停止演算。单独中转中断不能授权第二名写者 |
| 目标整合包 | 仅安装明确授权的测试清单，在同一存档副本做无 P2P、默认模式、严格模式对照 | 同时核对 Loader 实际加载清单、内置数据包顺序、配置、机器、跨列红石、区块附加状态和全局数据。通过启动不能替代玩法验证 |

建议各网络组合至少 20 次角色切换，保留最慢一轮。分别统计首次加入、分离、普通合并、断主恢复，分开记录冷启动、预热和纯中转。记录 8 小时及以上持续运行期间的常驻内存、GC 停顿、有效模拟频率、网络重试、日志增长和封段。退出后正常重启中心，对照 WAL 恢复和原版地形、实体、兴趣点及玩家文件。出现双写、已确认物品丢失或重复时停止复用该测试世界并保留同一时刻的副本。

## 本机生成可分享的指标

JAR 自带 Java 17 命令行工具。它只读指定的普通日志或 gzip 轮转日志，无需启动游戏或连接中心。文件名按各节点的实际路径替换。每个节点可以分别执行，输出不带玩家名、地址、目录和原始异常。不要把带原始日志的工作目录发到群里。

```powershell
java -cp .\mods\player_to_player-1.2.0-beta.2.jar imsng.player_to_player.tools.TrialReport --window=18:00:00-19:00:00 ".\logs\latest.log" "<该世界目录>\runtime\worker-console.log"
```

- `--window` 可省略。按日志行首的本地 `[HH:mm:ss]` 左闭右开筛选，支持如 `23:40:00-00:10:00` 的跨午夜范围。按时分秒过滤没有日期选择功能，输入文件应只含目标日期和轮次。未带时间的诊断行计入 `skipped_no_clock`。
- `direct_backup_ready` 只代表这一端已经登记备用路径。偶发丢包可以通过中转重传并沿原路返回 ACK，整条连接仍走直连。确认 UDP 失效后才计入 `direct_fallback`。首次走中转后升级的连接使用 `upgrade_direct` 与 `upgrade_fallback`，两类事件应分开统计。若此时中转重启，观察 `upgrade_relay_ready`。初次探测未成功时关注 `upgrade_unconfirmed`，已经验证过的端口失效后关注 `upgrade_expired`。见[独立中转实验](verification/2026-12-27-live-relay.md#已升级路径的二次中断与恢复)。
- 每份日志只输入一次，不混用同一内容的转存文件。每个文件独立匹配起止点。若一次交接恰跨轮转边界，请在本机核对原始时间线。缺少收尾的退休记录单列为 `incomplete_retirement`。无样本的耗时项不输出。
- `merge_tail_ms` 从预同步冻结开始算到尾部确认，以同一预同步 ID 的两条毫秒记录相减。`merge_authority_retired_ms` 截止旧主交还写权。`merge_freeze_ms` 只统计含 `authority_retired` 且有 `freeze.total_ms` 的完整旧服冻结，含原版停服。`under_300` 统计严格小于 300 毫秒的样本。
- 旧主收到合并提交后到获准停服的间隔记作 `merge_source_wait_ms`，来自旧主游戏端的 `source_drained`。中心的 `merge_source_released` 统计停服许可次数，首次超时后发出的许可在原始日志里标为 `forced=true`。中心的 `merge_all_arrived_ms` 从合并计划开始，截止旧主及仍在线的迁移副端都已确认。未完整结束的等待另计 `merge_drain_incomplete`。两项时间均与其他指标重叠。对照见[多人组交权记录](verification/2026-12-29-three.md)。
- 采集过程提供完整分项时，`merge_frozen_validation_ms` 是冻结后进入主线程核验的时间，`merge_frozen_columns_ms` 包含旧增量和最终区块采集、压缩及暂存。普通上行回执与采集重叠，`merge_upload_wait_ms` 只计采集结束后的剩余等待。`merge_final_stage_ms` 包含玩家最终数据与检查点尾部，`merge_peer_ack_ms` 为随后等待对端确认的耗时。
- 分离冻结从原主的 `runtime/worker-console.log` 读取。只有同一份日志中 `freeze_stage phase=split_commit` 后的完整 `freeze.total_ms` 才进入 `split_freeze_ms`。回滚和正常停服不计入。汇总合并与分离时，加入两台计算服日志和实际发生角色切换的客户端日志，中心日志只传一次。
- `relay_sealed` 只统计明确带有 `sealed=true` 的首次中转就绪事件。它的单位是各端的事件数，不能直接当成独立会话数。
- 对完整且顺序正确的旧主停服日志，`merge_retired_to_players_ms` 从交还写权计到保存并移除玩家，`merge_vanilla_drain_ms` 计到卸载结束，`merge_vanilla_save_ms` 计到整批保存返回，`merge_vanilla_close_ms` 计到冻结结束。四项均为相邻标记之差，已计入 `merge_after_retirement_ms`。旧日志缺少分项时只报告已有的总时长。若卸载期间实际记录了地形写入，还会汇总 `merge_unload_writes`，单位为调用次数。
- `worker_cache_cleanup_ms` 是新计算服已通过权限与元数据确认后，后台回收上一代安装目录的耗时。它可以与登录重叠。目录锁释放仍需等旧进程退出和清理任务结束。
- `*_playable_ms` 来自客户端对应流程起点到重新可玩。`worker_ready_ms` 截止计算实例就绪。`sampled_tick_ack_ms` 只覆盖实际输出日志的确认样本。以上指标相互重叠，不相加。
- `p50` 和 `p95` 按最近秩法取值，保留最大值和样本数。事件字段为日志出现次数，同一操作在多端出现会分别计数。此工具只作诊断，不能代替状态核对或用作审计凭证。

### 建议回传的记录

| 轮次 | 节点代号及网络类型 | 版本与配置差异 | 角色与通道 | 完整冻结 P50 / P95 / 最大值 | 可玩 P95 | 背包和世界核对 | 失败及恢复 |
|---|---|---|---|---|---|---|---|
| 待联测 |  |  |  |  |  |  |  |

完成后撤销临时权限、恢复测试网络策略并正常停服。回退程序版本时恢复升级前同一时刻的整套备份，避免用旧程序打开含新日志格式的目录。
