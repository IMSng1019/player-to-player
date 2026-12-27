# 世界存档与跨组共享修复验收

本次验证使用 Windows、Java 17、Minecraft 1.20.4、Fabric Loader 0.19.3、Fabric API 0.97.3+1.20.4。对应[修复前的调查](2026-12-27-saved-data-compatibility.md)，部署见[世界文档指南](../WORLD_DOCUMENTS.md)。没有把项目内的现役存档、玩家账号或运行配置作为实验数据。

金织 `1.2.0-beta.2`，控制协议 v15，重映射 JAR 的 SHA-256 为 `ef1185c1276fde8f3db327b486cce89cc0f163604ee1d6cc8c44fb48360b674f`。中心、计算和渲染测试目录中的三份金织 JAR 均逐一核对。旧版同名 JAR 的行为不同。

## 真实世界实验

使用 Loom 启动独立的中心和计算服 JVM。计算服 A、B 同时在线，随后启动 C。父进程测试夹具提供客户端控制连接与 IPC，观测模组只在服务器主线程读写原版对象。中心和计算服还会经过独立的运行目录、环境同步及元数据确认。

| 实验 | 修复后的观测结果 |
| --- | --- |
| 默认关闭跨组共享，显式授权模组存档 | 初值 10，A 回传 21。中心执行正常全量保存、再只修改另一个字段 `side` 后，普通进度仍为 21，`side` 为 1，Fabric 世界附件为 21。B 以旧基线提交 31 时得到冲突，本地副本保留 31。冷启动 C 读到中心的 21 |
| 开启共享，标准及延迟读取 | A、B 和 C 都能读取 21，中心另改的字段也能回到源组。中心没有缓存对象、只有原版压缩 NBT 文件的 `remote_counter.dat` 也从 10 更新到 21 |
| 多维度与名称识别 | 下界初值 110，A 回传 121，冷启动及重启后仍是 121。普通模组文件 `map_widgets.dat` 能更新到 21。末地以及自定义多级维度路径另做了文件级测试 |
| 地图编号和内容 | 两组分别获得编号 0、256。A 能读取 B 地图中心 X 为 3968，B 能读取 A 的 2688。C 的旧独立地图被隔离。中心重启后仍可读取编号 0，新组首次分配到 768 |
| 计分与命令存储 | A 写入 21，B 读取后写入 31，A 与 C 均读到 31。运行时分数修改触发原版通知，重复应用同值不会额外通知 |
| 冻结尾部 | 禁止下一轮普通同步后 A 只在内存标脏进度 77，同时更新计分为 77。停服确认时中心已有 `last_minute.dat`。C 的第一次延迟读取为 77，另一组收到最后计分。重启后计分仍为 77，命令存储仍为 31 |
| 合并回退路径 | 预同步失败后执行冻结交接，在开启共享时复用已有的边界同步用例。原本的元数据及交接条件继续生效 |

地图编号是该空白测试世界里的结果。每次预留 256 个，重启新组越过所有已预留的号段。测试只验证地图 NBT 和服务器对象，未检验图形界面中的实际显示。

## 发行包与第三方模组

通过正式 JAR 的分端启动入口，在本机回环环境中测试 [Carpet 1.4.128](https://modrinth.com/mod/carpet/version/yYzR60Xd)、[Lithium 0.12.1](https://modrinth.com/mod/lithium/version/nMhjKWVE)、[FerriteCore 6.0.3](https://modrinth.com/mod/ferrite-core/version/pguEMpy9)、[Cardinal Components API 5.4.0](https://modrinth.com/mod/cardinal-components-api/version/DObEjZD4)、Vanish 1.5.4+1.20.4、Xaero’s Minimap 25.2.0、Xaero’s World Map 1.39.2 和 Mod Menu 9.2.0。

- 中心及计算服均加载七个样本，Mod Menu 不参与。启用共享后，完成签名环境同步、角色分配、服务器元数据确认、登录区块准备、授权存档最终回传和正常退出。中心实际收到了测试进度文件。两端 Carpet 均报告加载了一条世界规则。
- 在独立游戏目录通过 KnotClient 运行到 `preLaunch`。真实 Loader 选择了七个对应客户端样本，Vanish 没有进入渲染端。清单检查无差异，主动加载计划刻目标类并验证金织的时序接口成功。
- 三端的 Lithium 日志都明确将关闭 `world.tick_scheduler.ChunkTickSchedulerMixin` 的来源标为 `player_to_player`。没有预设禁用该项的手动配置。
- 单独的发行计算服预热晋升和配置变更冷启动测试也通过。原夹具只枚举顶层 JAR，漏掉 Vanish 内嵌的 `server_translations_api`。现在按声明读取内嵌服务端数据包，不放宽生产启动时的数据包顺序及版本核对。

## 文件级与并发检查

- 直接模拟持续改变的压缩 NBT，确认高频更新不再一直等待相同摘要。截短的 gzip 连续多轮不变也不能覆盖有效版本。无法确认的文件阻止本次共享交接。
- 明确将单文件上限设为 12 MiB，使用 8 MiB 加 8193 字节的样本验证分片、首片回执丢失后的重试、完整内容核对、重复扫描不重传及冲突备份。跨任期残片、内容摘要错误和普通配置路径均不能通过大文件通路发布。
- 命令存储的不同键、计分板的不同记录及地图的不同像素可以合并。同一值发生矛盾、队员重复归属和删除后留下无效引用均有测试。没有把任意复合值自动拆成独立业务字段。
- 测试读取工厂丢弃未知字段、旧实例重建和负缓存删除。缓存测试对同一张未改动的地图反复读取 256 次，只需一次序列化，标脏、换实例或冻结核对后会重新采集。

## 构建结果

全量构建耗时 17 分 59 秒。Java 17 下 261 个测试类共 1,438 项，失败、错误和跳过均为零。包括六项元数据及世界文档进程测试、五项分离测试、六项独立计算服测试、八项重启助手测试和一项中心与中转发行包联测。七个实际服务端模组的两项发行计算服测试另跑，与全量统计不相加。

## 复测入口

```powershell
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 -Pp2pMetadataSmoke --tests "*MetadataProcessSmokeTest" --tests "*saveddata.*Test" --tests "*EnvironmentUpdateServerTest" --tests "*WorldSavedDataTest"
.\gradlew.bat test --rerun build --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke -Pp2pMetadataSmoke -Pp2pRestartSmoke "-Pp2pHostEnvironment=<独立测试服根目录>"
.\gradlew.bat test --offline -Pp2pSmokeJavaVersion=17 "-Pp2pWorkerProductionEnvironment=<独立测试服根目录>" "-Pp2pWorkerFixture=<仅含七个可信服务端模组的测试目录>" --tests "*WorkerProcessSmokeTest.parkedWorkerCannotOpenTheWorldBeforePromotionAndIsReusedAfterwards" --tests "*WorkerProcessSmokeTest.configurationChangedWhileParkedFallsBackToVerifiedColdLaunch"
```

只使用已安装相应启动依赖并同意 EULA 的独立测试服。第三条命令的样本目录下应有 `mods/`，不重复放入金织与 Fabric API。异地网络、图形客户端游玩、模组自建数据库、外部副作用和所有整合包的组合仍需分别验收。
