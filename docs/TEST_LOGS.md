# 联机测试日志指南

使用默认日志级别即可。开始时在各端搜索 `[P2P-DIAG] event=startup`，核对 `mode`、`protocol` 和 `jar_sha256`。同版本号的测试包也可能不同。开发目录会显示 `development`，无法识别来源时显示 `unavailable`。

## 复现后先保存日志

记下故障发生时间、时区、各玩家当时的角色和操作顺序。**在下次启动前**分机器、分轮次复制下表中的文件。若已重启，同时保留覆盖故障时间的轮转日志。崩溃时附上同一时段的 `crash-reports` 报告。

| 位置 | 要保留的文件 |
| --- | --- |
| 中心服、独立中转服、每个玩家最初启动的游戏目录 | 各自的 `logs/latest.log` |
| 经环境预检重启的客户端 | 安装目录下 `client-runtime/<实例>/game/logs/latest.log`，保留故障前后两次启动的记录 |
| 本轮当过主端的每台电脑 | 世界目录下 `runtime/worker-console.log` 和安装目录下 `runtime/primary/logs/latest.log` |
| 中心服收到的计算进程日志副本 | `player-to-player/logs/<玩家名>-latest.log`，可辅助补缺 |

世界目录默认在最初游戏目录的 `player-to-player/<服务器地址>+<世界名>/`。[安装目录](ENVIRONMENT_RUNTIME.md#运行实例位置)在 `player-to-player/instances/<转义后的世界目录名>/`。旧版两处目录相同。控制台文件会追加多次启动记录，可按 `worker_spawn` 中的 `pid` 和 `runtime` 找到对应的子进程。中心服副本首次约 10 秒后上传，此后约每 30 秒更新，短会话和退出尾部可能缺失。

只分享排查需要的文件。原版、其他模组和异常堆栈可能包含地址、本机路径、聊天内容或账号信息。对外发送前请脱敏，保留同一标识在不同日志中的对应关系。请勿打包整个运行目录、配置文件、存档或 `session-*.json`。

## 从现象定位

可在单个实例目录中用 PowerShell 快速筛选。保留原日志以便回看异常堆栈和事件前后文。

```powershell
Select-String -LiteralPath .\logs\latest.log -SimpleMatch '[P2P-DIAG]'
Select-String -LiteralPath .\logs\latest.log -Pattern 'WARN|ERROR|Exception|timeout|failed|rejected' -Context 2,5
```

| 现象 | 优先查看的事件和字段 |
| --- | --- |
| 环境下载或重启后卡住 | 从 `preflight_begin` 查到 `preflight_snapshot`、`preflight_installed`。重启前后用 `chain`、`task` 对照 `restart_committed` 和 `restart_client_started`。 |
| 选主与预期不同 | 中心服 `hello_accepted` 的 `score`、`free_mib`、`min_mib`、`eligible` 是握手时的上报和内存判定。用 `peer` 找 `role_assigned` 或 `handoff_elected`。 |
| 登录失败、黑屏或掉线 | 先查 `worker_spawn` 到 `worker_ready`，再查 `group_joined` 和 `phase=playable`。后者表示已退出加载界面且脚下区块可用。若出现 `disconnect_before_join` 或 `disconnect_before_playable`，查看同时段两端的游戏日志。 |
| 无法直连或网络卡顿 | 从 `broker_match` 的 `session` 查 `punch_ready` 或 `punch_timeout`、`broker_relay`、`relay_ready`。检查 `channel_stall`、`tunnel_end` 和 `channel_close`。关闭时未确认的 `pending` 可能包含 FIN。 |
| 空白区块或模拟暂停 | 计算进程中查 `chunk_blocked` 的 `blocking_group` 和 `mergeable`，以及 `chunk_claim_failed`、`chunk_fetch_failed`、`chunk_decode_failed`。对照 `metadata_resync` 到 `metadata_acked` 的任期和版本。 |
| 确认原版登录配对 | 仅在中心启用配对时记录 `play_bound`。正常登录为 `exit_only=false`。退出重连查 `exit_only=true` 及 `exit_reconnected`，不能把它算成一次新玩家进入。详见[控制连接配对](CONTROL_LOGIN.md)。 |
| 排查直连后换路 | `direct_backup_ready` 代表本端的备用路径就绪。对照同一会话的 `direct_fallback` 和 `direct_restored`。一开始就走中转时，双方应有同号的 `relay_ready` 和 `sealed=true`。升级直连后，中转重启再登记查 `upgrade_relay_ready`，旧 UDP 端口复查结束查 `upgrade_expired`。缺少指纹看 `missing_identity`，缺少公钥看 `relay_key_unavailable`。 |
| 合并、分离或主端退出卡住 | 用同一 UUID 搜索 `tx`、`shutdownId` 和计时日志的 `id`，查 `merge_*`、`split_*`、`exit_*`、`handoff_*`。中心服发出 `redirect_sent` 后，再到留服客户端确认实际登录和可玩时间。 |

## 断主、预同步与存储

- 断主时先看中心的 `recovery_prepare` 和 `recovery_committed`。客户端可能先记录 `secondary_wait_center`。确定实际恢复时间请看同一事务的 `workflow=primary_lost` 和 `phase=playable`。没有足够的玩家与落点证明时，中心保留原有的断连恢复路径。
- v15 可以直接用发行 JAR 生成[只含汇总数字的联测报告](FIELD_TEST.md#本机生成可分享的指标)。在计算服查看 `worker_init` 里的 `processors` 和 `max_heap_mib`。不要用启动器或渲染端的参数推算实际计算服资源。
- 严格模式查看 `tick_confirmed` 和 `tick_mode_end`。出现 `tick_commit_failed` 时先核对中心的写入、磁盘与 `tick_rejected`，不能强制解除冻结。副端看 `standby_tick` 和 `shadow_applied`，接管时核对 `shadow_activated`、`shadow_restore` 及最终的 `phase=playable`。不同主端任期的帧序号不能直接相减。
- 预热是否命中看 `worker_prewarm_hit`。搜索 `event=standby_reuse`，按相同的 `runtime` 查找 `phase=closed` 查看最终累计量。`clock_hits` 包含在 `hits` 内，`payload_bytes` 只统计中心省下的压缩载荷。详情见[备用副本验证](verification/2026-12-26-primary-recovery.md)。
- 计算端恢复慢时，按同一实例的 `workflow=worker_start` 看 `phase_ms`。到 `snapshot_received` 为取得中心元数据，到 `save_metadata_prepared` 为准备存档元数据，到 `worker_install_begin` 为等候并校验动态文件。`worker_server_ready` 之后还需要重放权限和补齐元数据版本，`metadata_acknowledged` 及 `worker_ready` 才表示这些步骤完成。`worker_cache_reclaimed` 在另一个线程记录清理耗时，不能把它再加到启动时间上。
- 冻结超时时，在同一计算进程里配对 `freeze_stage` 的 `authority_retired`、`players_saved`、`vanilla_drained`、`vanilla_saved` 和最后的 `freeze.total_ms`。按相邻标记相减，可判断瓶颈是否在交权之后。`retired_pack phase=unload` 的 `columns` 为最后卸载时实际调用地形写入器的次数。参见[分项含义](FIELD_TEST.md#本机生成可分享的指标)及[实测对照](verification/2026-12-27-v15-view6.md)。
- 合并时用 `checkpoint_reuse` 查看实际复用的预存列。计算服日志里的冻结窗口到尾部确认截止，`freeze.total_ms` 包含旧世界停服。渲染端同一笔 `workflow=merge` 的 `phase=playable` 还包括重新登录。三个时间段互相重叠，不能相加。
- 封段时查 `wal_compacted` 和整个区块日志目录的大小。发现目录或帧校验失败，先停服并保留整个目录，按[恢复说明](CHUNK_JOURNAL.md)核对备份。

## 读数口径

- `group` 标识组，`primary` 标识主端。换主后组号可能改变。先用事务号定位新组，再按新组查后续连接。
- `conn` 在当前进程内编号，`rid` 在当前控制连接内编号。查 `control_slow`、`control_timeout`、`control_error`、`control_closed` 时一起看消息类型。拨出端的 `peer=null` 正常。
- `event=timing` 的 `phase_ms` 表示距上一标记的时间，`total_ms` 从该流程开始累计。只用同一进程的计时计算耗时。退出时 `exit.save_ms` 包含 `exit.stop_ms` 和 `exit.bundle_wait_ms`。
- `chunk_summary` 每 600 个受管 tick 和解除接管时输出。对比相邻记录的累计申请数 `requests`、交付数 `delivered` 和冲突数 `conflicts`。当前积压分别看 `pending`、`fetching`、`releasing` 和未获写入确认的 `unacked`。这些数不能直接相加估算丢失区块。
- `suppressed` 表示同类事件自上次输出后略过的次数。首次异常立即记录，持续异常在下一个符合间隔的事件到来时才再次输出。
