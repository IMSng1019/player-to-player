# 主端异常离线时恢复组世界

当中心服和组内客户端启用 `automaticPrimaryRecovery` 时可以尝试。中心和客户端均默认为开启。正常退出仍使用原 EXIT_BEGIN 和最终提交。异常接管以中心已确认数据为恢复点，突发断电后仍可能丢失部分进度，玩家文件和区块保存也没有全服同一刻的原子性。

## 触发条件与顺序

1. 中心服确认主端的正式控制连接已断开，排除已由退出事务保护的情况，锁内立即冻结原组。单独中转故障、一个玩家与主端的隧道故障都不足以触发换主。
2. 已完成组内登录的副端若先丢失游戏连接，保留原控制会话最多 32 秒。主动按退出按钮、关闭窗口、回到主菜单或换服时取消等待。控制连接也断开时不会本地自行晋升。
3. 中心核对所有留组者的活跃会话、最近的状态报告和接管意愿，核对成员本次任期的玩家文件摘要、最近上报坐标、所在维度、完整区块和该区块的写入顺序。多人组每 4 tick 最多补一次玩家落点快照，同一个坐标间隔至少 80 tick，不申请新列。上行积压、冻结或分离期间暂停辅助采集。
4. 中心以 `SPLIT_PREPARE` 发送 `reason=primary_lost`。各成员先离开旧游戏连接，再用相同事务号响应。中心最多等 8 秒并复核成员与连接。没有达标机器、玩家正在跨维重生、坐骑状态不完整、落点无已确认存档、终端拒绝或控制连接变化时，保留原断连恢复流程。
5. 完成刷盘后，中心用一条注册表日志撤销原组占用和旧断线凭证，再发布新组。只在新主报告组世界就绪后，下发其他玩家的连接目标。新组通过原有授权路径重新申请地形。已经失效的旧主不能再提交那一轮的退出包。

中心日志可检索 `event=recovery_prepare`、`event=recovery_committed`，副端可检索 `event=secondary_wait_center`。前者分别代表准备开始和中心已发布归属，玩家真正完成登录仍查 `group_joined` 和 `playable`。

## 验证

`PrimaryRecoveryTest` 使用真实回环 TCP、生产控制会话、临时玩家文件和区块日志，模拟三个组内成员。验证冻结到达、刷盘前无新主、成功后旧凭证失效、同组重新加入的老落点无效、控制连接替换、成员拒绝、低内存、文件损坏与快照缺失。没有把 TCP 消息送达当成图形登录成功。

```powershell
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke --tests "*SplitMonitorProcessSmokeTest.teleportingMemberCommitsAfterFinalPlayerUploadAndRealChunkUnload" --tests "*PrimaryRecoveryTest" --tests "*RecoveryWindowTest"
```

本阶段 11 项通过，无跳过。真实 Fabric 计算服在传送分离前核对了两个玩家的存档和脚下 FULL 区块，包含附加列，父进程收到计算服 Tick 样本。中心应答由测试夹具提供。这与真实公网玩家强杀主端后自动登录的完整验收仍有差别。
