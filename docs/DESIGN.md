# player_to_player 架构设计文档

> **v15** 增加[逐刻复合提交与副本](DURABLE_TICKS.md)、[自然生成限额](GLOBAL_SPAWNING.md)、[区块时序](REDSTONE_TRANSFERS.md)和[全局模组数据](GLOBAL_DATA.md)。后文部分设计记录保留当时版本的取舍。
> 现行行为和备份要求见[版本说明](RELEASE-1.2.0-beta.2.md)与[区块日志](CHUNK_JOURNAL.md)。
>
> 2026-12-13 联机一致性更新采用 **v11**。中心先提交合并世界检查点，再持久化归属与合并决定。
> 备份要求、实体与兴趣点交接、恢复顺序及实测范围见[一致性说明](CONSISTENCY.md)。
> 后文早期设计与当前实现有差异时，以该说明为准。
>
> 2026-10-24 环境与运行实例更新采用 **v8**，各端须一并升级。环境在登录前
> 预检，固定版本事务安装；主客户端的世界演算改由玩家电脑上的独立 Fabric 服务端 JVM
> 承担，接入认证回环桥、实际模组校验、在线版本通知与按基础文件版本回传配置。
> 当前行为及验证范围以 [环境运行说明](ENVIRONMENT_RUNTIME.md) 为准；下文集成服务端
> 启动方式属于历史实现，预同步范围限制仍然适用。
>
> 2026-10-23 实测回归修复（当时协议 **v7**）：已加入权限跨宿主重放、
> 连接早包保留、分批快照、两阶段分离、玩家上传序号以及明确的等待/失败界面。
> 详见 [修复记录](plans/2026-10-22-runtime-regression-fixes.md)。
>
> 2026-10-22 切换优化（当时协议 v6）：已加入全流程阶段计时、合并成员预建传输、
> 权威归属变更唤醒和双角色环境内容复用。具体时序、升级要求与验证见
> [实施记录](plans/2026-10-22-switch-loading-optimization.md)。下文历史“预同步完成”
> 只表示现有区块/玩家记录链路；实体、POI、世界/模组持久状态尚未组成完整迁移屏障，
> 不能认定全状态热备、分离预同步或主动退出交接已经完成。

> 本文档是 `player_to_player-prompt.txt`（需求规范）的**工程落地设计**。
> 规范定义"做什么"，本文档定义"怎么做"。所有子系统实现必须与本文档一致。

## 0. 总体判断与分期路线图

完整规范（影子实例热迁移、预同步、MCA 服务端写回、指令逐级路由等）体量极大，
按依赖关系分四期实现，每一期都保持可编译、可运行：

| 期 | 内容 | 状态 |
|----|------|------|
| **Phase 1** | 基础设施：角色/配置/目录、控制协议(Netty)、环境文件扫描与同步、区块注册表、算力评分、NAT 检测与 UDP 打洞、服务端/中转端服务骨架、客户端引导、服务端世界 tick 挂起 | 已完成 |
| **Phase 2** | 主客户端集成服务端接管、副客户端经 P2P 隧道加入主客户端、区块数据上行与 MCA 单区块写回、中转端环境分发 | 已完成（详见第 11 节） |
| **Phase 3** | 预连接→预同步→合并（快照 + 增量追赶 + 冻结原子切换）、单端分离、算力再分配选主、玩家数据上行 | 已完成（详见第 12 节） |
| **Phase 4** | 指令/聊天逐级路由、传送门跨维度加载、末影珍珠特殊加载、组分离（多端）、日志收集完善、MySQL 注册表后端 | **本期实现**（详见第 13 节） |

## 1. 节点模型

```
NodeMode（配置级模式，config.json 的 mode 字段）
  SERVER        服务端        —— 装载 MC 服务端，但挂起世界 tick；维护区块注册表/玩家表/环境分发/MCA 写回
  PROXY_SERVER  中转服务端    —— 打洞协助 + 打洞失败时中转 + 环境分发(Phase 2)；本身也是一个 fabric 服务端实例
  CLIENT        客户端        —— 玩家侧；运行期内再细分 ClientRole

ClientRole（运行期客户端等级，可随合并/分离切换）
  UNASSIGNED    未定级（未加入世界）
  PRIMARY       主客户端 —— 玩家游戏 + 本机独立 Fabric 服务端进程，运行本组世界 tick
  SECONDARY     副客户端 —— 渲染与输入；现有预同步暂存区块/玩家状态，接管时启动计算进程
```

- 首次加载自动检测：`FabricLoader.getEnvironmentType()` 为 SERVER → `server`，CLIENT → `client`；
  `proxy_server` 只能手动在总配置中切换。
- 全局单例 `NodeContext` 保存运行期状态（模式、角色、clientId、groupId、算力、NAT 信息）。

## 2. 目录结构（P2PPaths 统一管理）

```
<游戏目录或服务端根目录>/player-to-player/
  config.json                    # 总配置 GlobalConfig
  world-identity.json            # [服务端] 世界身份标记 WorldIdentityMarker
  registry/                      # [服务端] 区块注册表持久化（每维度一个 json）
  logs/                          # [服务端] 收集的主客户端日志（<玩家名>-latest.log）
  <IP>+<世界名>/                 # [客户端] 世界文件夹（每个"服务器+世界"一个）
    config.json                  # 世界配置 WorldConfig（含 worldIdentityHash）
    primary/                     # 主客户端角色专属
      environment/               #   环境文件
      data/                      #   数据文件（本地存档在其下 <世界名>/）
    secondary/                   # 副客户端角色专属
      environment/
      data/
    client-settings/             # 玩家在本世界的个人设置
    runtime/                     # 目录锁、会话、控制台和退出包
  instances/<转义后的世界目录名>/
    client-runtime/              # 渲染实例
    runtime/primary/             # 计算实例
```

- 世界名/IP 经 `P2PPaths.sanitize()` 做文件名合法化（Windows 保留字符）。
- 只有独立安装目录将 `~` 转义成 `~7E`、将 `+` 转义成 `~2B`。计算服的安装位置由取得原世界锁的租约固定，防止预热、冷启动和旧缓存回收指向不同目录。
- 客户端每次加入世界时重新选定世界文件夹（同一客户端可进出不同服务器）。
- 被判定为"不属于当前世界"的状态一律<b>同级改名隔离</b>为
  `<原名>.stale-<身份短标识>-<时间戳>`（`util.Quarantine`），绝不删除。

## 3. 控制协议（netproto 包）

服务端/中转端在 MC 端口之外监听一个**独立 TCP 控制端口**（默认 25580 / 中转 25581），
用 MC 自带的 Netty 实现。选择独立端口而非 MC 自定义包的原因：
中转服务端不是完整 MC 服务端也要收发；大文件（环境同步）不受 MC 包大小限制；
控制面与游戏面解耦，Phase 2 重定向游戏连接时控制面不断。

### 3.0 端口发现（MC 自定义通道 `player_to_player:server_ports`）

控制端口不可能由控制连接自己告知客户端（鸡生蛋），而旧实现要求客户端本地
`controlPort` 与服务端一致，服务端改端口后客户端会表现为"模组功能全部失效"。
因此在 MC play 通道上增加一条**只承载端口提示**的自定义包（不是控制协议本体，
上述选择独立端口的理由不受影响）：

- 服务端在控制/中转真正绑定后发布**实际绑定端口**（`ControlServer.boundPort()`，
  兼容 `controlPort: 0` 的临时端口）；`relayPort` 只在服务端本机兼任中转时非 0，
  外部中转/不中转时下发 0（完整中转地址仍由 `HELLO_ACK` 下发）。
- 发送触发点是 `ServerPlayConnectionEvents.JOIN`：端口包排在 JoinGame 之后入队，
  客户端必然先触发自己的 JOIN（开启端口等待）再处理端口包。Fabric 的
  `ServerPlayNetworking.send` 不检查 `canSend`，客户端按包 ID 直接分发，因此
  不依赖客户端的 `minecraft:register` 先到达（代理过滤注册包时仍然可用）；
  旧客户端/无本模组的客户端忽略未知频道，照常进服。
- 服务端另登记一个空的 C2S 接收器，使频道出现在服务端发给客户端的频道清单里；
  客户端据此判断"服务端是否支持端口同步"并放宽慢速链路等待。旧版服务端如果
  <b>完全不发</b> play 频道清单（Fabric 侧没有任何 play 接收器），客户端按 1.5 秒
  基础超时回退。
- 客户端每次加入物理服开启新一代等待（`PortSyncClient.beginJoin`），只有本代
  收到的快照才会被采用；超时/旧服务端回退本地 `config.controlPort`。会话层记录
  实际使用的端口，耐久退出断线重连复用它（`WorldSession.sessionControlPort`）。
  兼容旧部署：同步端口的 TCP 建连失败（例如 NAT 把控制面映射成另一个外部端口）
  时，客户端会用本地配置端口重试一次。
- 兼容性：旧客户端不声明频道 → 服务端照发、旧客户端忽略；新客户端在旧服务端上
  等不到包 → 回退本地配置。`Protocol.VERSION` 不变。

### 3.1 帧格式（ControlMessage）

```
int32 totalLen   # 后续字节总长（type+jsonLen+json+binary）
int32 type       # MessageType.id
int32 jsonLen    # JSON 段长度
byte[jsonLen]    # UTF-8 JSON 对象（结构化字段）
byte[...]        # 可选二进制附件（文件块、区块数据等），长度 = totalLen - 8 - jsonLen
```

- 最大帧长 `Protocol.MAX_FRAME_BYTES`（16 MB），超限即断开（防攻击）。
- 请求-响应关联：JSON 内 `_rid` 字段（long 自增），`ControlConnection.request()` 自动填写并等待。
  **号段按端隔离**（`Protocol.RID_BASE_ACCEPTOR`=接受端低位 / `RID_BASE_DIALER`=发起端高位）：
  同一条连接上两端都会发起 request（客户端上送指令、服务端下发转发执行），而应答匹配规则是
  "命中在途表即完成 future 并不再分发" —— 共用一个自增号段会互吞：本端的 future 被对端的
  请求错配完成，对端的请求永远不进处理器，直到 15 秒超时（表现为"指令在别的组随机不执行"）。
- 心跳：双向 PING/PONG，30s 间隔，90s 无响应断开。

### 3.2 消息类型总表（MessageType）

见 `netproto/MessageType.java`，网络握手/环境同步/区块申请/算力/打洞协助/中转/日志各占一段编号区间。

## 4. 环境文件（env 包）

- **环境文件定义**：服务端根目录下除 `logs/`、`<存档目录>/region`、`<存档目录>/poi`、`<存档目录>/entities`、
  `<存档目录>/DIM-1`、`<存档目录>/DIM1`、`player-to-player/` 以及总配置 `nonEnvironmentPaths` 指定路径之外的所有文件。
  存档目录按 `server.getWorldPath(LevelResource.ROOT)` 实际值动态确定（`level-name` 可以不是 `world`；
  内置排除表仍保留 `world/` 前缀作为兜底）。
- **敏感文件内置排除**：`server.properties`（含 rcon.password 等凭据）、`ops.json`、`whitelist.json`、
  `banned-ips.json`、`banned-players.json`、`usercache.json`、`eula.txt` 一律内置排除，
  绝不进入环境清单分发给客户端（这些文件只对物理服务端有意义），管理员无需手动配置。
- 服务端启动时扫描生成 `EnvironmentManifest`（相对路径 → SHA-256 + 大小），
  清单规范化序列后再取 SHA-256 作为**全局环境哈希**。
- 客户端加入世界时先比对全局哈希，不同则拉取清单做逐文件 diff，只下载差异文件（分块传输）。
- 中心在写入快照前按分端计划剔除宿主独享文件，公开并集和角色索引共同决定快照 ID。运行版本按两份清单的启动文件及游戏设置计算。中心在清单首页签署版本、角色和整份清单摘要，客户端验证后才允许下载安装。
- 中转的 `ProxyEnvService` 从上游获取公开并集，缓存于 `player-to-player/proxy-environment/`。只为上游本轮认可的准入版与候选版提供下载。玩家通过独立 `ENV_PREFLIGHT` 连接请求指定版本的分块，失败时回源。预检不登记游戏身份。
- `PackPlan` 根据显式规则、文件名前缀和物理端元数据判断适用角色，再核对依赖和文件归属。中心与中转启动工具在 Loader 发现前生成独立模组目录，玩家同时准备计算端和渲染端两份清单。细节见[分端部署指南](ENVIRONMENT_ROLES.md)。

## 5. 区块注册表（registry 包，服务端）

- `ChunkKey(dimension, x, z)`；`ChunkRegistry`：`ConcurrentHashMap<ChunkKey, ClaimInfo>`。
- **申请规则（规范核心）**：`tryClaim(key, groupId)` 原子地检查目标区块 + 东西南北四邻
  是否被**其他组**占用；全部空闲（或属于本组）才授予。四邻即规范中的"缓冲层"。
- 释放：单区块 `release`、整组 `releaseAll`（主客户端掉线）。
- 持久化：`RegistryStore` 后端抽象（Phase 4）——默认 JSON（`player-to-player/registry/<维度>.json`，
  定期 + 关闭时写盘），可切 MySQL（见第 13.7 节）；内存表恒为权威。
- `PlayerTable`：玩家 UUID → 名字/维度/坐标/组/端级别，供跨组 tp 指令与消息路由（第 13.2 节）使用。
  **建行只有一个入口**：HELLO 握手（`HelloHandler` → `PlayerTable.declare`；玩家客户端的
  `clientId` 就是其 MC 档案 UUID，见 `WorldSession.onJoin`）。1Hz 的 `PLAYER_POS_UPDATE(32)`
  刷新坐标、角色指派/合并/分离刷新组与端级别、断连移除。位置上报与指令上送都要过
  "身份自洽"校验（`server.ConnectionIdentity`：上报的 UUID 或玩家名必须属于该连接所在组的
  成员）—— 玩家表落库后这些坐标会直接成为跨组 `/tp` 的落点，不校验就等于把落点交给任意
  已握手连接。组成员检查只核对本组归属。登录档案配对也不能证明组内主机忠实转述每一位成员的操作。

## 6. 算力（compute 包）

- `ComputeScore(cpuModel, localSingleCoreScore, geekbenchSingleCoreScore, geekbenchVersion,
  freeMemoryBytes, totalMemoryBytes)`。
- **排序键 = `rankScore()` = 本地单核微基准分**（确定性工作负载，每台机器跑逐字节相同的
  负载，是唯一可横向比较、且不依赖第三方页面的量）；**Geekbench 分只是参考值**
  （非官方搜索页查询，可配置关闭、失败无影响），仅在本地分缺失（旧节点上报）时兜底。
  *理由*：旧实现是"Geekbench 查得到就用 Geekbench、查不到才本地跑分"的二选一，
  两种量纲被直接混排比较 —— 查得到 Geekbench 的机器会系统性压过查不到的机器，
  选主结论与真实算力无关。`singleCoreScore()` 保留为 `rankScore()` 的兼容别名，
  JSON 新旧字段并存，故新旧节点混连时按旧字段排序的结论也一致。
- 主客户端资格 = 算力最高 **且** 可用内存 ≥ 服务端配置阈值（默认 0.5 GB，规范值）。
  全员都不达门槛时 `ComputeTable.selectPrimaryOrRelaxed` **确定性降级**为"算力最高者"
  （返回 `Selection.memoryRelaxed=true`，调用方记 warn）——宁可内存吃紧也不能让区块无人 tick。
- 服务端 `ComputeTable` 汇总所有在线客户端评分。**算力分配的候选集是涉及组的全部成员
  （含副客户端）**：规范"重新分配此区域中的玩家的客户端等级（主客户端和副客户端）"。
  但**接管方（合并的 newPrimary）受能力边界约束，只能是当前主客户端** ——
  副客户端没有集成服务端，接不了预同步；二者不等时退化执行并 WARN 归因（见第 12 节）。

## 7. P2P（p2p 包）

- **启动检测**使用同一 UDP 端口向多台公共 STUN 服务发送 IPv4 Binding 请求。客户端根据来源和事务号匹配响应，
  比较映射差异。全部无响应时记录 UNKNOWN，仅在本地无法创建 socket 时记录 UDP_BLOCKED。
- **会话地址交换**由中心协调。双方在 `P2P_KEY_REPORT` 声明 `sessionEndpoint` 且指纹齐备时，
  中心通过带请求号的 `P2P_ENDPOINT_EXCHANGE` 并行索取本轮地址。客户端在实际打洞的 socket 上查询映射，
  每种地址族最多保留一个有效响应。IPv4 查询无响应时，只有本地端口相同才保留启动时的地址作为候选。
  中心最多等待 2 秒，按原连接、请求号和会话号配对，临时地址不写回玩家的登录记录。
  任一方缺少能力时仍按登录记录交换地址。
- **IPv6** 由双方通过 `P2P_KEY_REPORT.ipv6` 声明。中心开启 `p2pIpv6` 且双方支持时才在准备请求中携带 `ipv6`。
  客户端并行查询两种地址，首种地址确认后最多再等 120 毫秒，总查询窗口仍为约 700 毫秒。
  `ip6` 和 `port6` 随本次准备应答和地址交换消息传递，保留原 IPv4 字段。只交换 STUN 观测到的全局单播 IPv6 候选。
- **UDP 探测**沿用约 5 秒的总超时，同一 socket 同时向可用的 IPv4 和 IPv6 发包。
  发起方按先收到有效 ACK 的路径发送 KEY，接待方在验证通过的 KEY 来源路径上回送公钥。
  迟到的 PUNCH 和 ACK 不能改写已选路径。仅一方有地址时，另一方先向它发送探测包，
  有地址的一方等待来包并向实际来源应答。双方都没有地址时直接报告失败。
  新流程须通过指纹校验和中心双端确认才向上层交付。客户端未领取的预留 socket 最多保留 5 秒。
- **加密通道**：X25519 ECDH 握手（JDK XDH）派生 AES-256-GCM 会话密钥；帧内嵌递增 nonce 防重放。
- **玩家配对**由中心核对原版物理服的 PLAY 档案与 HELLO。开启原版认证时自动要求配对，离线服可显式开启。退出重连权限单独限制，详见[登录与退出凭据](CONTROL_LOGIN.md)。
- **公钥登记**沿用 `P2P_KEY_REPORT`，增加同一把公钥的 X.509 编码附件。中心验证与指纹一致后才保存副本。撮合时缺少指纹会发送 `P2P_KEY_REQUEST`，3 秒到期仍缺少时拒绝本次连接。正式直连必须核对 UDP 收到的公钥与中心下发的指纹。
- **首次中转**通过 `P2P_USE_RELAY` 传递对端公钥、指纹和新的 `relayContext`。客户端各自建立会话并保护 `RELAY_FORWARD` 的业务载荷。中转可见路由头和传输时序。中心控制连接不在此加密层内，须保护中心和控制链路。
- **直连中途失效**时，同一条可靠流可以通过共享中转补帧。确认沿入站路径返回。完整尺寸 UDP 探活失败后切换。后续两次连续探活成功可切回。条件、限制和测试见[中转换路](verification/2026-12-27-live-relay.md)。

## 8. 服务端行为（server 包）

- `P2PServerService`：SERVER_STARTED 时启动 —— 计算环境哈希 → 启动控制端口 →
  注册全部消息处理器（env / registry / compute / relay 协助 / 日志）。
- **世界 tick 挂起**：`ServerLevelMixin` 在 `mode==SERVER && suspendWorldTick` 时于
  `ServerLevel.tick` HEAD 取消演算，**但保留 `getChunkSource().tick(hasTimeLeft, false)` 与
  `entityManager.tick()` 两个服务面调用**（区块发包/加载与实体装载），玩家可正常登录。
  （1.20.4 中区块发包、DistanceManager ticket 更新与实体分区加载都在 `tick` 内部，
  整体取消会让玩家永久卡在 "Loading terrain"，故必须保留这两个调用。）
- **出生点常加载禁用**：覆盖三条入口：
  1. `MinecraftServer.prepareLevels`（启动预热，`MinecraftServerMixin`）；
  2. `ServerPlayer.fudgeSpawnLocation`（每次登录，`ServerPlayerMixin`，受管组世界直接取消）；
  3. `ServerLevel.setDefaultSpawnPos`（`/setworldspawn` 或模组修改出生点，`ServerLevelMixin`）；
     只阻止新增永久 `START` 票据，保留旧票据移除、坐标/朝向保存及广播。
  启动与运行期常驻票据共用 `SpawnChunkPolicy`：服务端和中转服务端按
  `disableSpawnChunks` 配置禁用，受管组世界从 `arm` 阶段始终禁用，普通单人世界保持原版。
  首次建图寻找安全出生位置的短期加载，以及玩家真实出生、重生、视距所需加载仍保留；
  这些加载不等同于永久 `START` 票据。跳过 `prepareLevels` 后由中心票据索引和组端清单补做显式强加载恢复。
- **无人模拟**时，原版传送门票据和显式强加载随区块状态交接。最后一组完成退出、注册表排空后，
  中心可临时独占世界并启用原版演算。玩家回归时先冻结、写回、排空，再放行新主端申请。
  交接与原版时序差异见[一致性说明](CONSISTENCY.md)。
- **登录锚点 = 权威 playerdata 的真实位置**：`PlayerList.placeNewPlayer` 先
  `load(playerdata)` 再 `addNewPlayer`（区块 ticket），取消 fudge 后无需重排原版顺序。
  登录期区块加载有看门狗：5 秒 WARN（区块/阻塞组/调用栈）：60 秒且同一登录窗口
  仍有效时以 `LoginLoadTimeoutException`（**非 IOException**）异常结束该次加载
  （`LoginLoadGuard`）。不能用 IOException：原版 `ChunkMap.scheduleChunkLoad` 会把
  IOException 当作读盘失败并生成空 ProtoChunk，随后按种子生成（可能覆盖其他组数据）；
  非 IOException 的 CompletionException 才走原版“标记失败 + rethrow”分支。
  构造器 HEAD 的看门狗处理器为静态方法：此注入点早于 `super()`，不能使用尚未初始化的
  `this`；构造器正常返回即关闭防御窗口，实际登录窗口由 `placeNewPlayer` 重新开启。
- 日志收集：主客户端定期上传，存 `player-to-player/logs/<玩家名>-latest.log`。

## 9. 线程模型

- Netty 事件循环：boss 1 + worker N（`ThreadPools` 统一命名、守护线程）。
- `ThreadPools.io()`：文件扫描/哈希/磁盘 IO，**固定线程数 + 无界队列**（有界）；
  `ThreadPools.scheduler()`：心跳、注册表落盘等定时任务；
  `ThreadPools.compute()`：跑分等 CPU 密集任务；
  `ThreadPools.startBlocking(name, body)`：**长驻阻塞**任务（每通道接收循环、隧道泵、
  无限重试的断连清理/退出发布/加入与合并工作流）专用单线程；
  `ThreadPools.exitBarrierExecutor()`：EXIT_BEGIN 屏障任务（4 线程，与 io 池隔离）；
  `ThreadPools.hostSessionExecutor()`：主客户端接待入站 P2P 会话（4 线程，与 io 池隔离）。
- **铁律**：任何阻塞操作不得占用 MC 主线程 / Netty 事件循环线程；
  与 MC 世界状态交互一律回主线程（`server.execute` / `MinecraftClient.execute`）。

### 9.1 io 池为什么有界（勿改回 cached pool）

2026-10-14 实测：服务端一次会话内 `newCachedThreadPool` 累计创建 921 条 `p2p-io-*` 线程，
随后在 Netty 事件循环上抛 `OutOfMemoryError: unable to create native thread`，玩家控制连接
被掐断、组被解散。成因是"逐区块帧 → 每帧一个 io 任务"的洪峰：cached pool 在**提交线程内联**
`new Thread().start()`，无空闲线程就新建，而每条线程 ~1 MB 栈 —— 线程数无上界就是 native OOM。

现在：固定线程数（8~32，按核数）+ 无界队列（任务排队而非新建线程/拒绝）。
不设拒绝策略是有意的：上游有预卸载屏障、释放重试等"必须最终送达"的语义，
丢帧会变成无限重试风暴。队列持续偏深时由看门狗每 30 秒采样一次、超阈值打 WARN 暴露。

### 9.2 有界池下"池内任务等待池内任务"是唯一死锁风险（改动前必读）

已核对成立、改动 io 池容量或新增"任务内等待"前必须重新核对的等待闭包：

- `EXIT_BEGIN` 的**屏障任务**必须与业务帧分池，**且"发布屏障 + 入队任务"必须是原子步**
  （`ExitTransactionHandlers.beginSubmitLock`）。两条都是实测/blocker 级教训：
  ① 屏障在 BEGIN 任务入队**之前**就对 `writeRealtimeIfAllowed` 可见，任何"在 EXIT_BEGIN
  之前到达、却排在它之后出队"的 claim/上行/释放帧都会 join 这个屏障；这些等待者一旦占满
  io 池，排在队尾的 BEGIN 任务永远拿不到线程去 `complete` 屏障 —— 固定线程池下是**永久
  死锁**（无界 cached pool 时代每条任务都新建线程，掩盖了这个结构问题）；
  ② 若发布与入队可分（同一 clientId 两条连接并发到达），屏障链会**反序**：T2 等的是只能由
  排在它后面的 T1 完成的 B1 —— 屏障执行器线程数不足即死锁，单线程执行器会立刻暴露。
  装配点：`P2PServerService` 注入 `ThreadPools.exitBarrierExecutor()`（4 线程固定、FIFO，
  既不是单线程（一条卡住的登记会冻结所有客户端的退出登记），也不是"每帧一条专用线程"
  （EXIT_BEGIN 是网络帧触发的））。
  *残留*：BEGIN 任务内有对断连清理等外部条件的无界等待（`disconnectCleanups.await`），
  极端情况下可占住若干屏障线程；disconnect 路径还会在 Netty 线程上 `awaitPendingBegins`，
  等待有上界但可能阻塞事件循环数十毫秒 —— 属既有设计，改造需连同断连状态机一起动。
- `EXIT_BEGIN` 任务自身 join 前一个 BEGIN 屏障 —— 前序任务 **FIFO 先出队先执行**，
  链头永不等待，故只要池内有 ≥1 条线程可推进即可；
- claim/release/上行任务 join 自己客户端的 BEGIN 屏障 —— 屏障由 BEGIN 任务完成，
  而 BEGIN 任务只取会话条带锁（等待方在进入业务锁**之前**等待，见
  `ExitTransactionHandlers.writeRealtimeIfAllowed` 的调用位置约定）；
- 接待入站会话（`GroupHost.accept` → 读会话头）走 `hostSessionExecutor()`（4 线程）：接待要
  阻塞等对端发会话头（最长 15 秒），放共享 io 池会占满名额饿死区块上行，而"每会话一条
  专用线程"又会被对端反复请求放大成线程无界 —— 故用小池 + 队列，并以
  `MAX_HOST_SESSIONS` 名额（含隧道生命周期，隧道终止回调归还）硬顶；
- 上游环境同步循环（首轮与定期轮次）都曾用"池内任务等池内任务"的写法，已迁到
  `startBlocking`；
- **磁盘等待仍占用本池线程**：IOWorker 队列、`flushWorker()`、Journal `force(true)` 都是
  在池内线程上同步阻塞的调用 —— 它们不依赖别的池任务才能完成（不构成死锁），但确实把
  线程占住，这正是"容量按下游串行点选"的原因；
- 断连清理、退出发布、加入/合并工作流等长驻任务一律走 `startBlocking`，**不进 io 池**。

因此容量按"下游串行点"而不是"任务总数"选：fsync、批次 WAL 锁、区块分片锁都是串行的，
线程再多也只排队。

### 9.3 "逐区块一次 fsync"的现状与真正杠杆（2026-10-14 结论）

运行期上行/释放三条路径（`CHUNK_DATA_UPLOAD`、`CHUNK_DATA_BATCH`、`CHUNK_RELEASE`）
**都在 `ChunkDataHandlers.durableBatchLock` 内完成 append + force**，即彼此天然串行 ——
所以在 `DurableChunkJournal` 内做 group commit（聚合多次 append 共用一次 force）
**对逐区块热路径没有收益**（没有可合并的重叠窗口），只会在退出/`appendExitCommit`
等本来已是整批的路径上增加风险。

两条逐区块 force 链的真实构成（`chunks.wal` 每区块一次 + `registry/mutations.jsonl`
每次释放一次）在**同一把锁内**，靠"减少临界区个数"才能合并：

1. **已否决的做法**：客户端 `ChunkUploadService` 的"单区块滞留窗口"（短等若干毫秒等更多
   区块入队再发批次）曾短暂实现后<b>撤除</b>。原因：卸载存盘的 enqueue 会被
   `claimedPredicate` 过滤（释放 ACK 已在同一临界区摘除 claim），而原版自动存盘是
   <b>同一 tick 内同步入队</b>的，工作线程醒来时批次通常已经攒好 —— 滞留省下的基本只有
   每个洪峰的首帧，却给孤立区块白加一次延迟。
2. **未落地**：把服务端的逐区块帧改成"队列 + 成批工作线程"，一次临界区内处理 K 个区块
   （含 `RegistryMutationJournal` 的第二条逐条 force 链）；需要先有并发度量（io 池队列
   深度看门狗已就位）再决定。
3. **顺带见效的一条**：世界身份修复后，干净区块的释放不再携带最终 NBT
   （`requiresInitialWrite` 不再全场为真），释放路径的 force 次数自然减半。

## 10. 兼容性原则

- 不改动原版存档格式与网络协议语义；Mixin 全部配置门控（关掉即回退原版行为）。
- 不引入第三方依赖：Netty/GSON 用 MC 自带，加密用 JDK，HTTP 用 `java.net.http`。
- Mojang 官方映射；`src/main` 不得引用客户端专用类。
- 当前控制协议为 **v15**，升级和存档隔离见[一致性说明](CONSISTENCY.md)。
- v4 引入了以下退出与回执字段。`EXIT_COMMIT` 增加 `writtenChunks[]` 并取消新事务的
  preserveExisting 区块帧；`CHUNK_RELEASE` 增加稳定 `releaseId`，新增
  `CHUNK_RELEASE_RECEIPT_CONFIRM(29)`。这是显式的不向后兼容变更，v3/v4 节点握手时
  直接拒绝混连。
- 指令路由改造（第 13.2 节）只做**加性字段**（`dimension`/`x`/`y`/`z`/`sourceUuid`/
  `origin`/`messageJson` 等）与**新增消息类型**（`PERMISSION_RELAY(72)`），不升
  `Protocol.VERSION`。但 `COMMAND_RELAY` 的语义变了（"本地失败才上送"→"全量上链"）：
  混版本时两个方向都会出错（重复执行 / 发起组漏执行），**升级时各端一起更新**
  （§13.2.1 表 7）。

## 11. Phase 2：组世界（集成服务端接管 + P2P 隧道 + 区块数据面）

### 11.1 加入流程全景

```
客户端 JOIN 物理服务端（Phase 1 会话：HELLO → 世界文件夹 → 环境同步）
  → ROLE_REQUEST(33) → 服务端 RoleAssignHandler：
      读 playerdata/<uuid>.dat 的 Pos/Dimension（无存档用主世界出生点）定位目标区块
      → 目标区块+四邻被某在线组占用 → secondary（附 primaryClientId）
      → 否则 → primary（GroupTable 建组，groupId == 主客户端 clientId）
  → ROLE_ASSIGN(31) 回到客户端：
      primary  → LocalWorldLauncher：校验实例和恢复代次，按中心字段快照安装本地存档
                 → GroupRuntime.arm() → 编排性断开 → WorldOpenFlows 打开本地世界
                 → SERVER_STARTED 时 GroupRuntime.tryAttach 接管 → GroupHost 发布 LAN 端口
      secondary → SecondaryJoiner：先挂会话监听器再发 P2P_CONNECT_REQUEST(40)
                 → 打洞成功（或 P2P_USE_RELAY(43) 中转降级）拿到 P2PTransport
                 → ReliableChannel 上送会话头 {op:"tunnel_join"} → 本机 127.0.0.1 随机口
                 TCP 隧道（TcpTunnel）→ 编排性断开 → ConnectScreen 连隧道口进主客户端世界
```

- **编排性断开**：`WorldSwitcher` 的一次性切换旗标让 `WorldSession.onLeave` 跳过会话
  拆除；副客户端连隧道口触发的 JOIN 由隧道端口登记（`isTunnelAddress`）跳过。
  与物理服务端的控制连接活到组世界全程（区块申请/上行/位置上报都走它）。
- **退出时序**：主客户端先停止新 claim，并等待所有普通预卸载屏障完成，再冻结剩余
  ownership 清单。随后才允许集成服务端停止；停服 saveAll 产生的最后脏快照继续进入
  未确认集合。`SERVER_STOPPED`（detach）构建增量 bundle 后经 stopListener 补拆，
  控制连接只有在物理服确认完整退出事务后才关闭。

### 11.2 区块申请门控与数据面（规范"特殊的区块加载"）

- **世界身份（`world.WorldIdentity`）**：世界文件夹键只有 `IP+世界名`，换世界后若不比对身份，
  客户端会沿用旧本地存档、服务端会沿用旧 WAL，造成双向静默污染。身份 = level.dat 的
  `Data.WorldGenSettings`（缺失时回退 `RandomSeed`+`Generator`）递归规范化后的 SHA-256；
  刻意不含 `DataVersion`/`LastPlayed`/内嵌玩家（每局都变，算进去会每次加入都误判）。
  计算端通过 MetadataFiles.prepareSave 同时核对生成哈希、世界实例和恢复代次，隔离无法确认来源的旧目录。
  中心服通过 WorldIdentityMarker.bind 核对世界实例标记，
  换档时隔离旧状态。未标记且存在非空运行目录时拒绝继续载入。
- **加载门控**在原版 `scheduleChunkLoad` 读取时等待上一代释放确认，再按目标格与四邻申请。
  授予后等待该键的合并发布，有中心数据就读取中心的权威快照，否则取已提交的继承数据。
  只有明确缺块才按种子生成。附属列和地形在同一主线程回调内安装，成功后才把占用交给原版。
  读取失败或 holder 真正转入无票据的待卸载表时，取消尚未交付的那一代，迟到授权按回执释放。
  已交付的区块仍须最终写回。`isExistingChunkFull` 为保存而做的本地探测不会申请占用。
- **旧地形重载**仅在原版允许独立读取、生成半径大于零且父阶段未结束时，先等本列的数据。
  阶段不足直接继续原版生成。阶段足够时保留父阶段并回到原版加载路径。光照票据、
  实体与方块的模拟距离不变。调试日志 `player_to_player/chunk-load` 按维度每 512 次成功读取汇总。
- **移动时的申请顺序**由计算端按同一玩家连续两段实际位移判断。急转、大幅跳变、停下、
  冻结和跨维度都会丢弃旧方向。只给同一片视野及生成边缘内的现有申请带可选的
  `forward`。中心在同一连接内连续优先取出至多三个前方任务，再取一个普通任务。
  占用检查、登录直通、释放和其他组的排队位置保持原规则。不会因预测添加票据或触发合并。
- **移动检查**在原版处理玩家和受控载具的移动包时检查水平碰撞箱扫过的区块。
  前方缺授权或未达到 FULL 时发位置纠正。检查不添加票据，也不改变登录和指令传送入口。
  普通、箱子和漏斗矿车在轨道对齐前同时检查对齐和沿轨移动。前方没准备好时保留水平动量。
  脱轨时只暂停受阻的水平位移，保留下落与原版阻力。
- **闲置世代外圈**在同维度 400 tick 没有新读取后开始检查。只主动归还仍停在
  `STRUCTURE_STARTS`、没有直接票据或加载中实体的缓存。保存链未完成、已有卸载积压、
  元数据未就绪、断联、冻结或分离期间暂停。每 tick 至多八列，最多占用 32 个在途释放名额。
  新读取会重置等待期。原版仍持有调度槽，下一次真实读取重新取得授权和最新存档。
- **继承占用**若从未读入且缺少本轮快照，通过 `IDLE_TICKETS` 的可选字段
  `reviewInherited` 每次复核至多 128 个坐标。中心根据最新 WAL、票据和归属返回
  `idleTerrain`，缺少证明就保留原占用。回复只对当前批次和接管代次有效。释放前再核对
  本机的请求、票据、持有者、交接和在途写回，最后等待中心的释放确认。
- **延迟装载**在读取 FULL 存档但未执行原版 `runPostLoad` 时，保存需解开
  `ImposterProtoChunk`，保留仍在回调里的方块实体、旧格式内嵌实体和居住时间。若原来的光层
  尚未齐全，撤销光照完成标记。延迟回调完成后只使用内存中最新内容，包括移除后的空列表。
- **实时上行（ChunkStorageMixin.write @HEAD 旁挂）**：`ChunkStorage.write` 是区块落盘
  实时捕获点。最终写回由释放流程负责，其余正常存盘上行
  CHUNK_DATA_UPLOAD(24)——与原版 unsaved 脏标记语义对齐，天然去抖；
  `ChunkUploadService` 按区块合并 + 有界队列 + 单 io 工作线程，绝不反压主线程。
- **预卸载屏障**在原版卸载回调内核对待卸载 holder 和原版存盘任务。
  已重新启用或仍在变更的 holder 交给原版处理。确认卸载时在服务器线程捕获最终态，
  原版可以清理内存。释放 ACK 到来前，同坐标新加载必须等待，预同步仍可取得在途快照。
  新生成、脏、继承或未确认的区块需写回，已有中心基线的干净区块只发释放。
- **原子写回释放**：服务端对同一 ChunkKey 的实时上行、退出写入与最终释放共用分片锁；
  CHUNK_RELEASE 在锁内严格执行“先查 `releaseId` 回执 → 最终 NBT 写回并 flush → 单条 WAL
  同时建立成功回执并删除 ownership → 解锁”。正 ACK 丢失或服务端重启后，相同操作直接
  重放原 ACK，不再次写 NBT，也不会因 ownership 已删除而永久卡住预卸载。迟到实时上传
  只能先于最终写回完成，或在释放后因所有权消失而被拒绝，不能覆盖最终态。
- **回执回收**：客户端收到正释放 ACK 后清理旧上传状态，允许该坐标再次申请。随后在
  后台可靠重试 `CHUNK_RELEASE_RECEIPT_CONFIRM(29)`。确认不增加卸载 RTT；服务端在内存删除
  回执并随周期 checkpoint 批量落盘，避免每次卸载增加第二次 fsync。服务端在释放请求进入
  IO 队列前按 `releaseId` 计数；即使 confirmation 已到达，也必须等该 ID 的所有已接收请求
  （包括仍在排队的旧重试）排空后才真正删除回执，防止迟到请求误释放同组重新 claim 的新区块。
  确认删除前崩溃最多让已无害回执暂时复活，重复确认仍成功；整组退出/断连也会统一清理。
  checkpoint 按“WAL 屏障 → ownership 快照 → 回执原子快照 → 清 WAL”落盘，覆盖双文件崩溃窗口。
- **MCA 单区块写回（服务端 ChunkDataHandlers）**：不自实现 MCA 格式，直接走服务端
  自身存储栈 `level.getChunkSource().chunkMap.write(pos, tag)`（IOWorker 线程安全，
  region 内单区块定位写入）。校验：占用组核对、解压上限 64MB、xPos/zPos 一致、
  DataVersion 不高于本服。**物理服务端自身存盘已取消**（ChunkMapMixin.save @HEAD，
  SERVER 模式 + suspendWorldTick 门控）：登录期加载的陈旧内存区块永不写盘，
  MCA 唯一写入来源收敛为客户端上行，消灭覆盖竞态。
- **位置上报**：集成服务端每 20 tick 把组内全部玩家（主 + 副）的 uuid/名字/维度/坐标经
  PLAYER_POS_UPDATE(32) 上报服务端玩家表；服务端按"本组成员自洽"校验后才写入（第 13.2 节
  的身份绑定；名字字段用于覆盖离线/开发环境下集成服派生 UUID 与档案 UUID 不一致的情形）。

#### 11.2.1 服务端数据基线与增量退出

- 每个 claim 保存 `hasServerData` 基线；任意实时 CHUNK_DATA_UPLOAD 正 ACK 后转为已知。
  实时上行按对象版本确认，旧 ACK 不能清除同键后来产生的新快照。
- 正常退出的 `ExitManifest.chunks` 仍是完整 ownership 清单，用于原子整组释放；
  `ExitBundle.writtenChunks` 只包含最后一次物理服确认之后仍未确认的区块。干净清单项
  隐式保留服务端现状，不再发送 preserveExisting 帧，也不在服务端逐项读 region。
- `EXIT_COMMIT` 持久化排序后的 `writtenChunks[]`。服务端要求本轮 received 集合与声明
  集合完全相等，只读取并应用这些暂存文件，全部区块完成后统一 flush 一次，再释放完整
  manifest。事务在 committed 后崩溃时可按该计划准确恢复。
- 旧事务 JSON 缺少 `writtenChunks` 时进入 legacy disposition，继续识别旧 data/marker
  暂存格式；在线协议不兼容，因此 `Protocol.VERSION=4`。
- 退出统计日志记录 `ownedChunks`、`writtenChunks` 和最终压缩字节数，便于确认耗时是否
  随脏区块量而非 ownership 总量增长。

### 11.3 P2P 隧道传输栈

```
MC 原版 TCP 协议字节
  └ TcpTunnel        本机环回 socket 双向泵（副端 listen 127.0.0.1 backlog=1 / 主端 connect LAN 口）
    └ ReliableChannel ARQ 可靠流：DATA/ACK/FIN，1200B 分片，发送窗 256，
      接收缓冲 4MB 流控（扣住 cumACK 反压对端），RTO 400ms~4s 指数退避
      └ P2PTransport   直连 P2PChannel（UDP + AES-256-GCM）或 RelayClient（中转转发），上层透明
```

- **中转降级编排（P2PBrokerHandlers）**：按 sessionId 跟踪撮合，任一方 P2P_RESULT(42)
  失败且中转可用（与 HELLO_ACK 同口径的端点计算）→ 向双方发 P2P_USE_RELAY(43)，
  双方经 `RelayConnector` 共享中转连接各建 RelayClient（同 sessionId）；
  `P2PSessions` 的会话监听器对直连/中转一视同仁地回调"会话就绪"。

### 11.4 Phase 2 已知边界（Phase 3+ 收口）

- ~~角色指派固定"既有主客户端不动摇"~~ → Phase 3 已收口：算力更强者加入指派为主，
  合并流程随区块申请自动触发（见 12.2）；
- 游离实体（poi/、entities/ 独立存储）不跨端同步 —— 方块实体（箱子等）在区块 NBT 内不受影响；
- ~~玩家背包在组世界内由主客户端存档保存，不回传物理服务端~~ → Phase 3 已收口：
  PLAYER_DATA_UPLOAD/REQUEST 数据面 + 预同步 PLAYER 记录（见 12.3/12.5）；
- ~~副客户端渲染区域与组无重叠 10s 的分离（split）未实现~~ → Phase 3 已收口（见 12.5）。

## 12. Phase 3：合并与分离（预连接→预同步→原子切换）

### 12.1 协议扩展（80-89 段）

v15 增加了可协商的设备依赖路径。详见[演算兼容指南](SIMULATION_COMPATIBILITY.md)。`HELLO` 和 `HELLO_ACK` 交换 `simulationLinks=1`，只有双方支持且未固定单组的计算端会发送 `SIMULATION_LINKS(122)`。中心在登录准入时固定计算角色策略，`singleComputeGroup` 应答、角色选择与中心分离拒绝使用同一个有效值。最新发布的候选版不能改变活跃组的决定。

- `SIMULATION_LINKS` 使用有请求号的控制帧。报告包含 `saturated` 以及 `links` 数组，每边是一对规范区块键。响应的 `contacts` 最多 64 项，每一项包含目标组和两端坐标。它不改变组表、票据、授权或世界日志。
- 依赖触发的 `MERGE_REQUEST` 与复核项增加 `dependencyFrom`。源列必须属于申请者，`requestedChunk` 与 `blockingChunk` 都是相同的目标列。普通五格拒绝、探测以及机器依赖不能互相冒充。中心在登记计划和启动预同步时分别核对会话、组代次和两列的授权对象。
- 分离将局部依赖的连通分量纳入玩家分组。对离组区域、全组重载和排空中的新边再次复核。准备后首次发现跨界即令原预约失效，需按原分离协议取消。合并、退出和故障接替仍使用原来的持久化屏障。

```
MERGE_REQUEST(80)   C→S 合并申请（真实区块阻塞或跨组设备依赖）
MERGE_PLAN(81)      S→C 合并计划（算力分配选出 newPrimary；双方主客户端各一份）
MERGE_PROGRESS(82)  C→S 阶段回报（presync_started/snapshot_done/caught_up/switched/failed）
MERGE_ABORT(83)     S→C 中止（任一方失败/掉线/超时；A 继续运行）
MERGE_COMMIT(84)    S→C 提交（新组最终成员视图；副客户端据此重定向隧道）
SPLIT_REQUEST(85)   C→S 分离申请（主客户端检测达标后发；携带迁移区块清单）
SPLIT_ACK(86)       S→C 分离确认
PLAYER_DATA_UPLOAD(87) / PLAYER_DATA_REQUEST(88) / PLAYER_DATA(89)  玩家数据面
```

### 12.2 合并全景（server.MergeCoordinator + client.MergeClient）

```
主客户端收到真实的区块占用冲突
  → MERGE_REQUEST 携带申请格和实际阻塞格，同一目标组只保留一个在途请求
  → 中心校验当次拒绝记录、当前所有权、成员资格、冷却和互斥，再按算力选主
  → MERGE_PLAN 下发双方，A 为让出端，B 为接管端
  → 预建 P2P 或中转通道，双方回报 transport_ready
  → 中心通过 MERGE_PROGRESS 询问仍被对方阻塞的区块，按组最多复核 64 对
  → 任一方向仍有真实占用冲突，经注册表确认后发 MERGE_START
  → A 发送快照和增量，B 接收。中心核对尾部摘要和检查点，持久化后切换归属
  → MERGE_COMMIT 广播新组
  → A 关停集成服务端（suppressNextStopTeardown 保住控制连接）
    → SecondaryJoiner 经隧道加入 B（Phase 2 同一条管线）
  → 原 A 组副客户端收到 MERGE_COMMIT 后主动向 B 发起 P2P 重定向
```

- **触发面二**：算力更强者加入世界（RoleAssignHandler 指派其为主 → 其区块申请
  必然被占用组挡住 → 走上面同一条链路），规范"加入玩家算力更强则合并"零专用协议。
- 如果预连接完成时需求已经消失，中心撤销计划，通知双方重试，不消耗失败冷却。
  真正的传输失败仍保留组对退避。进入提交阶段后，已提交决定不可撤销。
- 这一阶段的合并流程沿用当时的 v12 和原有消息编号。`mergeable`、`requestedChunk`、`recheckContact`、
  `startReceiver` 等字段可选。旧申请端缺少反向核对能力时，中心仍检查本次真实拒绝和当前归属。
  建议各端一起更新以启用双向复核。

### 12.3 预同步（group.PresyncSender / PresyncReceiver / PresyncProtocol）

- 原主 A 建立传输前检查存活玩家脚下区块是否已获准并达到 FULL，缺列时通过短期票异步申请。
  普通预同步先登记 PresyncTaps，按批次采集快照、追赶增量，再冻结 A 并采集最终态。
  冻结期间保留区块服务和网络处理，避免全量存盘等待尚未授权的区块。
- 玩家记录必须覆盖迁移名单。发送端、接管端 B 和中心统一用 PlayerStateNbt.requiredAnchor
  校验。存活玩家的落点必须包含在最终检查点中。已死亡或正在通关返回的玩家可单独交接，
  旧坐标只保留为存档信息，不授予旧区块写权。接管端登录时跳过旧世界实体追踪和视距票。
  中心通过 MERGE_COMMIT 的可选字段 detachedLogin 通知本人，匹配隧道的 JOIN 即可结束重定向，
  避免重生落点还需第三组授权时互相等待。
- 中心先耐久保存冻结检查点、核对权属和双方摘要，提交后 B 才发布继承区块和玩家文件。
  原主提交后保持冻结直到退休。中止只解除本次事务的冻结。
- 如果预同步失败且冲突仍在，两位主端都在 transport_ready 声明支持 boundarySync 时，
  中心可在新事务的 MERGE_START 中启用冻结边界同步。B 先冻结并确认空快照，
  A 再冻结并发送完整最终态。双方沿用全部提交校验。此阶段中心超时为 30 秒。
  同一组对连续失败期间只尝试一次双端冻结，重试间隔从 3 秒递增到最多 60 秒。
  成功、复核发现冲突消失或连续 120 秒未失败时重置。建议各端同步升级。

### 12.4 会话复用与所有权（P2PSessions.initiator 标记）

SessionListener 增加 initiator 参数（P2P_USE_RELAY 也随帧下发）：主客户端同时
是"被动接待方"（GroupHost，只认非发起会话）与"主动发起方"（MergeClient 预连接，
只认自己发起的），两类监听器按标记分流，互不误抢。

### 12.5 单端分离（group.SplitMonitor）

- 单端分离是第 13.5 节连通分量大小为一的情形。每秒检查一次候选，仍须持续远离 10 秒。
  已确认准备的事务每 tick 检查进度。网络请求保持单次在途，异常时查询事务状态。
- 优先移交完全独立的生成区域。若双方普通 FULL 范围及保存链已就绪，可以先按离组者
  视距外加四圈检查能否单独交接一整座加载岛。若仅原版生成外圈相连，允许保留原组连接，
  留组玩家仍保有至 BIOMES 的全部需求。离组预约和四邻必须避开此范围，且不能有特殊票据。
  仍不能安全分开的情形沿用整组重载或延后重试。
- 仅在分离已冻结并确认离组成员离开后，才可清退交接范围内遗留的内容。每批至多 32 列。
  `GenerationFringe` 检查周边保存链、待卸载、直接票据及实体状态。
  `ChunkMapMixin` 在一次原版卸载调用内用 `updateChunkScheduling` 降级并恢复传播等级。
  原版未处理的旧实例重新取回，完成卸载的坐标保留空调度槽。撤销或提交结果未知时停止清退。
- 提交要等玩家最终存档、区块释放回执和元数据确认。新组再申请所需区块，并从中心读取最终态。
  留组免重连仍有冻结窗口，离组成员仍须进入新的计算进程。

### 12.6 注册表迁移原语（ChunkRegistry）

- `migrateAll(from, to)`：整组占用原子改挂（合并提交用）—— 相比"释放再申请"
  不存在第三组趁隙抢占的空窗；
- `migrate(keys, from, to)` 是定向迁移接口。当前分离路径采用最终写回、释放和重新申请。

## 13. Phase 4：指令/聊天路由、特殊加载、组分离、日志与 MySQL

### 13.1 协议扩展（只增不改号）

```
CHUNK_PROBE_REQUEST(27) / CHUNK_PROBE_RESPONSE(28)
    只读归属探测：与 tryClaim 同一套"目标+四邻缓冲"检查但不登记占用。
    传送门预检与珍珠交接判定共用（预申请会泄漏永不释放的占用，探测无副作用）。
GROUP_WORLD_READY(34)   C→S 主客户端组世界完成 LAN 发布的就绪通告
COMMAND_RELAY(70)       指令全量上链 / 转发执行 / 聚合回执（三种载荷靠 JSON 字段区分，见 13.2）
CHAT_RELAY(71)          聊天全网分发 / 跨组私聊（privateTo）
PERMISSION_RELAY(72)    S→C 权限下发（组成员 → ops 真实等级；本地权限位落地用，见 13.2）
PEARL_HANDOFF(90)       珍珠交接（json 带目标组/维度/抛出者；binary 透传 gzip NBT）
PEARL_LANDED(91)        珍珠落点回报（回程给抛出者所在组，落地=小型 tp）
```

### 13.2 指令路由（client.mixin.CommandDispatchMixin + group.CommandRelayClient + server.CommandChatHandlers）

口径（2026-10-15 定稿）：**全量上链 + 服务端唯一裁定 + 分组执行**。
规范链路"副→主→中转服务端→服务端→其他的主客户端→其他的组客户端的副客户端"即由
这条链路承载（中转端不持业务状态，控制连接本就可经中转桥接，链路上它是透明的）：

```
玩家（主/副客户端）在聊天栏敲指令
  └ 集成服务端 ServerGamePacketListenerImpl.performChatCommand（原版签名校验之后）
    └ CommandDispatchMixin：本地执行那次 Commands.performCommand 调用前拦截
      → 无条件上链，本地不执行（副客户端的指令经隧道汇聚到主客户端集成服，同一入口）
        COMMAND_RELAY 上送（playerUuid / playerName / command / dimension / x,y,z）
        └ 服务端 CommandChatHandlers（权限唯一裁定的地方）：
            ① 身份自洽（ConnectionIdentity：必须是本连接所在组的成员）
            ② 以发起者真实 ops 等级解析原版指令树（requires 由原版裁定；
               解析不通过 → 回原版报错文案"在原版中不合理的指令是不会被执行的"）
            ③ 三个特例：/list（玩家表答全网玩家）、/tp <玩家名>（玩家表解析出坐标，
               由发起端本地 teleportTo）、/msg <玩家名> <文本>（跨组私聊投递）
            ④ 3/4 级指令（2 级权限下解析不通过）→ 在服务端执行，结果文案回发起端
            ⑤ 0-2 级指令 → 形状规则 + 归属预检决定目标组，转发执行（权限钳到 2）
          └ 目标组主客户端执行一次：发起组用【发起玩家实体】当指令源，
            其余组用虚拟源（该维度出生点、entity=null）
            └ COMMAND_RELAY 应答（executed / message）
      └ CommandAggregator 聚合：首成功 → 执行端的消息；全失败 → 发起组那次的报错
        → 发起端把回执显示给玩家（action=teleport 时改走本地传送）
```

- **拦截点为什么选数据包入口**：只有"玩家敲的指令"经过 `performChatCommand`
  （聊天栏与 F3+F4/F3+N 同一条路）。告示牌、命令方块、数据包函数与第三方程序化调用
  不经过它 —— 它们照旧在本地按服务端下发的真实权限位执行（第 13.2.2 节）。
  注入位置在**本地执行那次调用点**而非方法 HEAD：原版的签名/LastSeenMessages 校验
  与失败处理照常执行，取消的只是本地执行这一步。
- **选择器与执行上下文**由 `group.CommandRouting` 检查。未重绑的 `@s`、`@p`、`@r`、相对或局部坐标、缺省位置或目标、空间筛选和有限数量选择器只留在发起组。这样不会在每组出生点重新计算距离或把 `limit` 应用多次。有限结果集不做跨组全局排序。
  `execute as @a run tag @s add online` 的 `@s` 已由前一层重新指定，每个组对本组成员执行一次。`at`、`positioned as` 和 `rotated as` 不重绑实体。先前的源依赖、坐标预检、函数和维度限制仍有效。
- **换组期间的命令**在新计算服尚未接通时获得明确的未执行应答。只有带完整落点且确认未执行的传送可以重询，进入计算服后还须等实际玩家实体和地形都已就绪。若发令人在等待期间换组且声明了 `commandRouting >= 2`，中心把文本直接发给本次登录的控制连接，旧计算服只收有号的空回执。离线后不补投到新登录。
- **在线名单**由中心响应 `list` 和 `list uuids`。玩家、专用服控制台及 RCON 使用同一份玩家表快照。
- **归属预检（挂死守则）**：指令影响的<b>区块包围盒</b>必须整体落在同一个组手里，
  才发给那个组（`ChunkRegistry.ownerOf` + `server.CommandOwnershipRouter`）。
  理由是实测的冻结机制：集成服务端里 `Level.getBlockState` 等路径会在主线程
  `managedBlock + join` 等区块加载，而"本组不持有、被其他组占用"的区块其加载 future
  永远悬置（门控无限重试）⇒ 主线程<b>永久忙等</b>（集成服没有 watchdog）；
  组内玩家视野里的区块本来就有 PLAYER 票，所以"执行到别人的区块"随时可复现。
  四条分支：
  ① <b>单一持有组</b> → 只发它；② <b>无人持有</b> → 交回发起组按需申请（与原版本地执行
  同一条加载门控），但先"预演认领"：若包围盒里有<b>本组认领不了</b>的无主区块
  （侧邻属他组的死区块）就拒绝 —— 那种区块对全网都不可认领，执行必然忙等；
  ③ <b>跨多个组</b> → 拒绝（没有任何一个组能整体执行）；
  ④ <b>包围盒过大</b>（> 8192 区块）→ 拒绝（防"一个巨大 /fill 把预检变成 DoS"）。
  **包围盒而不是逐点**：`/fill`、`/clone` 只声明角点、`/place jigsaw` 还会向外延伸，
  内部区块不属于任何实参 —— 只查角点会漏掉"角点在本组、内部在他组"的形态。
  相对/局部坐标（`~`/`^`）由服务端用<b>发起者上报的位置与朝向</b>结算成绝对方块坐标，
  所以"<b>引用执行上下文</b>的指令"同样要过这道预检（越界时干净拒绝，
  而不是让发起组就地冻结）。
  接收端在执行前再按服务端核过的持有区块清单（`ownedChunks`）复核一次，
  兜住"服务端预检 → 实际执行"之间的归属变化（合并/分离/退出期间）。
- **身份归一**：上链的 `playerUuid`/`playerName` 必须<b>配对命中</b>本连接所在组的
  某个具体成员（`server.ConnectionIdentity.canonicalMemberId`），并归一到该成员的
  档案 UUID：集成服里经隧道加入的副客户端实体 UUID 是<b>原版离线派生值</b>，
  直接按上报 UUID 落行会一人两行（`/list` 重复计数、`/tp` 落到 0,0,0 的幽灵行）；
  按名字兜底时要求"上报 UUID 恰是该名字的离线派生值"，不允许把 A 的 UUID 与 B 的
  名字拼起来用（否则组内任意成员都能借外部 op 的 UUID 换取 3/4 级执行）。
- **维度核对**：发起组执行前比对"玩家此刻所在维度"与上链时自报的维度，不一致即拒绝 ——
  否则越界预检查的是另一个维度的注册表，等于没查（穿传送门或谎报维度都能绕过）。
- **混版本能力位**（加性协议字段 `commandRouting`）：客户端 HELLO 声明该位、
  服务端 HELLO_ACK 回带该位；服务端只按新语义处理声明过的连接的上送（老客户端
  只会上送"本地失败"的指令且本地已执行过 ⇒ 忽略即可，避免重复执行），
  客户端只在 ACK 里看到该位才拦截本地执行（老服务端 = 保持老行为，不会漏执行）。
- **权限两套口径**（不可混，第 13.2.2 节）：
  ① <b>本地权限位</b> = 服务端 ops 名单的<b>真实等级</b>（`PermissionRelay` 下发、
     `LocalPermissions` 落到该组主客户端的集成服务端）；
  ② <b>跨组广播执行的权限</b> = `min(真实等级, FORWARD_PERMISSION_CAP=2)`。
- **回执聚合**（`server.CommandAggregator`）：首个成功即回"执行端的消息"；全部失败回
  发起组那一次的报错（发起组也在执行集合里，它的失败文案就是规范说的"本地的报错信息"）。
  执行侧输出统一经 `group.CommandFeedback` 收集回传、**不直发玩家** —— 玩家看到的输出
  只有这一条回执；代价是本地报错从"立即显示"变为"回执后显示"（每条指令一次 RTT）。
- **错误文案本地化**：解析类报错（未知指令/权限不足）随回执附带可本地化组件 JSON
  （`messageJson`），玩家端显示的语言与真人原版一致。

#### 13.2.1 边界与已知取舍（改这条链路前先读）

| # | 边界 | 说明 |
|---|------|------|
| 1 | 选择器只在本组解析 | `@a`/`@e` 类指令在各组各解析一次（符合"每组各执行一次"）；跨组选择器（"全网最近的玩家"）不实现，`@s`/`@p`/`@r` 归发起组。**规范剩余的"选择器跨组"差距在此明确记为范围外** |
| 2 | 指令集以物理服务端的树为准 | 集成服专属指令（如 `/publish`）不在物理服树里 → 上链后被判"未知指令"并回原版报错 |
| 3 | 3/4 级指令的组侧副作用未实现 | `/save-all`、`/stop`、`/reload` 目前只有服务端侧效果 + 回执；"通知各组刷盘/有序退出/重载"属独立子系统（后续阶段） |
| 4 | 3/4 级指令真的会在服务端生效 | `/stop` 会停物理服务端、`/ban`/`/op` 会改名单 —— 这是定稿口径（"3/4 级指令在服务端执行"）；3/4 级指令绝不跨组 |
| 5 | 客户端半可信 | 身份绑定只保证"同一连接自洽"（UUID/名字属于本组），挡不住被改造的主客户端冒用本组他人身份；权威只有物理服务端的权限裁定期 |
| 6 | 落权是纯内存、按会话 | 集成服从不读 `ops.json`（`PlayerList` 构造器不 `load`）；`StoredUserList.add` 会顺手把文件写到进程 CWD，但没有任何回读路径（无害副作用），世界关闭即随实例销毁 |
| 7 | 混版本节点安全降级（不重复执行、不静默漏执行） | 协议只做加性字段、不升 `Protocol.VERSION`：新增能力位 `commandRouting` 双向声明 —— 服务端只按新语义处理声明过的连接的上送（老客户端上送被忽略，它本地已执行过），客户端只在 ACK 里看到该位才拦截本地执行（老服务端 = 老行为）。代价是混版本期间"跨组下放"能力暂时缺失（照旧只在本组执行）；建议仍各端一起更新 |
| 10 | `/spreadplayers` 的散点半径不参与预检 | 其中心点已计入（XZ 坐标），但 `spreadDistance`/`maxRange`（上限 200 格）决定的散点区域无法从参数统一定界 —— 中心在自家领地但半径够到邻组领地时仍可能触发忙等。已知残余；要收口需按指令特判参数名 |
| 11 | `/place jigsaw` 的延伸范围不参与预检 | 拼图结构会向四周延伸数个区块，且原版该子命令没有 `isLoaded` 守卫（其余 `place` 子命令都有）。预检只覆盖 `pos` 所在区块，属已知残余 |
| 13 | "坐标是数据而不是作用域"的指令按坐标归属裁给单一组 | `/setworldspawn <pos>`（只改该坐标所在组的出生点）、`/spawnpoint <targets> <pos>`（只在该组的 `targets` 上生效）、`/worldborder center`、`/spreadplayers <center>`（只散布该组的 `@a`）。这是**安全侧**的取舍：广播会让非持有组去读/写该坐标所在区块（主线程忙等），"坐标类数据"与"方块类作用域"在当前判据下不可区分。裸形态（`/setworldspawn` 无坐标）按上下文只落发起组，也不等于"全网一致" |
| 14 | `/tp <目标> <绝对坐标>` 裁给坐标持有组 | 目标玩家不在那个组时干净报错（`No player was found`），落空而非错搬人。跨组移动请用规范点名的 `/tp <玩家名>` 特例（按玩家表解析、发起端本地传送） |
| 15 | 多层 `/execute` 的包围盒是"超集" | `/execute positioned <远点> run … ~ …` 的内层相对坐标按**发起者位置**结算（不做真实的 positioned/at 线程化），盒 = 发起者区域 ∪ 远点区域 ⇒ 可能"跨多组/过大"被拒（fail-closed，可用绝对坐标改写绕开）。反方向的漏判只在 `at <实体>`/`facing` 这类**不可解析**修饰符下存在（改造前同样没有这道检查） |
| 16 | 查询类指令只回首个成功组的答案 | `/time query`、`/gamerule <rule>`、`/difficulty`、`/seed`、`/forceload query`、`/list uuids` 等广播/多目标形态，聚合只显示首个成功端的文案 ⇒ 玩家看到的是某一个组的状态。各组状态本就独立，这是"每条指令一份回执"口径的直接后果 |
| 17 | 超过 256 字符的指令不拦截 | 与长度上限同口径（与改造前一致）：超长指令（大 NBT 的 `/setblock`、长 `/tellraw`）本地执行、不上链 |
| 18 | 未被拦截的路径只在本地执行 | 命令方块、数据包函数、第三方程序化调用的指令照旧只在本组执行；"玩家敲的指令"却按全网语义 —— 同一操作两种来源结果不同，这是"按数据包入口拦截"的固有边界 |
| 19 | 函数体是黑盒 | `/function`（含 `/schedule function`、`/execute if function`）一律按上下文处理（只落发起组）：函数体内的相对坐标/选择器由执行端源决定，广播会让其他组在**出生点**以虚拟源复刻一遍 |
| 12 | 中心控制面仍需保护 | 原版认证开启时会核对同一次游戏登录，离线兼容模式保留自报身份。原版配对值在控制 TCP 上发送，控制连接本身未加密。应限制入口、只接入受信玩家，勿将玩家间业务帧的加密当作完整部署的认证和保密保证 |
| 8 | 限速 | 客户端上链入口与服务端上链入口各一道令牌桶（突发 12/20、约 4 条每秒，单调钟）；超限回明确文案，不静默丢弃 |
| 9 | 相对坐标的维度重定向 | `/execute in <维度> run <绝对坐标指令>` 按上下文处理（只在发起组执行）：绝对坐标属于哪个维度无法从本地解析判定，保守收在发起组 |

#### 13.2.2 本地权限位与权限下发（PermissionRelay → LocalPermissions）

组世界的权威演算是主客户端的集成服务端，而它发布时不开放作弊
（`GroupHost` 的 `publishServer(…, false, …)`，有意决策："组世界的权威演算不应被本地
作弊指令干预"），集成服又从不读取 `ops.json` —— 于是玩家的本地权限恒为 0：
F3+F4 被客户端 `hasPermissions(2)` 闸门静默拦下、指令补全树按权限过滤后连 `/gamemode`
都看不到。修复是**按玩家、按服务端 ops 名单精确落权**，不是开全局作弊：

- 服务端 `PermissionRelay` 按"组 → 组成员"核出真实等级（`MinecraftServer
  .getProfilePermissions`，组成员 clientId 即玩家档案 UUID），下发给该组主客户端；
  触发时机 = 角色指派（ROLE_REQUEST 之后强制重推：客户端此刻才注册好处理器，
  否则第一次推送必然被"无处理器"丢弃）、HELLO 重连、合并提交、分离，
  外加每 5 秒一次变化 diff
  （覆盖控制台 `/op`、直接改 ops.json 等绕过模组的路径），只在变化时发包；
- 主客户端 `LocalPermissions` 在自己的集成服里落权：
  `PlayerList.getOps().add(new ServerOpListEntry(profile, 真实等级, false))` +
  `sendPlayerPermissionLevel(player)`（同一次调用既发权限事件包、也重发指令树），
  等级 0 则移除条目而不是留一个"0 级 op"。全部在集成服主线程做
  （`ServerOpList` 内部是非并发 HashMap），落点：LAN 发布后、玩家 JOIN、
  名单变化时；`GroupHost.reset` / `GroupRuntime.detach` / `disarm` 清缓存。**不做**：
  改 `level.dat` 的 `allowCommands`、`setAllowCheatsForAllPlayers(true)`（都违反上述决策）。

### 13.3 进退提示与跨组聊天

- Tab 左栏按当前组筛选，右栏显示全服。两栏均标出主端。G1、G2 等组号按当前组 UUID 排序，
  组表变化后可能重新编号。PgUp 和 PgDn 翻页，按住 End 临时查看原版计分板和延迟。
  只有新中心提供完整目录时才替代原版列表。[查看示例](verification/2026-12-15-tab.png)。
- 客户端按中心 `PERMISSION_RELAY.onlinePlayers` 的完整名单判断上下线。首次收到名单时只提示自己加入。
  后续新增或移除的 UUID 对全服提示加入或退出服务器。持续在线的玩家换组时，原组看到退出当前组，
  新组看到加入当前组。仅重连组服且成员关系不变时不产生提示。
- 组服通过 `ServerMessageEvents.CHAT_MESSAGE` 捕获公聊并上送 `CHAT_RELAY`。发起组走原版聊天。
  如果目标组全员都在 `HELLO` 中声明 `directChat`，中心就通过各玩家的控制连接逐人下发公聊。
  目标组中有旧客户端时，仍只下发给主客户端，由其组服广播一次。
- 跨服无法复用聊天签名，客户端按系统消息显示 `<名字> 内容`，同时遵守聊天可见性、仅安全聊天及
  屏蔽名单。切换计算服时保留最近 100 条进退提示和直达公聊，进入目标组后按序显示，控制会话结束时清空。
- 跨组私聊（/msg 特例）：服务端解析目标 → 目标组主客户端收 privateTo 载荷定向投递；
  正文按**解析结果的实参区间**提取（旧实现用 `indexOf` 定位目标名，目标名与指令字面量
  同形时会截错，如 `/tell tell hi`）。

### 13.4 传送门与末影珍珠（mixin.EntityPortalMixin / ThrownEnderpearlMixin）

- **传送门预检**按预计落点发出只读探测，同一轮对同一组只唤醒一次已有受阻申请。
  预测不占用区块，也不直接触发预连接。实际落点需要的原版区块按正常流程申请，跨维度机器
  的活动和独立票据仍参与分离检查。
- **实际换维**时，达到穿越条件的下界门使用原版短票和异步区块任务准备搜索区。出口属于另一组时，受阻申请仍可触发真实合并，旧主能完成这一刻。选门、建门与实体换维交给原版。末地门保留落沙和掉落物已经发生的碰撞，授权后复核门面和实体位置，撤门时取消。详见[物料穿门实测](verification/2026-12-28-redstone-machines.md)。

- **末影珍珠（PearlHandoff）**：规范四规则的判定 —— 珍珠下一 tick 位置（pos+
  velocity）不属本组 → CHUNK_PROBE（四邻检查天然覆盖"未加载但在他组缓冲层"）：
  被他组占用/缓冲 → 交接（先 PEARL_HANDOFF 得到对方 handedOff=true 确认再
  discard，杜绝珍珠凭空消失）；自由区块 → 抛出者保留（原版：未加载则暂停）。
  抛出者身份用命令 Tag（`p2p_pearl_owner:<uuid>`）随 NBT 跨端携带；接收方注入
  时重掷 UUID 防撞车并打 `p2p_remote_pearl` 记号。远端落地 → onHit 取消原版 +
  PEARL_LANDED 回程 → 抛出者组主客户端 teleportTo 落点 + 5 点摔落伤害
  （规范"落地后看做一个小型 tp"）。整套目的：不为一颗过路珍珠触发合并。

### 13.5 组分离——多端（SplitMonitor 聚类 + MergeCoordinator 暂存重定向）

- 判据升级为**连通分量**：`同维度且两轴区间距的最大值 ≤ 2` 为连通边，并查集划分全组
  玩家；不含主客户端的分量整体离组（单端分离=单人分量特例，同一条代码路径）。
  分量**成员构成**（UUID 排序签名）持续 10s 不变才触发，成员进出即计时归零。
- 触发前按真实 claim/待处理请求、生成依赖余量与特殊票据确定可排空区域；不能安全分割则继续原组。
- 存活玩家坠入世界下方、死亡或返回主世界期间暂停分离判定。重生后重新计算十秒。
  受管组服先为死亡重生落点添加短期加载票。床或锚失效时进一步检查主世界出生点。
  只有落点和周围一圈区块均已获准并达到 FULL 才执行原版重生。等待时检查点保留旧维度和
  已点击标志 `player_to_player:respawn_requested`，新组接管后重新检查落点。
  未点击时保留死亡选择。通关字幕期间另存 `player_to_player:end_return`，重连后走原版
  保留物品的返回分支。仅有历史 `seenCredits` 不会触发返回。
- 全部末地玩家一起离组且本组持有主岛和龙战模拟权时，分离预约须覆盖完整龙战区域。
  冻结尾部写回成功、末地无人后才能清理原版龙战观察者与主岛龙战票。其他特殊票据、
  跨门机器和龙复活中间态仍经过原有安全检查。
- 当前的 SPLIT_REQUEST 沿用 prepare/commit/cancel/status。服务端先预约边界并保持原组归属，
  给全部离组成员发送 SPLIT_PREPARE。源主等待成员离线、最终玩家存档 ACK、原版旧 holder
  与 pending unload 消失、区块耐久 release 完成，再提交。只保留调度等级的空外圈槽没有旧数据。服务端复核成员与边界占用后才改组。
- 提交后才向新主发送 ROLE_ASSIGN(primary)；选主仍使用内存门槛、算力与 UUID 决胜。
  其余成员等待新主 GROUP_WORLD_READY 后重定向。60s 未就绪返回明确失败，禁止盲连。
- 未知提交结果必须查询事务状态；准备超时要求源端取消，源端未排空前保留边界屏障。
  已提交结果不会因后续通知失败降为拒绝。客户端等待有退出入口与超时提示。
- 玩家上传携带连接内单调序号；重试沿用同序号，宿主更换不重置。服务端在文件锁内
  复核当前主权限与序号后写入，防止迟到旧帧覆盖最终快照。
- 此路径依靠原版卸载和当前已有持久化链路，不代表已经实现完整影子实例热接管，
  也不宣称实体、POI、世界/模组持久状态均已纳入跨端迁移屏障。

### 13.6 日志收集（group.LogUploader + server.LogCollector）

- "所有端都有 latest.log"由原版 log4j 自身保证；主客户端接管期间每 30s 增量
  尾随 logs/latest.log 上行（LOG_UPLOAD），服务端落 `logs/<玩家名>-latest.log`。
- 首帧 append=false 截断旧会话并只回溯最近 1MB；文件变短视为轮转重置游标；
  单帧 ≤512KB、每轮 ≤2 帧，积压分轮追平不独占 io 线程。

### 13.7 MySQL 注册表后端（registry.RegistryStore 抽象）

- 内存表恒为权威，后端只负责持久化：`RegistryStore { load / save(snapshot) }`，
  JsonRegistryStore（默认，原逻辑原样抽出）与 MysqlRegistryStore 可插拔。
- **不捆绑 JDBC 驱动**（第 10 节"不引入第三方依赖"）：DriverManager 走
  ServiceLoader 发现服务端环境里已有的 mysql-connector-j；连接失败启动时即回退
  JSON（注册表可用性优先于后端偏好）。表 `p2p_chunk_claims`（PK 维度+x+z），
  save=事务内全删全插（30s 低频快照，行数为活跃占用数量级，简单正确优先）。
