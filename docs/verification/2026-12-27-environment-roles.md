# 复杂 Fabric 服务端的环境复制与模组分端检查

> 本页记录改进前的基线。后续已新增分端启动、依赖检查、公开清单、发布者校验和客户端来源记录。部署新构建请使用[现行指南](../ENVIRONMENT_ROLES.md)。

2026 年 12 月 27 日，代码基线 `128fb4a`，金织 `1.2.0-beta.2`，协议 15。测试使用 Windows、Java 17、Minecraft 1.20.4、Fabric Loader 0.19.3、Fabric API 0.97.3。正式重映射 JAR 的 SHA-256 为 `b0b51efbf20cdf13beab8f7ea9fbcc889137bab73fd8b400c74c99ceff2fab8e`。

**结论**　人工整理过的整合包可以按清单复制并校验。当前系统无法从任意在用服务端目录自动推导出四端所需的完整、隔离且能运行的环境。中心服和计算服都运行 Fabric 专用服务端，主、副玩家又各自运行着渲染客户端。仅凭物理端声明无法完成分工。

## 512 个混合模组的分端对照

用 64 组各 8 个测试模组覆盖通用、计算、渲染、中心、中转、共享组件及依赖。每组都含一个无前缀基础库、一个三端玩法模组、一个计算模组、一个渲染模组、一个中心管理模组、一个中心与计算共用库、一个中转模组和一个计算与渲染共用模组。按文件名前缀独立列出预期 ID，再与真实 Loader 在 `preLaunch` 阶段选定的 ID 逐个对照。表中只统计合成样本，不含金织、Fabric API 和测试探针。

| 供 Fabric 扫描的目录 | 按前缀预期 | 实际选中 | 多出 | 缺少 |
| --- | ---: | ---: | ---: | ---: |
| 中心服直接使用完整混合目录 | 256 | **448** | **192** | 0 |
| 玩家计算服的安装目录 | 320 | 320 | 0 | 0 |
| 玩家渲染端的安装目录 | 256 | 256 | 0 | 0 |
| 对照组，启动前单独生成中心目录 | 256 | 256 | 0 | 0 |
| 对照组，启动前单独生成中转目录 | 128 | 128 | 0 | 0 |

中心额外选中了计算专用、中转专用、计算与渲染共用三个类别，各 64 个。它们的物理端声明都允许在 SERVER 运行。最后两行用本机内存连接分别调用 `EnvSyncClient.syncTo` 的 `SERVER` 和 `PROXY_SERVER` 视图，给 Loader 指定生成的目录。**这是试验中的手动准备步骤，当前中心和中转启动时不会自动执行。** 这批混合样本只有模组描述和依赖声明，结果只衡量选包是否符合预期。

同一轮通过实际快照与双清单同步，使用 `RuntimeInstallation`、`WorldEnvironmentResources`、`WorkerEnvironmentProof`、`ClientRuntimeProfile.renderFiles` 和 `ClientRuntimeCache` 生成并检查两份运行目录。计算清单含 390 个文件，渲染清单含 326 个文件，其中两个世界资源只安装到计算存档。按安装位置比对的 714 项均与源文件字节一致，含两端各自安装的共用文件。中文路径、空文件和空目录保留，显式排除的 64 个私有配置均未安装。重复同步没有请求文件内容。

## 哪一端需要哪些文件

| 运行位置 | 实际选择方式 | 部署时要核对的内容 |
| --- | --- | --- |
| 中心服 | 本机 Fabric 在金织读取节点模式之前完成模组解析 | 登录、管理、外部服务集成及其私有配置留在这里。参与世界数据解释、注册表或无人演算的模组也可能需要装在中心 |
| 独立中转服 | 自己的 Fabric 加载本地模组，启用环境分发时另存上游全量快照 | 单独管理中转的运行目录。缓存中的 `proxy_server-` 不会自动装入中转进程 |
| 玩家电脑上的计算服 | 使用主端清单，在独立的物理 SERVER 进程运行，副端也可能预热 | 世界生成、机器、实体、规则、数据包和依赖库都要核对。只给中心的 `server-` 库不会自动补给计算服 |
| 玩家游戏窗口 | 所有玩家使用副端清单和本机保留项，在物理 CLIENT 进程运行 | 界面、渲染、资源和玩法模组的客户端部分。主玩家同样需要这些文件 |

例如一个增加方块、方块实体和界面的通用模组，若中心需要识别注册表、计算服需要执行逻辑、玩家需要显示界面，可测试 `server-server_client-client-example.jar`。纯渲染辅助模组可用 `client-`。控制中心的管理模组若只供中心使用，应同时核对其配置和数据目录。对于所有玩家都可能升主的部署，任何下发给计算服的内容都应视为玩家可读。

[Fabric 元数据](https://wiki.fabricmc.net/documentation:fabric_mod_json)的 `environment` 只区分物理端。`server` 无法表达“只在中心运行”，`*` 也无法说明一个模组是否适合在多个计算组并发运行。文件名前缀表达管理员的分发意图，大小写敏感，按文件名开头连续识别。无匹配前缀时两份玩家清单都收录。模组原名恰好以 `server-` 或 `client-` 开头也会触发规则。

## 其他实测结果

### 复制和启动

- 启用计算服、重启助手和元数据多进程测试后，Java 17 全量构建共 250 个测试类、1,371 项，失败、错误和跳过均为零。构建命令为 `.\gradlew.bat test --rerun build testKit --offline -Pp2pSmokeJavaVersion=17 -Pp2pWorkerSmoke -Pp2pRestartSmoke -Pp2pMetadataSmoke`。下列定向测试与全量测试有重叠，数量不累加。
- Java 17 定向检查共 44 个测试类、243 项，失败、错误和跳过均为零。覆盖环境快照、双份清单、差异下载、目录事务、中转、准入和计算服校验。其中两个用例使用正式发行包和**另一套 512 个合成服务端模组**，分别核对预热晋升、受管配置变化后重新冷启动。两轮均确认 512 个入口、64 个内置数据包和 32 MiB 资源，计算服正常退出。
- 单独用临时样本覆盖无前缀、四种前缀的 64 种非空无重复排列和一个重复前缀，共 66 例，均符合现有规则。通过内存控制连接调用 `EnvironmentSnapshotManager`、`EnvSyncServerHandlers` 和 `EnvSyncClient.syncWorld`。14 个文件进入源快照，计算清单 8 项，渲染清单 9 项，共用 6 项。首次请求 11 个小文件，逐项比对源文件均相同。再次同步没有请求文件内容。
- 以下混合样本与 512 个合成模组的测试独立。分别在真实 SERVER 和 CLIENT Loader 的 `preLaunch` 阶段查看已选容器，随后结束探针进程。此步骤没有进入游戏世界。新旧渲染目录切换调用实际安装器，未使用玩家账号。

### 可复现的分端问题

| 样本或操作 | 观测结果 | 影响 |
| --- | --- | --- |
| 在同一中心 `mods/` 放入 `server_client-sim.jar`、`proxy_server-gate.jar`，两者声明 `server`，再放入声明 `*` 的 `client-universal.jar` | 三个 ID 都进入中心 SERVER 的已选容器列表。声明 `client` 的 `client-view.jar` 只在 CLIENT 被选中 | 文件名前缀无法阻止兼容 SERVER 的模组被中心加载。中转本机目录也要独立维护 |
| `server_client-sim.jar` 强依赖 `demo_lib`，库文件名为 `server-lib.jar` | 中心解析成功，计算清单缺库。真实计算侧 Loader 报 `HARD_DEP_NO_CANDIDATE`，退出码 1。给计算环境补入同一库的 `server-server_client-lib.jar` 后，Loader 解析通过 | 下载校验可以成功，升主时仍可能无法启动。只有确认库可下发时才应扩大分发范围 |
| 给仅声明 `client` 的 JAR 加 `server_client-`，或给仅声明 `server` 的 JAR 加 `client-` | 目标清单仍收到文件。相应物理端忽略它，单项兼容性检查未提示角色冲突 | 文件存在不能证明功能已启用。数据包检查也会把前一种样本判为主端可用 |
| 在 `mods/libs/util.jar` 放入无模组描述的普通库，另放入有描述的 `mods/.old.jar` | Loader 默认目录发现跳过两者。金织的两端兼容性检查都因普通库报“不是有效 Fabric 模组”。单独检查隐藏样本时报告“尚未加载” | 可能在客户端预检或计算服启动阶段误拦截。不要盲删模组自己使用的库 |
| 用 `server-admin.jar` 搭配 `config/admin-panel.json` | JAR 未进入两份玩家清单，JSON 进入两份清单，默认回传路径规则也允许它。内置排除的 `config/credentials.json`、`server.properties` 和显式排除的测试文件均未下发 | 配置不继承 JAR 的角色。即使管理模组不运行，普通配置也可能包含私有数据 |
| 当前渲染实例含来自分发目录的 `client-view.jar`，下一份目标清单保留 7 个文件并撤回该模组 | 真实 CLIENT 容器采集后，兼容性检查未报差异。新实例生成了 `mods/client-local-demo_view.jar`，与撤回包逐字节相同 | 当前实现把已加载的顶层纯客户端模组按本机辅助模组保留。旧服下发的包可能在更新或切服时被继承 |

测试用 JAR 只含合成描述、资源或自建探针。依赖修正后验证的是 Loader 选包阶段，普通库和隐藏 JAR 的金织校验问题仍独立存在。规模用例见[多模组联测记录](2026-12-26-v15-local.md)。未用特定生产整合包、多机长稳或第三方数据库做本轮验收。

### 同一玩法模组可能选中不同版本的内嵌库

另一组合成样本中，三端的 `common.jar` 字节相同，SHA-256 前 12 位为 `d7dacbc1159e`。它内嵌 `demo_nested` 1.0.0 并接受任意版本。计算模组内嵌 2.0.0 并要求至少 2.0.0，中心模组内嵌 3.0.0 并要求至少 3.0.0。探针在每个进程中用 `FabricRuntimeMods.capture` 读取真实容器，再主动调用 `ClientEnvironmentCompatibility.check` 检查各自的本地清单。

| 进程 | 参与解析的样本 | 实际选中的 `demo_nested` | 本地校验差异 |
| --- | --- | --- | --- |
| 中心 SERVER | 通用、计算、中心 | 3.0.0 | 无 |
| 计算 SERVER | 通用、计算 | 2.0.0 | 无 |
| 渲染 CLIENT | 通用 | 1.0.0 | 无 |

三者均满足各自的依赖声明。版本不同本身不代表故障。若此库负责网络编解码、注册表或存档格式，应由整合包明确哪些模块需要跨端同版，再比较实际选择的版本和来源摘要。当前系统缺少这项跨端核对。

## 代码核对

- **加载顺序**　[Loader 0.19.3 的 Knot](https://github.com/FabricMC/fabric-loader/blob/0.19.3/src/main/java/net/fabricmc/loader/impl/launch/knot/Knot.java#L127-L144) 在 `preLaunch` 前已经完成模组解析。金织的 `P2PBootstrap.onCommonInit` 此后才选择中心或中转模式。`ProxyEnvService.mirror` 维护单独的分发缓存。
- **发布边界**　`ModPrefixResolver.targetsOf` 和 `EnvSyncServerHandlers.filterForTarget` 只对 `mods/` 内的文件名应用前缀。分块读取按完整快照检查路径。前缀不能承担访问授权，运维私有文件应排除出快照。SHA-256 校验的是与清单的一致性，发布来源仍须可信。
- **模组核对**　`ClientEnvironmentCompatibility.check` 校验适用物理端的 ID、版本和实际来源摘要。`ClientRuntimeProfile.renderFiles` 也读取 `mods/` 下各级 JAR。两处都比 [Loader 默认的顶层扫描](https://github.com/FabricMC/fabric-loader/blob/0.19.3/src/main/java/net/fabricmc/loader/impl/discovery/DirectoryModCandidateFinder.java#L51-L87) 范围更宽。磁盘上的子目录库和通过 [JAR 内嵌声明](https://wiki.fabricmc.net/documentation:fabric_loader#nested_jars) 参与解析的模组需要分开处理。
- **依赖和数据包**　`EnvironmentPackAudit.missing` 在中心启动时核对与顶层模组 ID 同名的已启用数据包。它会报警，未对每份发布清单解析全部强依赖、版本范围、别名、冲突和嵌套依赖。真正的依赖解析仍由各进程 Loader 执行。
- **本机保留项**　`FabricRuntimeMods.capture` 收集顶层纯客户端 JAR，`ClientRuntimeProfile.renderFiles` 以新清单有无同 ID 决定是否保留，缺少对原始来源的区分。
- **状态连续性**　`EnvironmentAdmissionGate` 防止在线组跨版本混用。换主前可刷新部分模组存档和授权目录。逐文件冲突检测不能合并两组独立产生的经济、任务或权限变更。区块附加状态可评估 [ChunkDataAdapter](../CHUNK_ADAPTERS.md)，共享文档可评估 [GlobalData](../GLOBAL_DATA.md)。仍需由模组明确接入或提供自己的共享后端。

## 当前版本部署检查表

1. 先在独立副本里整理中心和中转的本地模组。逐个判断模组是否需要注册表、世界演算、客户端界面或外部服务。对不允许在玩家电脑运行的组件，同时把 JAR 和私有路径加入 `nonEnvironmentPaths`。
2. 分别检查计算、渲染两份清单中的依赖库、数据包和配置。避免把混合用途的整个 `config/` 授权回传。没有写回需求时可把 `environmentUploadPaths` 设为 `[]`，需要时再允许具体文件。详见[环境与存档配置](../ENVIRONMENT_RUNTIME.md#在线更新与回传)。
3. 用可信的独立测试环境验证首次安装、无变化重连、删除一个客户端模组、切服、升主和旧主离开。核对各进程实际加载的 ID、版本、来源和数据包顺序，再检查机器、背包、进度和共享数据在交接前后是否一致。

若要在当前版本先隔离中心服，保留游戏根目录的 `mods/` 作为金织的分发来源，在环境扫描根目录外另备一份中心实际需要的 JAR，含金织、Fabric API 和完整依赖。给中心 JVM 设置 [Loader 0.19.3 的 `-Dfabric.modsFolder`](https://github.com/FabricMC/fabric-loader/blob/0.19.3/src/main/java/net/fabricmc/loader/impl/util/SystemProperties.java#L47-L50)，指定该目录的绝对路径，参数放在 `-jar` 之前。核对其他额外模组来源、两份目录的共用版本和启动日志。此方法只改变 Loader 搜索目录，配置和模组自己读取的文件仍需单独处理。中转也应使用独立的本地运行目录。

## 建议改进顺序

1. **先隔离运行目录和分发内容。** 在 Fabric 启动前从独立模组仓库生成中心、中转、计算和渲染目录。把运行许可、玩家可下载范围、配置下发和回传权限分别声明。只发布允许交给玩家的文件，按授权清单校验文件读取，中转另行授权。新增可执行内容应有可核对的发布者和变更清单。
2. **发布前逐端验证。** 保留前缀兼容，允许管理员按模组 ID 和版本覆盖。列出每个角色的选择理由、缺库链、冲突、可选依赖、数据包归属和未知项。使用目标版本 Loader 在隔离环境复核，强依赖缺失或物理端矛盾时阻止发布，禁止自动把私有依赖补发给玩家。
3. **统一发现规则并记录来源。** 区分顶层模组、内嵌依赖、普通库、隐藏文件。安装记录标明玩家自选与服务器下发来源，仅保留玩家明确选择的本机模组。把撤回、切服和副端晋升加入回归测试。
4. **按模组验收动态数据。** 明确每类数据的唯一写入者、冲突处理和退出恢复方式。对多组同时写入的状态，单独验收并发、断线、重启和重新合组。
