# 整合包分端部署指南

## 最短部署路径

适用于带环境工具的金织构建、Java 17 和 Fabric 1.20.4。中心、中转、客户端都使用同一份金织 JAR。此前的同版本测试包可能没有工具入口，请核对 JAR 的 SHA-256。控制协议仍为 v15。

1. 等所有人退出并确认写回，备份世界和整个 `player-to-player/`。先在独立测试目录中操作。把可信模组和 Fabric API 放进游戏根目录的 `mods/`，其中只能有一份金织。
2. 确保已完成 Fabric 基础安装，包含服务端启动器和 `libraries/`。在服务端根目录执行下面的 `check`。示例使用本次文件名，若已改名请替换。
3. 查看 `player-to-player/environment-report.json` 的模组、分配理由、错误和提醒。查看 `player-to-player/environment-files.json` 的 `files` 与 `blocked`。发现私有数据时先修正排除表和归属规则，再次检查。
4. 使用 `launch` 启动当前节点。已有运行脚本或面板需要自行传递 JVM 参数时用 `prepare`，将其打印的 `-Dfabric.modsFolder` 参数放到原始命令的 `-jar` 之前。更改模组后重新准备目录并更新该参数。
5. 客户端正常连接。首次成功准备后，在该世界的 `environment-review.json` 核对两种角色的 JAR、脚本和其他可执行文件的摘要及增删改。测试旧主离开、接管后重开存档以及移除模组后重进。

```powershell
java -jar mods/player_to_player-1.2.0-beta.2.jar check
java -Xmx4G -jar mods/player_to_player-1.2.0-beta.2.jar launch nogui
```

| 命令 | 在本机执行的工作 |
| --- | --- |
| `check` | 按当前宿主职责检查依赖，预览候选文件路径和接收角色，检查常见凭据。只生成本机报告 |
| `prepare` | 为总配置的 `mode` 指定的中心或独立中转生成 Loader 搜索目录 |
| `prepare-all` | 检查本机这套整合包的全部角色，在 `player-to-player/role-mods/` 生成四套顶层 JAR 目录，供核对或独立部署 |
| `launch` | 准备当前宿主目录，选择本机 Fabric 启动器，用当前 Java 启动专用服并等待退出。默认游戏参数为 `nogui` |

独立中转服在自己的游戏目录设置 `mode` 为 `proxy_server`，独立准备其本地模组并运行同一命令。中心兼任中转时只有一个物理进程，使用中心角色。上游缓存用于分发，独立中转不会从缓存自动执行任何模组。

工具依赖本机已安装的 Fabric Loader、Gson 和 SLF4J API。若当前目录尚未展开依赖，可在 `-jar` 前用 `-Dp2p.toolLibraries=...` 指向**本机可信** Fabric 安装的 `libraries` 目录。此参数只供检查工具使用，运行服务器仍需正常安装的服务端依赖。只在可信安装中运行工具，避免把来历不明的依赖目录用作工具类路径。

`launch` 单独启动 JVM，转交堆大小、处理器数量、监听地址 `p2p.bindAddress`、文件编码与无界面设置。自定义 agent、额外类路径、专用 GC 参数和环境变量注入请通过 `prepare` 配合原启动器自行管理。不要同时注入其他模组目录。原始 `mods/` 不会改名、删除或覆盖，目录外的启动器配置也不会被改写。复用前会验证整个角色目录。更换 JAR 会创建不同摘要的目录，旧版本留给服主在停服后核对和回收。

## 角色与文件归属

| 配置名 | 报告角色 | 运行位置 |
| --- | --- | --- |
| `server` | `SERVER` | 中心专用服 |
| `proxy_server` | `PROXY_SERVER` | 独立中转专用服 |
| `server_client` | `PRIMARY_CLIENT` | 玩家机器上的计算服，含可晋升的预热进程 |
| `client` | `SECONDARY_CLIENT` | 所有玩家的渲染进程，主玩家也需要 |

中心、独立中转和计算服均属于物理 SERVER。[Fabric 模组描述](https://wiki.fabricmc.net/documentation:fabric_mod_json)只能反映物理兼容性。仅凭 `environment: server` 无法判断一款管理模组是否应该运行在玩家电脑上。每个玩家会准备两套环境，所以能下发到计算服的内容应视为所有玩家可读。

### 分端之后的演算范围

角色解决哪些文件由哪些节点加载。演算范围独立决定同一世界能否同时交给多个计算进程。运行 `check` 查看预计模式，再核对本地报告的 `simulation.modules`。可选的 `simulationScopes` 使用精确的 `ID@SHA-256` 绑定构建，和 `modRoles` 的版本选择器分别处理。见[兼容指南](SIMULATION_COMPATIBILITY.md)。旧版不会识别此键，回退前要恢复对应版本的规则文件。

### 可选角色规则

在宿主的 `player-to-player/environment-rules.json` 写入需要的字段。文件不存在时沿用前缀与自动判断。示例中的 ID 和目录都是占位示例，请按实际整合包替换。

```json
{
  "modRoles": {
    "panel": ["server"],
    "map_hud": ["client"],
    "logic_api": ["server", "server_client"],
    "machines": ["server", "server_client", "client"],
    "machines@2.4.0": ["server", "server_client", "client"]
  },
  "pathOwners": {
    "config/acme-panel": "panel",
    "MachineData/progress": "machines"
  },
  "pathRoles": {
    "config/common/registry.json": ["server_client", "client"],
    "config/common/internal": [],
    "MachineData/catalog": ["server_client"]
  },
  "packOwners": {
    "custom_machine_recipes": "machines"
  },
  "lockstepMods": ["logic_api"],
  "shareUnknownConfigs": false
}
```

- **顶层模组**按精确 `ID@版本`、ID、连续小写文件名前缀的优先顺序选角色，再检查声明的物理端。不带前缀时考虑所有物理兼容端。只有精确版本规则时，升级到未指定版本会被拦截。普通 JAR 库与顶层 Fabric 模组分别识别。隐藏包、磁盘子目录和模组内部 `jars` 声明的依赖各自处理。
- **路径规则**使用相对游戏根的正斜杠路径，按完整分段忽略大小写，最长匹配优先。不支持通配符。`pathOwners` 引用模组 ID，找不到该模组时不向玩家分发。`pathRoles` 直接指定角色，空数组不分发。顶层 JAR 的路径规则只能收紧现有角色。内置排除和 `nonEnvironmentPaths` 优先于所有玩家下发规则。
- **自动归属**会匹配配置名、模组 ID、去除前缀和数字版本后的文件名、模组自建目录和受管存档。歧义名称取权限交集。按 [KubeJS 目录结构](https://kubejs.com/wiki/folder-structure) 区分 `client_scripts`、`server_scripts`，启动脚本保持共享。目录名与模组 ID 无关时，应使用显式规则。未识别配置默认共享，`shareUnknownConfigs: false` 可关闭未知配置的玩家下发。此开关不覆盖所有任意数据目录。
- **依赖检查**解析 `depends`、版本范围、别名、内嵌库和 `breaks`，对 `recommends` 和 `conflicts` 给出提醒。遇到缺库时检查依赖本身是否允许下发。不要为了消除报错把管理组件整体开放给玩家。最终选包以各端真实 Loader 为准。
- **数据包**会在中心拿到实际存档后再次检查。启用的外部 `file/` 包必须进入主端清单，内置包可用 `packOwners` 显式绑定。对影响注册表、网络或存档格式的内嵌依赖，用 `lockstepMods` 检查它在各参与角色上的版本和摘要。该项不额外安装依赖。
- **宿主隔离**必须在 Loader 发现前完成。[Loader 0.19.3 启动顺序](https://github.com/FabricMC/fabric-loader/blob/0.19.3/src/main/java/net/fabricmc/loader/impl/launch/knot/Knot.java#L127-L144) 决定了直接启动原版入口只能在 `preLaunch` 做二次核验。混合目录可能更早便被 Loader 拒绝，必须先用 `prepare` 或 `launch`。角色目录只隔离 Loader 选择的顶层 JAR，宿主进程仍使用自己的游戏目录和本地配置。

## 发布者身份与换钥

中心首次启动时在 `player-to-player/environment-identity.key` 保存本机发布身份，并在日志中显示公钥的 SHA-256。**单独备份密钥文件，不要向玩家分享。** 更新服务器时保留该文件，损坏时先恢复备份。不要把同一私钥复制给中转、玩家或其他无关服务器。

中心使用 Java 17 的 [Ed25519 签名](https://docs.oracle.com/en/java/javase/17/docs/specs/security/standard-names.html)绑定第一份清单响应中的快照 ID、请求角色与完整清单哈希。客户端检查签名、页序、总数、全量哈希和每份文件的实际字节。主副清单必须来自相同发布者。在线预取和升主前的动态下载会检查本世界已记录的来源。中转只缓存公开并集，不能代表中心发布新版本。上游不再批准的旧快照即使仍在本机保留，也不继续对外提供。

客户端首次收到签名清单时按实际连接的主机名和游戏端口保存指纹。此后更换世界名不会清空地址记录。没有可信的预置指纹时，首次连接仍依赖玩家对服务器和网络的信任。旧的未签名服务端仅在未绑定该地址且未要求签名时兼容。建议在玩家本机 `player-to-player/config.json` 的现有对象中按需增加这些字段，使用小写主机名、游戏端口和服主通过独立渠道提供的完整 64 位十六进制指纹。

```json
{
  "requireSignedEnvironments": true,
  "environmentPublisherPins": {
    "game.example.org:25565": "替换为服主提供的完整公钥指纹"
  }
}
```

使用域名和直接地址访问会形成不同的记录。计划换钥时，先通过独立渠道核对新指纹，再替换准确地址的本机配置并重新启动客户端。不要为解决签名错误而清空整个信任目录。签名不等于模组行为审核，不会给控制连接提供加密，也不会阻止同一发布者重新发布旧程序。仅加入可信服务器。

## 进度回传与多组写入

下面的总配置示例由中心维护目录和只读存档，玩家计算服可以回传进度目录。路径需按真实整合包设置。可回传目录与角色分发规则分开管理。

```json
{
  "nonEnvironmentPaths": ["config/private", "MachineData/backups"],
  "environmentDynamicPaths": ["MachineData/catalog", "world/data/machine_catalog.dat"],
  "environmentUploadPaths": ["MachineData/progress"],
  "environmentSingleWriterPaths": ["MachineData/progress"],
  "environmentUploadMaxBytes": 8388608
}
```

1. `nonEnvironmentPaths` 同时限制下发和回传。内置排除覆盖管理文件、常见数据库、密钥、游戏根目录启动脚本和常见备份。对普通文本配置中的密码、令牌等字段执行补充检查，发现疑似凭据会停止发布或拒绝回传。自定义字段、非标准编码和二进制仍需服主逐项确认。
2. `environmentUploadPaths` 默认是 `["config"]`。没有写回需求时可改为 `[]`。公开给渲染端且计算端无权读取的文件、宿主专用配置和受限制的可执行内容不能通过该表开放写入。
3. `environmentSingleWriterPaths` 只收紧已有权限。每棵树由首次成功改变内容的组持有至原主端任期失效。不同组更新同一棵树时，后续冲突沿用本地保留流程。失败、相同字节重试和旧主合并收尾不会抢占新任期。父子树同时设置时取父树。单组写入仍按文件确认，不提供多文件事务。
4. `environmentDynamicPaths` 中的受管只读存档在接管时恢复为最新中心内容，已修改的本地文件会先保留冲突副本。已授权上传的子树允许保留尚未回传的进度。自建根目录与存档的处理差异见[在线更新与回传](ENVIRONMENT_RUNTIME.md#在线更新与回传)。
5. `sharedWorldDocuments` 默认关闭。开启时共享原版地图、计分板、命令存储及已授权的标准 SavedData。`world/player-mod-data/` 默认只留在中心，只有显式文件归属会改变这一决定。详见[世界文档指南](WORLD_DOCUMENTS.md)。

需要多个组共同修改经济、任务和权限时，按模组语义使用共享后端或接入 [GlobalData](GLOBAL_DATA.md)。独占区块的额外状态可接入 [ChunkDataAdapter](CHUNK_ADAPTERS.md)。数据库事务、跨区块网络的实时计算、任意第三方 Mixin 和模组内存状态仍需各自验收。

## 更新与排障

- 修改角色、路径规则、强制同版列表或中心本机模组后，正常停服，重做检查并重新启动。在线组仍使用已准入的静态版本，普通候选更新在旧组全部离开后切换。首次升级会重新生成角色索引并隔离不适用的旧快照清单。
- 遇到缺少依赖或启用数据包的报错，先检查 `environment-report.json`，再核对 `environment-files.json`。报告中的候选路径只表示授权范围。已经被全局规则排除的文件不会列入路径预览。最终实际存档路径、启用包列表和已加载容器以运行时为准。
- 遇到角色目录已被修改时，保持原文件，停服后将该摘要目录中的本机改动另行备份，再重新准备。不要删除玩家存档或退出包。
- 渲染客户端只继承有本机来源证据的纯客户端 JAR。旧托管实例没有记录时，从原启动器重新加入以重新建立记录。若本机辅助模组依赖未获分发的通用库，启动前会提示缺库，应核对该库的运行职责。
- 世界文档修复构建会自动声明停用 Lithium 0.12.1 的 `mixin.world.tick_scheduler`，无需改写玩家的配置。核对各端日志中的禁用来源为 `player_to_player`。早期同名 JAR 的已知问题见[原调查](verification/2026-12-27-saved-data-compatibility.md)和[分端升级回归](verification/2026-12-27-environment-upgrade.md)。
