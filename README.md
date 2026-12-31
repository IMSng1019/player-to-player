# 金织 Player to Player（P2P）

`player_to_player` 是面向 Minecraft Java 版 Fabric 1.20.4 的分布式运算模组。它保留物理服务端作为控制面和数据持久化中心，将世界区块的主要 tick 运算交给玩家客户端，并通过主客户端、副客户端和 P2P/中转连接组成可动态合并、分离的组客户端。

> 当前实现覆盖 Phase 1 至 Phase 4 的核心链路：角色分配、环境同步、区块所有权、区块数据上行与写回、P2P 打洞及中转、组世界、预同步、合并/分离、指令/聊天转发、传送门与末影珍珠交接、日志收集和可选 MySQL 注册表。
>
> 这是一个底层改动较大的实验性模组。正式使用前请备份世界，并在目标模组组合和真实网络环境中完成客户端/服务端联调。

## 能否替代原版专用服

适合在参与者相互信任的小型测试服中试用。[原版与金织的漏斗负载对照](docs/verification/2026-12-29-cost.md)显示，新增的主要模拟开销落在玩家的计算服，中心仍承担协调和存档工作。两进程合计开销可能高于单台原版专用服。

[双端联测](docs/verification/2026-12-29-multiplayer.md)中，区块修改、物品栏、计分和标准物品冷却都能接续。[三人连续 20 轮分离与合并](docs/verification/2026-12-29-three.md#同一世界连续-20-轮)全部完成。中心收到全员落地确认的中位数为 1.355 秒，旧服完整冻结的中位数为 497 毫秒，仍能感到停顿。

依赖全服单例、独立文件、外部事务或特殊游戏刻顺序的整合包，需要按数据模型选择运行方式。见[项目审视与部署建议](docs/PROJECT_REVIEW.md)。

## 特性

- **[按演算范围选择分组](docs/SIMULATION_COMPATIBILITY.md)**。新中心可对未知计算模组自动保持单组。多组模式会追踪方块实体跨列访问，设备可在玩家相隔很远或跨维度时保持同组，也能触发正常预同步。见[实机验证](docs/verification/2026-12-31-simulation.md)。

- **整合包可选单组运行**。中心设置 `singleComputeGroup` 后，所有维度的在线玩家共用一台计算服，适用于必须看到全体玩家或依赖进程内全局缓存的玩法。见[适用边界与双端验证](docs/verification/2026-12-29-single-group.md)。
- **多端角色模型**：服务端、中转服务端、主客户端、副客户端按职责运行；主副角色可在合并、分离和玩家离开时重新分配。
- **客户端承担世界 tick**。在线时由各组主客户端演算。最后一组退出并完成写回后，中心服和计算服模组清单一致时，中心可临时接管仍有效的传送门和 `/forceload` 区块，玩家回来后交还。默认禁用出生点常加载。
- **玩家进入组服**时按实际收到的落点区块开始本地移动预测，避免地形未到就显示玩家掉入地下。[原版移动对照](docs/verification/2026-12-29-movement.md)和[第三方地图联测](docs/verification/2026-12-29-mods.md)也记录了服务器身份、地图标识和重连边界。
- **区块唯一所有权**：服务端原子检查目标区块及东西南北四个邻区，避免多个组客户端同时写入同一片区域。
- **区块加载与分离**沿用原版生成依赖和模拟距离。移动时优先处理前方已有申请，停留后分批归还闲置的结构起点区块。只有生成外圈相连且确认能安全写回时，留组玩家可以保持原连接。适用条件和实测数据见[区块加载对照](docs/CONSISTENCY.md#区块加载对照与分离)。
- **玩家进度接管**。背包、原版统计和进度随同一份玩家存档交接，首登兼容旧存档中的独立 JSON。在线切换计算服还会保留[标准物品冷却和进度条](docs/DURABLE_TICKS.md#组内在线物品冷却)，落点就绪后接续[登录与受击保护](docs/verification/2026-12-29-combat.md)。[末影珍珠、下界门与停服换主对照](docs/verification/2026-12-29-portal.md)记录了两种维度的重登结果。导入和恢复边界见[玩家进度](docs/DURABLE_TICKS.md#原版统计和进度)。
- **区块数据可靠写回**：客户端区块 NBT 通过服务端原生存储栈写回 MCA；支持脏区块上传、预卸载屏障、释放回执、WAL 和退出事务恢复。
- **环境文件同步**：服务端生成 SHA-256 环境清单，客户端只拉取差异文件；可通过中转服务端分发，且内置排除凭据和玩家管理文件。
- **P2P 打洞与加密中转**支持 STUN/NAT 检测和 UDP 打洞。直连途中断网时，同一条可靠流可以经中转补包和恢复。首次走中转时也会校验公钥并建立加密会话。见[断路与换路实测](docs/verification/2026-12-27-live-relay.md)。
- **组世界与隧道接入**。主客户端运行独立 Fabric 计算服。副客户端通过 P2P 或中转隧道加入，内存充足时提前启动一个等待授权的计算 JVM。首次下载、重启、直连和区块授权的行为见[加载优化与验证](docs/verification/2026-12-15-loading.md)。
- **预同步、合并和分离**使用区块快照、增量追赶和冻结切换。合并时中心服先持久化源组玩家、地形、普通实体、村民兴趣点和区块内方块事件，再切换区块归属。分离由渲染区域连通性、分离持续时间和实际加载需求决定。
- **跨组协作**：支持指令逐级路由、聊天广播/私聊、传送门预加载、末影珍珠交接，以及主客户端日志上传。
- **算力选主**。沿用本地单核基准与可用内存门槛，结合计算服实测 Tick 耗时、区块写入积压和到中心的控制连接延迟。并列时按 UUID 稳定决胜。
- **注册表持久化**：默认使用 JSON；可选用服务端已有的 MySQL JDBC 驱动保存区块注册表。
- **模组数据接口**。可用 [ChunkDocument](docs/CHUNK_ADAPTERS.md#通用区块文档) 存取列内 NBT，或通过 [ChunkDataAdapter](docs/CHUNK_ADAPTERS.md) 接入自定义加载与计时逻辑。[GlobalData](docs/GLOBAL_DATA.md) 支持按版本原子更新多份共享文档和联合校验。
- **[世界存档与跨组共享](docs/WORLD_DOCUMENTS.md)**。受管文件覆盖存档根和各维度扩展数据。中心确认更新后会阻止旧缓存覆盖。服主可按需开启 `sharedWorldDocuments`，让计算组共享地图编号与内容、计分板、命令存储以及已授权的标准 SavedData。默认关闭。
- **跨组自然生成**。中心按维度和生物类别分配额度，原版的局部密度和生成条件照常生效。见[自然生成上限](docs/GLOBAL_SPAWNING.md)。
- **跨区块红石**在一轮维度演算完成后交权。在线接管保留计划刻、方块事件、运动活塞、漏斗、火把和部分机器实体的运行状态。普通卸载仍按原版读档。见[原版逐刻对照](docs/REDSTONE_TRANSFERS.md)与[跨组传送门和实体测试](docs/verification/2026-12-28-redstone-machines.md)。

## 运行环境

| 项目 | 要求 |
| --- | --- |
| Minecraft | Java Edition 1.20.4 |
| Java | 17 或更高版本 |
| Mod Loader | Fabric Loader `>= 0.19.3` |
| Fabric API | `0.97.3+1.20.4` 或与当前构建兼容的版本 |
| 协议版本 | P2P 控制协议 v15，中心服、中转服和玩家端须同步升级 |

服务端、客户端和中转端需要使用兼容的模组版本、协议版本以及相同的环境文件。主客户端和副客户端随时可能切换，因此客户端侧应同时准备两类角色所需的模组和环境。

当前构建版本为 `1.2.0-beta.2`。v15 增加逐刻提交与备用进程重放、分维度自然生成限额、跨列计划刻顺序和全局模组文档。v14 及更早版本无法混连。详见[本版改动与验证范围](docs/RELEASE-1.2.0-beta.2.md)和[视距 6 双端联测](docs/verification/2026-12-27-v15-view6.md)。

**升级前请全员离线，正常停服并备份完整世界和 `player-to-player/`。** 使用 MySQL 时同时备份相关表。中心默认在活动日志达到 64 MiB 后封段。v14 之前的程序不能读取分段目录。v15 首次写入严格时间帧后，即使还未封段也不能再用 v14 打开。回退需要恢复升级前的成套备份，详见[区块日志格式变化](docs/CHUNK_JOURNAL.md)。

## 安装

使用 C2ME、Lithium 或 VMP 的整合包请先查看[普通地形、性能模组和跨组交接实测](docs/verification/2026-12-31-live-server.md)。金织会向支持该机制的 C2ME 声明五项冲突，涉及区块读写、无刻视距、线程化地形生成和强制退出 JVM。分端检查只能确认声明的角色和依赖，仍需在副本中验证进入世界、分离、换主和停服写回。

### 服务端

1. 使用 Java 17 安装 Fabric 1.20.4 服务端。
2. 将本模组 JAR 和 Fabric API 放入服务端 `mods/`。
3. 在已安装 Fabric 依赖的服务端根目录执行 `java -jar mods/player_to_player-1.2.0-beta.2.jar check`，核对模组报告和文件预览。命令使用本次带分端工具的发行包，文件改名时相应调整路径。
4. 混合模组目录使用 `java -jar mods/player_to_player-1.2.0-beta.2.jar launch nogui` 启动。首次在专用服生成的总配置默认使用 `server`。检查控制端口和可选中转配置。已有自定义启动脚本时参照[分端部署指南](docs/ENVIRONMENT_ROLES.md)使用 `prepare`。
5. 开放 Minecraft 原版端口，以及独立的 P2P 控制端口（默认 TCP `25580`）。如果服务端兼任中转，还需要开放默认 TCP `25581`。

服务端不再承担被接管世界的主要 tick 运算，但仍负责玩家控制面、区块注册表、环境同步、区块写回和跨组消息路由。

### 客户端

1. 使用与服务端相同的 Minecraft、Fabric Loader、Fabric API 和本模组版本。
2. 将本模组 JAR 放入客户端 `mods/`。
3. 启动客户端并进入目标服务器。客户端首次加载会自动生成 `player-to-player/config.json`，默认 `mode` 为 `client`。
4. 客户端加入世界时会提交算力和 NAT 信息，并根据服务端环境哈希自动同步差异文件。

客户端连接的仍是服务器的 Minecraft 地址；控制面使用服务端下发的独立端口，组世界内部的游戏流量再通过 P2P 或中转隧道传输。

玩家每次加入时，服务端会通过 MC 自定义通道 `player_to_player:server_ports` 下发它**实际绑定**的 `controlPort` / `relayPort`，客户端据此建立控制连接；客户端本地的这两个端口配置只在服务端未运行本模组或下发超时时作为回退（同步端口的 TCP 建连失败时也会用本地控制端口重试一次），不再必须与服务端配置一致。

### 中转服务端（可选）

中转端是一个 Fabric 服务端实例，配置 `mode: "proxy_server"`，并设置 `parentServerAddress` 指向上级服务端。它负责：

- 协助双方交换公网 UDP endpoint；
- 打洞失败时转发可靠数据；
- 从上级服务端同步环境快照并向客户端分发；
- 按配置周期重新校验上游环境哈希。

如果服务端设置 `serverActsAsRelay: true` 且没有独立 `relayServerAddress`，服务端自身会兼任中转端。

## 运行模式与角色

总配置的 `mode` 只有以下三种值：

| `mode` | 运行位置 | 作用 |
| --- | --- | --- |
| `server` | 物理 Minecraft 服务端 | 控制面、区块注册表、环境同步、持久化和跨组路由 |
| `proxy_server` | 独立中转 Fabric 服务端 | P2P 打洞协助、失败转发和环境分发 |
| `client` | 玩家客户端 | 加入组世界，并在运行期成为主客户端或副客户端 |

客户端运行期角色：

- **主客户端（PRIMARY）**：运行本组已加载区块的世界 tick，向服务端上传区块、玩家状态和日志，并向副客户端提供组世界连接。
- **副客户端（SECONDARY）** 负责渲染和输入，通过 P2P 或中转隧道接入主客户端。每组最多一名副端接收只读副本。严格模式下，预热计算进程在内存中应用已确认的玩家与区块时间帧。晋升前不打开正式世界或执行第二份世界演算，晋升后仍由中心逐列授权和校验。
- **未定级（UNASSIGNED）**：尚未进入世界或正在切换角色。

组客户端由一个主客户端和其副客户端组成。原版加载未知区块时，中心对目标格及四邻检查归属。旧地形在能够复用存档时跳过多余的生成邻区申请。真实冲突才会启动预连接，传输就绪后再次确认是否仍需要合并。满足分离条件时，优先让离组玩家单独重连。实际生成范围仍相连时，保留整组写回重载的退路。

## 服务器监控

在组世界内输入 `/p2p` 打开只读监控。中心服要求本次原版登录与控制会话完成配对，并在每次刷新时复核原版权限等级至少为 2。没有配对、权限被收回或控制连接更换后，不再显示全服数据。该配对仅用于监控，离线模式仍应部署在可信网络。

点击左侧组名定位主端，悬停查看调度分、控制延迟、内存、连接方式、预热与副本情况。开启逐刻提交时还会显示中心确认的帧号和同任期副本最近上报的帧号。副端约每 5 秒上报，两个数字的差不能直接当作实时延迟。见[双端实际截图](docs/verification/2026-12-26-monitor-frames.png)。地图可拖动、滚轮缩放。按 `F` 全览当前维度玩家，`Home` 定位到自己，`Tab` 切换维度，`R` 刷新，`Esc` 返回。小窗口首次打开会自动调整视野。

页面每约 2 秒刷新，主端负载约每 5 秒上报。直连与中转按主端通道计数，可能包含预同步和副本链路。地图红色标记表示近 10 秒的申请冲突，金色表示待确认写入的坐标样本，每组最多 24 格。地图最多区分 200 组和标出 512 名玩家，指标用于诊断，不参与区块授权。

下图为模拟五组数据的游戏内预览。另见[小窗口截图](docs/verification/2026-12-26-monitor-compact.png)及[真实三客户端接管、重启和权限验证](docs/verification/2026-12-26-live.md)。

![金织服务器监控预览](docs/verification/2026-12-26-monitor.png)

## 配置

配置文件位置：

```text
<游戏目录或服务端根目录>/player-to-player/config.json
```

首次启动会自动创建完整默认配置。下面是常用字段示例（JSON 文件不支持注释）：

```json
{
  "mode": "server",
  "relayServerAddress": "",
  "parentServerAddress": "",
  "serverActsAsRelay": true,
  "controlPort": 25580,
  "relayPort": 25581,
  "p2pUdpPort": 0,
  "p2pIpv6": true,
  "p2pDirectFallback": true,
  "p2pRelayUpgrade": true,
  "p2pLan": false,
  "requirePlayBindingOffline": false,
  "singleComputeGroup": false,
  "automaticCompatibility": true,
  "chunkClaimRetrySeconds": 10,
  "chunkJournalSegmentMiB": 64,
  "minFreeMemoryBytes": 536870912,
  "primaryScoreMarginPercent": 15,
  "automaticPrimaryRecovery": true,
  "durableTickCommits": false,
  "coordinateNaturalSpawns": true,
  "prestageMergeCheckpoints": true,
  "standbyCacheMiB": 32,
  "standbyUploadKiBPerSecond": 256,
  "workerPrewarmMinFreeBytes": 4294967296,
  "geekbenchLookupEnabled": true,
  "nonEnvironmentPaths": [],
  "envFileChunkBytes": 1048576,
  "envSyncViaRelay": false,
  "proxyEnvResyncMinutes": 10,
  "envSnapshotRetentionMinutes": 120,
  "suspendWorldTick": true,
  "disableSpawnChunks": true,
  "simulateWhenEmpty": true,
  "mysql": {
    "enabled": false,
    "jdbcUrl": "",
    "username": "",
    "password": ""
  }
}
```

关键配置说明：

- `mode`：节点运行模式。服务器环境首次默认 `server`，客户端环境首次默认 `client`。
- `relayServerAddress` 指定独立中转，`parentServerAddress` 指定中转端的上级中心。域名和 IPv4 可以直接加端口。IPv6 使用 `[IPv6地址]:端口`，裸 IPv6 使用对应的默认端口。
- `p2pIpv6` 默认开启。中心和两个客户端都开启且支持双栈时，客户端会尝试通过公共 STUN 服务获取 IPv6 地址并与对端交换。希望仅使用 IPv4 打洞时，在中心或本机设为 `false` 并重启。此选项不改变控制和中转的 TCP 地址。
- `p2pDirectFallback` 默认开启。中心和两端都同意且中转可用时，直连建立后在后台预备共享中转连接。短暂丢包先做重传，双向检测失败后才切换后续流量。
- `p2pRelayUpgrade` 默认开启。最初只能中转时，中心可以安排两次后台直连尝试。`p2pLan` 默认关闭，只有受信任的局域网才考虑开启。
- [`requirePlayBindingOffline`](docs/CONTROL_LOGIN.md) 默认为 `false`，仅针对关闭原版认证的中心。启用后还要求玩家档案 UUID 与物理服实际登录档案一致。离线启动器使用不同 UUID 时可能无法加入。
- `serverActsAsRelay` 决定服务端是否兼任中转。
- `controlPort` / `relayPort`：控制面和中转面端口，均独立于 Minecraft 原版端口。客户端侧的这两个值只在收不到服务端端口同步时作为回退。
- `minFreeMemoryBytes`：成为主客户端所需的最低剩余内存，默认 512 MiB。
- `durableTickCommits` 为中心服选项，默认关闭。开启后每轮有效演算等待玩家和完整区块的复合提交确认。控制延迟、存储或视距可能显著限制 TPS。被选中的备用副端会收到玩家数据，请只在可信组使用。详见[逐刻持久化和备用副本](docs/DURABLE_TICKS.md)。
- `coordinateNaturalSpawns` 默认开启。关闭后各组使用独立的原版自然生成上限。
- `prestageMergeCheckpoints` 默认开启，在普通合并冻结前向中心暂存候选区块。带宽受限时可减少冻结阶段的上行，代价是额外的准备流量。见[冻结尾部对照测试](docs/verification/2026-12-26-merge-prestage.md)。
- `automaticPrimaryRecovery` 默认开启。多人组主端控制连接中断后，中心保留 1.2 秒供仍能工作的旧主通过退出专线提交匹配的清单，见[断主与接替复测](docs/verification/2026-12-29-recovery.md)。主端异常失联后，中心服在组成员、玩家文件和落点都能确认时组织接管，使用最近已确认的存档。未上传的修改可能丢失。见[自动接管条件与测试](docs/verification/2026-12-26-primary-recovery.md)。
- `standbyCacheMiB` 是本机作为备用副端接收的区块缓存容量，默认 32 MiB，设为 0 关闭接收。`standbyUploadKiBPerSecond` 是作为主端给备用副端的发送限速，默认 256 KiB/s，设为 0 关闭发送。该链路可走中转，会消耗额外带宽，详见[只读备用副本](docs/verification/2026-12-26-primary-recovery.md#只读备用副本)。
- `primaryScoreMarginPercent` 控制玩家加入在线组时主动换主需要的额外优势，默认 15%。现任不满足内存门槛时优先考虑能达标者。备用副本选址和异常接管也会用这个值，在分数接近时优先使用预热进程和本组已有副本。设为 0 恢复按分数和 UUID 决胜。合并、分离和正常退出不使用这个门槛。
- 登录时采集可用物理内存，进入组世界后约每 5 秒刷新一次。计算服平均 Tick 超过 40 ms、控制往返超过 60 ms、待确认区块超过 16 个时按超额扣分，三项分别最多扣基础分的 30%、15%、10%。动态报告超过 20 秒视为失效。数据由客户端报告，仅用于调度和诊断。
- `workerPrewarmMinFreeBytes` 控制副客户端的本地预热。默认在可用内存达到 4 GiB 时启动，设为 0 关闭。预热消耗额外 CPU 和内存，数值只规定启动门槛。已有配置可手动添加此字段。
- `automaticCompatibility` 在首次生成中心配置时开启，已有文件缺少此项时沿用旧策略并补为 `false`。启用后，只要计算服存在无法判断演算范围的模组，就保守使用单组。在 `environment-report.json` 查看 `simulation.modules`。审核单个构建的方法见[兼容指南](docs/SIMULATION_COMPATIBILITY.md)。
- `singleComputeGroup` 只由中心决定，默认关闭。开启后首个玩家主持计算，后来的玩家不因算力、落点或维度另建组，离得再远也不自动分离。主端正常退出与断线接替仍走原流程。需要在换主后保留的世界文档请单独配置。
- `chunkClaimRetrySeconds`：区块申请被其他组占用后的重试间隔。
- `chunkJournalSegmentMiB` 为中心服活动区块日志的封段门槛，默认 64 MiB。设为 0 停止封段。**首次封段后旧版本无法直接打开存档**，升级前请阅读[区块日志分段与恢复](docs/CHUNK_JOURNAL.md)并备份。
- `nonEnvironmentPaths` 同时限制下发和回传，路径相对于服务端根目录。
- `environmentDynamicPaths` 指定接管前需获取最新版的自建数据目录。`environmentUploadPaths` 默认仅允许主端回传 `config`，显式授权的自建数据目录也会在接管前刷新。按需授权单个模组存档前请阅读[版本切换、存档冲突与回传配置](docs/ENVIRONMENT_RUNTIME.md#在线更新与回传)。
- `sharedWorldDocuments` 保留 v15，默认关闭。仅在中心和所有参与端已统一到修复构建、且信任各计算组时启用。第三方文件仍需单独授权。配置示例、冲突恢复和 Lithium 兼容说明见[世界文档指南](docs/WORLD_DOCUMENTS.md)。
- `environmentSingleWriterPaths` 可限制已授权的进度子树由首个成功写入的组独占至该组主任期结束。默认空列表。
- 客户端的 `requireSignedEnvironments` 可拒绝首次连接未签名的旧服务器。`environmentPublisherPins` 可预置服主公钥指纹，具体见[发布者身份与换钥](docs/ENVIRONMENT_ROLES.md#发布者身份与换钥)。
- `envSyncViaRelay` 默认关闭。客户端开启后，登录和在线预取优先从独立中转下载文件，中心提供清单并负责回源。
- `suspendWorldTick` 控制物理服的世界挂起策略。全局元数据服务启用时仍会阻止与组端重复演算，无人独占接管期间允许原版区块模拟。
- `disableSpawnChunks`：是否禁用出生点常加载区块，默认开启。
- `simulateWhenEmpty` 默认开启。分端清单不一致时自动暂停无人区块演算，保留票据供玩家返回后接管。若整合包依赖外部服务或两端脚本配置不同，可主动关闭。见[无人接管条件](docs/CONSISTENCY.md#无人接管条件)。
- `mysql`：可选注册表后端。模组不捆绑 JDBC 驱动，需要服务端环境自行提供 MySQL Connector/J。

### 环境文件范围

服务端启动时会扫描环境文件并计算全局 SHA-256。默认排除以下内容：

- `logs/`、`player-to-player/`；
- 存档的 `region/`、`poi/`、`entities/`、`DIM-1/`、`DIM1/` 等世界数据目录；
- `server.properties`、`ops.json`、`whitelist.json`、封禁列表、`usercache.json`、`eula.txt` 等敏感或仅属于物理服务端的文件；
- `nonEnvironmentPaths` 中额外指定的路径。

中心在复制前剔除宿主独享文件，只向中转同步两份玩家清单的公开并集。客户端先验证中心清单，再按文件差异分块同步。服主仍应主动排除私有配置、备份和外部服务数据，普通文件名和内容规则不能识别所有敏感信息。

## 数据目录

### 服务端

```text
player-to-player/
  config.json
  environment-rules.json    # 可选，服主维护的角色和归属规则
  environment-report.json   # 模组、角色、错误与提醒
  environment-files.json    # check 生成的路径预览
  environment-identity.key  # 中心发布密钥，单独安全备份，禁止分享
  role-mods/                # 启动前生成的角色模组副本
  registry/                 # 各维度区块注册表（默认 JSON）
  chunk-journal/            # 区块权威日志及不可变数据段，必须成套备份
  logs/                     # <玩家名>-latest.log
  proxy-environment/        # 中转端缓存的上游环境快照（仅中转端）
```

### 客户端

每个“服务器地址 + 世界名”使用独立目录，避免不同服务器之间共享环境和数据：

```text
player-to-player/
  <IP>+<世界名>/
    config.json
    primary/
      environment/           # 主端完整下载缓存，同时提供两种角色的相同文件
      data/                  # 本地组世界及待恢复的存档
    secondary/
      environment/           # 副端差异文件，共用文件不重复存放
      data/
    pending-environment/     # 在线更新的临时差量，正式同步成功后回收
    client-settings/         # 个人设置和服务器列表
    runtime/                 # 计算进程锁、会话、控制台及待确认的退出包
  instances/<转义后的世界目录名>/
    client-runtime/          # 渲染客户端的独立运行实例
    runtime/primary/         # 预热和正式计算服的工作目录
```

目录名中的 Windows 非法字符会被自动清理。客户端每次加入世界都会重新选择对应的世界目录。为兼容将路径加号读成空格的模组，只有安装实例使用转义名称。旧存档和个人设置无需迁移，详见[运行实例位置](docs/ENVIRONMENT_RUNTIME.md#运行实例位置)。

升级后首次连接会校验并转换已有下载缓存，后续命中完整清单时跳过重写。两种角色各自安装独立运行副本。
请保留本地存档、尚未确认的退出包和带有本地修改的目录。参见[磁盘占用与自动回收](docs/ENVIRONMENT_RUNTIME.md#磁盘占用与自动回收)。

## Mod 前缀分发

文件名前缀区分大小写，可叠加，顺序任意。下表假设 JAR 允许在两个物理端运行，且没有管理员覆盖或排除规则。每位玩家都准备计算和渲染两份清单，成为主端后仍使用同一个渲染客户端。

| 文件名前缀 | 预期用途 | 进入玩家的计算服清单 | 进入玩家的渲染清单 |
| --- | --- | --- | --- |
| `server-` | 中心服 | 否 | 否 |
| `proxy_server-` | 独立中转服 | 否 | 否 |
| `server_client-` | 玩家电脑上的独立 Fabric 专用服务端，含预热候选 | 是 | 否 |
| `client-` | 主、副玩家各自的游戏窗口 | 否 | 是 |
| 无前缀 | 所有端 | 是 | 是 |

例如 `server-server_client-client-areas-hint-4.4.5.jar` 会进入两份玩家清单。实际加载还要满足 Fabric 的物理端声明和依赖。计算服依赖的库也必须出现在计算服能使用的环境中。

**将混合目录交给金织启动工具分端。** 直接启动 Fabric 时，Loader 已经选择了模组，金织只能在 `preLaunch` 核对并阻止错误的集合继续打开世界。中心和中转各自维护本地运行目录。角色规划会匹配物理端、强依赖、版本、别名、内嵌库、已识别的数据包与配置归属。未知配置默认保持共享，私有内容请用 `nonEnvironmentPaths` 排除。详见[角色规则和部署步骤](docs/ENVIRONMENT_ROLES.md)。

## 网络与安全

- Minecraft 原版端口、控制端口和中转端口相互独立，请分别配置防火墙和端口转发。
- P2P 打洞使用 UDP，`p2pUdpPort: 0` 表示由系统分配本地端口。中心和双方客户端都支持时，每条连接独立探测映射，游戏隧道与预同步可以同时直连。严格 NAT 或 UDP 受限时仍建议保留中转。见[打洞对照测试与直连率统计](docs/verification/2026-12-16-udp-punch.md)。
- 中心通过 IPv4 也能协调 IPv6 直连。两种地址都可用时，发起方采用先完成双向探测的路径。按同一会话号核对中心的 `broker_direct` 和客户端的 `punch_ready`，后者带有 `family=IPv4` 或 `family=IPv6`。见[双栈打洞验证](docs/verification/2026-12-16-ipv6-punch.md)。
- 控制协议默认最大帧为 16 MiB，并带心跳、请求 ID、长度校验和超时处理。
- 玩家间的直连和中转业务帧沿用 X25519 与 AES-256-GCM 会话。中转仍能看到连接标识、时序和长度。控制连接负责分发公钥与指纹。开启原版认证的中心会核对同次 PLAY 登录档案，离线兼容模式仍允许自报身份。配对不会加密控制 TCP，请只在可信网络或受限的测试网络运行。环境下载、控制消息与主端向中心上传的状态不属于这条玩家间加密通道。
- 不要把 MySQL 密码、真实 IP、relay 地址或运行期世界数据提交到 Git；生产部署前应限制控制端口来源并配置备份策略。
- 控制协议 v15 在握手阶段拒绝与旧版混连。升级前请阅读[存档恢复指引](docs/WORLD_METADATA.md)和[世界标记、存档隔离与联机验证](docs/CONSISTENCY.md)。

## 构建与测试

联机测试时，默认日志级别就能搜索 `[P2P-DIAG]`。请在重新启动前保存各端日志，尤其是当过主端的电脑上的 `runtime/worker-console.log`。具体路径和排查步骤见[联机测试日志指南](docs/TEST_LOGS.md)。发行 JAR 自带离线统计工具。另见[本机断主与多模组测试](docs/verification/2026-12-26-v15-local.md)、[回环压力测试](docs/verification/2026-12-26-v15-soak.md)和[异地联测步骤](docs/FIELD_TEST.md)。

在 Windows 上使用仓库内置的 Gradle Wrapper。

```powershell
.\gradlew.bat build
.\gradlew.bat test
.\gradlew.bat testKit
.\gradlew.bat runClient
.\gradlew.bat runServer
.\gradlew.bat genSources
```

常规测试使用 JUnit 5。需要验证独立计算进程、重启助手和跨服元数据同步时，安装 Java 17 作为测试工具链并开启以下项目属性。该命令在测试目录启动多个 Minecraft 进程。

```powershell
.\gradlew.bat test --rerun build -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke -Pp2pRestartSmoke -Pp2pMetadataSmoke
```

用 `-Pp2pControlPeers=256` 可把回环并发测试从默认的 24 条控制连接提高到 256 条，支持 2 至 256 的偶数。持续压测可同时指定 `-Pp2pSoakSeconds` 和 `-Pp2pSoakGroups`，选择 2 至 64 个组。这些参数只影响测试。具体命令和实测结果见[并发、断线和区块边界验证](docs/verification/2026-12-29-edge-concurrency.md)。

Linux/macOS 将 `.\gradlew.bat` 替换为 `./gradlew`。检查结果见 `build/reports/tests/test/index.html`。

模组 JAR 位于 `build/libs/`。可选任务 `testKit` 会把本次重映射 JAR、许可证、[异地联测步骤](docs/FIELD_TEST.md)、关联记录及校验清单放进 `build/distributions/` 下的 ZIP。重新构建后请查看包内 `README.txt`，确认校验值是否与本次发行说明相同。

修改网络、区块所有权、合并/分离或生命周期逻辑后，除了自动化测试，还应在真实客户端/服务端及不同 NAT 条件下进行冒烟测试。

## 项目结构

```text
src/main/java/imsng/player_to_player/
  api/        第三方模组的区块数据与全局文档接口
  tools/      联测日志离线汇总
  core/       节点模式、运行上下文和启动引导
  compute/    硬件采样、动态负载和选主
  monitor/    监控视图坐标与区块快照
  config/     总配置、世界配置和数据路径
  env/        环境扫描、快照和同步
  netproto/   控制协议、编解码和消息类型
  p2p/        NAT 检测、打洞、加密通道和中转
  registry/   区块注册表、玩家表和持久化后端
  group/      组运行时、区块数据面、合并/分离和玩家协作
  server/     服务端控制面、写回、退出事务和路由
  proxy/      中转服务和环境分发
  mixin/      服务端区块、世界 tick、指令和特殊实体注入
src/client/java/imsng/player_to_player/client/
  boot/       客户端引导
  monitor/    管理员只读地图、分组状态与 /p2p 命令
  group/      本地组世界、主副客户端和合并切换
  session/    世界会话和退出协调
```

## 文档

- [当前可用范围、原版差异与整合包选择](docs/PROJECT_REVIEW.md)
- [架构设计与实现分期](docs/DESIGN.md)
- [项目需求与设计提示词](player_to_player-prompt.txt)
- [仓库开发规范](AGENTS.md)

## 许可证

本项目使用 [MIT License](LICENSE)。
