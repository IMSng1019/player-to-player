package imsng.player_to_player.config;

import imsng.player_to_player.core.NodeMode;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 总配置文件（{@code player-to-player/config.json}）。
 * <p>
 * 规范要求：总配置文件中必须有一个选项表明模组运行模式（server / proxy_server / client）；
 * 初次加载时按运行环境自动生成默认值（服务器环境 → server，客户端环境 → client）。
 * <p>
 * 所有字段直接暴露为 public 供 GSON 序列化；读取方通过 {@link imsng.player_to_player.core.NodeContext}
 * 拿到本类实例，修改后调用 {@link #save(Path)} 落盘。
 */
public final class GlobalConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/config");

    // ------------------------------------------------------------------ 模式

    /** 运行模式：server（服务端）/ proxy_server（中转服务端）/ client（客户端）。 */
    public String mode = NodeMode.CLIENT.id();

    // ------------------------------------------------------------ 网络与中转

    /**
     * 中转服务端地址（"ip:端口" 或 "ip"，端口缺省用 {@link #relayPort}）。
     * 服务端模式下：指定后打洞协助与中转都由该地址承担；
     * 为空且 {@link #serverActsAsRelay} 为 true 时服务端自己兼任中转。
     */
    public String relayServerAddress = "";

    /**
     * 上级服务端地址（"ip:端口" 或 "ip"；proxy_server 模式使用）。
     * 规范：中转服务端需要设定自己的服务端 —— 中转端隶属于某个服务端，
     * 据此从服务端同步环境文件、上报中转状态。Phase 1 仅做配置占位，
     * 实际连接与环境同步在 Phase 2 落地（见 ProxyServerService）。
     */
    public String parentServerAddress = "";

    /** 服务端是否自己兼任中转服务端（规范：服务端可以选择自己是否作为中转）。 */
    public boolean serverActsAsRelay = true;

    /** 控制协议监听端口（服务端），独立于 MC 端口。 */
    public int controlPort = 25580;

    /** 中转服务监听端口（中转服务端 / 兼任中转的服务端）。 */
    public int relayPort = 25581;

    /** P2P UDP 本地端口，0 = 随机分配。 */
    public int p2pUdpPort = 0;

    /** 允许按会话探测并交换公网 IPv6。中心或任一客户端关闭时，该撮合只尝试 IPv4。 */
    public boolean p2pIpv6 = true;

    /** 中转已可用时，允许中心安排两次有上限的后台直连探测。任一端关闭即保持原中转。 */
    public boolean p2pRelayUpgrade = true;

    /** 首次直连成功后为这一条可靠流预登记加密备用路径。中心和任一端均可禁用。 */
    public boolean p2pDirectFallback = true;

    /** 启用原版登录验证的中心总是核对 PLAY 档案。离线服可显式要求名字及 UUID 也完全一致。 */
    public boolean requirePlayBindingOffline = false;

    /** 仅用于受信任的局域网。中心和两端都开启才允许交换控制连接所用的单个私网 IPv4。 */
    public boolean p2pLan = false;

    // ------------------------------------------------------------ 区块与分组

    /**
     * 区块申请被拒（目标或缓冲层被其他组占用）后的重试间隔（秒，Phase 2）。
     * 被拒的区块在主客户端侧保持"未加载"（玩家视野空白），按此间隔向服务端
     * 重新申请；Phase 3 的预连接/合并流程会在此基础上主动触发组合并。
     */
    public int chunkClaimRetrySeconds = 10;

    /**
     * 中心服的整合包兼容选项。所有在线玩家共用同一个计算进程，不因相距很远、跨维度或
     * 新玩家跑分更高而另建组。正常退出和故障接替仍可更换主端，存档权限另行配置。
     */
    public boolean singleComputeGroup = false;

    /**
     * 未声明演算范围的计算模组默认共用一台主端。旧文件没有该项时保留原有选主方式，
     * 只在首次生成中心配置时开启。singleComputeGroup 始终优先，任何分析都不能将其关闭。
     */
    public boolean automaticCompatibility = false;

    /**
     * 副端进入组世界后，可用物理内存达到该阈值才提前加载一个计算 JVM。
     * 设为 0 或负值关闭预热。这个门槛只影响本机资源消耗，不改变中心的选主判定。
     */
    public long workerPrewarmMinFreeBytes = 4L * 1024 * 1024 * 1024;

    // ------------------------------------------------------------ 算力与内存

    /**
     * 成为主客户端的<b>内存门槛</b>：整机可用物理内存下限（字节）。
     * 规范："算力分配：……同时成为主客户段还有一个条件为目前剩余的内存大小 服务端可以设定
     * 剩余的内存大小 默认为0.5GB" —— 故默认值恒为规范指定的 0.5 GB（512MB），不随版本调整。
     * <p>
     * <b>语义</b>：这不是"模组自己还能用多少堆内存"的门槛，而是<b>整机可用物理内存</b>的
     * 下限 —— {@link imsng.player_to_player.compute.ComputeScore#freeMemoryBytes()} 由客户端
     * 上报整机空闲物理内存。原因：主客户端要在本机运行集成服务端（原版客户端 + 服务端同一个
     * JVM，含接管全部区块 tick 与副客户端影子数据），内存开销比副客户端高 1~2GB 量级，
     * 门槛取的是"跑完集成服务端之后还要留得下的余量"。
     * <p>
     * <b>调参建议</b>：默认 512MB 是规范值、对老配置保持兼容；低内存机器（整机 ≤ 4GB，
     * 或同时开光影/大型整合包）应由服务端管理员把本字段调到 1GB（1073741824）以上，
     * 避免选出"当上主客户端就开始 OOM/狂换页"的主。
     * <p>
     * 客户端在控制会话建立后定期刷新剩余内存。合并、分离等必须交接的场景若全员
     * 都低于门槛仍沿用确定性降级，主动抢主和异常接管不得使用放宽结果。
     */
    public long minFreeMemoryBytes = 512L * 1024 * 1024;

    /** 主动换主需超过此优势。异常接管和备用选址在门槛内优先使用预热与副本，0 恢复按分数决胜。 */
    public int primaryScoreMarginPercent = 15;

    /** 当前组所有在线副端均有已确认的落点和玩家存档时，允许中心服在主端异常掉线后组织重连。 */
    public boolean automaticPrimaryRecovery = true;
    /** 中心按维度和生物类别协调多组自然生成。关闭时由各计算服单独使用原版限制。 */
    public boolean coordinateNaturalSpawns = true;
    /**
     * 中心服可选的逐 Tick 耐久提交。启用后，每一轮有效模拟都需持久化完整列与在线玩家，
     * 再推进下一轮。慢盘、远距离链路或大视距会降低 TPS，默认沿用异步存档。
     */
    public boolean durableTickCommits = false;
    /** 将合并时的候选区块提前暂存到中心，冻结后只传真正变化的内容与时间戳。 */
    public boolean prestageMergeCheckpoints = true;

    /** 本机作为副端可用于已确认区块副本的内存上限。0 禁用本机接收。 */
    public int standbyCacheMiB = 32;
    /** 本机作为主端给选定副端发送只读预取流的速率，0 禁用本机发送。 */
    public int standbyUploadKiBPerSecond = 256;

    /** 是否启用 Geekbench 非官方 API 查询单核算力（失败自动降级为本地跑分）。 */
    public boolean geekbenchLookupEnabled = true;

    // ------------------------------------------------------------ 环境文件

    /**
     * 服务端指定的"非环境文件"路径（相对服务端根目录，正斜杠分隔）。
     * 规范：服务端可以指定哪些文件夹或者文件为非环境文件。
     * 内置排除项（logs/、world/region 等）见 EnvironmentScanner，不需要写在这里。
     */
    public List<String> nonEnvironmentPaths = new ArrayList<>();

    /** 主客户端允许回传的环境路径树。默认仅配置；世界数据不走此通道。 */
    public List<String> environmentUploadPaths = new ArrayList<>(List.of("config"));

    /** 只需中心下发的自定义数据目录。授权回传的自建目录也会在新主启动前刷新。
     * 该选项不授予写入权限。脚本、依赖、配置等启动资源仍固定在本次登录版本。 */
    public List<String> environmentDynamicPaths = new ArrayList<>();

    /** 限制同一数据子树只能由一个组写入。此项只缩小已有的回传权限，不自动开放路径。 */
    public List<String> environmentSingleWriterPaths = new ArrayList<>();

    /**
     * 同版计算组可启用原版计分板、命令存储、地图和已授权 SavedData 的实时同步。
     * 旧部署默认关闭，以免旧端仍使用独立地图计数器。此项不改变环境回传白名单。
     */
    public boolean sharedWorldDocuments = false;

    /** 单个环境配置上传上限；大文件应由管理员发布，避免控制面被大包长期占用。 */
    public int environmentUploadMaxBytes = 8 * 1024 * 1024;

    /**
     * 环境文件传输分块大小（字节）。加载时被 clamp 到
     * [{@link #MIN_ENV_FILE_CHUNK_BYTES}, {@link #MAX_ENV_FILE_CHUNK_BYTES}]：
     * 超过协议最大帧长会让对端解帧器抛 TooLongFrameException 断连，且原因难排查。
     */
    public int envFileChunkBytes = 1024 * 1024;

    /**
     * 客户端是否优先从中转服务端同步环境文件（Phase 2，规范：中转服务端
     * "同时可以给主客户端和副客户端分发模组文件以及配置文件"）。
     * 仅当中心环境预检下发了独立中转地址时生效；中转端未就绪/同步失败时
     * 自动回退为直连服务端同步，不影响可用性。默认关闭（保守）。
     */
    public boolean envSyncViaRelay = false;

    /** 兼容旧的未签名服务器。已记录身份的地址即使关闭本开关也不能退回未签名清单。 */
    public boolean requireSignedEnvironments = false;

    /** 客户端可预置发布者公钥的 SHA-256。键使用规范的主机名和游戏端口，支持显式换钥。 */
    public java.util.Map<String, String> environmentPublisherPins = new java.util.TreeMap<>();

    /**
     * 中转服务端从上级服务端重新校验环境清单的间隔（分钟，Phase 2）。
     * 中转端启动时全量同步一次，此后按该间隔比对上级全局哈希，
     * 有变化才重新拉取差异文件。
     */
    public int proxyEnvResyncMinutes = 10;

    /**
     * 非当前环境快照从最后访问起的保留时间（分钟）。保留窗口让慢速客户端能够继续
     * 下载旧 snapshotId；内容寻址 Blob 会跨版本复用，因此默认 120 分钟通常只增加
     * 少量实际变化文件的磁盘占用。
     */
    public int envSnapshotRetentionMinutes = 120;

    /** 分块大小下限（64 KB）：再小传输轮次过多，纯浪费往返。 */
    private static final int MIN_ENV_FILE_CHUNK_BYTES = 64 * 1024;

    /**
     * 分块大小上限：协议最大帧长减 64 KB 余量（帧头 + JSON 段 + 路径等元数据），
     * 保证 ENV_FILE_DATA 整帧不会超过对端 LengthFieldBasedFrameDecoder 的上限。
     */
    private static final int MAX_ENV_FILE_CHUNK_BYTES = Protocol.MAX_FRAME_BYTES - 64 * 1024;

    // ------------------------------------------------------------ 服务端行为

    /** 服务端模式下是否挂起世界 tick（核心特性；关闭则回退为原版行为，便于排障）。 */
    public boolean suspendWorldTick = true;

    /** 是否禁用出生点常加载区块（规范：装载了该模组的服务器不加载出生点常加载区块）。 */
    public boolean disableSpawnChunks = true;

    /**
     * 所有玩家离线后是否允许中心接管仍有效的强加载和传送门区块。即使允许，也必须先确认
     * 中心与计算服的模组清单一致。依赖外部数据服务、脚本或机器私有配置时可主动关闭。
     */
    public boolean simulateWhenEmpty = true;

    /** 中心服活动区块日志封段门槛（MiB）。0 关闭后续封段，已经封存的段仍须保留。 */
    public int chunkJournalSegmentMiB = 64;

    // ------------------------------------------------------------ 注册表后端

    /** MySQL 区块注册表后端（可选；默认用本地 JSON 持久化）。 */
    public MysqlConfig mysql = new MysqlConfig();

    public static final class MysqlConfig {
        public boolean enabled = false;
        public String jdbcUrl = "";
        public String username = "";
        public String password = "";
    }

    // ------------------------------------------------------------------ IO

    /**
     * 读取总配置；文件不存在（或损坏）时按默认值创建并落盘。
     *
     * @param path        配置文件路径
     * @param defaultMode 首次生成时的默认模式（按运行环境自动检测的结果）
     */
    public static GlobalConfig loadOrCreate(Path path, NodeMode defaultMode) {
        try {
            GlobalConfig loaded = JsonUtil.readFile(path, GlobalConfig.class);
            if (loaded != null) {
                loaded.sanitize();
                // 回写一次：老版本配置升级后补齐新增字段
                loaded.save(path);
                return loaded;
            }
        } catch (Exception e) {
            LOGGER.warn("总配置读取失败，使用默认值重建: {}", path, e);
        }
        GlobalConfig config = new GlobalConfig();
        config.mode = defaultMode.id();
        config.automaticCompatibility = defaultMode == NodeMode.SERVER;
        config.save(path);
        LOGGER.info("已生成默认总配置: {} (mode={})", path, config.mode);
        return config;
    }

    /**
     * 加载后校正非法配置值。目前只处理 envFileChunkBytes：
     * 配置过大时 ENV_FILE_DATA 帧会超过对端解帧上限，对端直接
     * TooLongFrameException 断连，环境同步反复失败且日志里看不出根因 ——
     * 在加载入口就 clamp 并告警，把问题暴露在配置层而不是网络层。
     */
    private void sanitize() {
        standbyCacheMiB = Math.max(0, Math.min(256, standbyCacheMiB));
        standbyUploadKiBPerSecond = standbyUploadKiBPerSecond <= 0
                ? 0 : Math.max(64, Math.min(16_384, standbyUploadKiBPerSecond));
        primaryScoreMarginPercent = Math.max(0, Math.min(100, primaryScoreMarginPercent));
        chunkJournalSegmentMiB = Math.max(0, Math.min(4096, chunkJournalSegmentMiB));
        if (envFileChunkBytes < MIN_ENV_FILE_CHUNK_BYTES
                || envFileChunkBytes > MAX_ENV_FILE_CHUNK_BYTES) {
            int clamped = Math.max(MIN_ENV_FILE_CHUNK_BYTES,
                    Math.min(envFileChunkBytes, MAX_ENV_FILE_CHUNK_BYTES));
            LOGGER.warn("envFileChunkBytes={} 超出合法区间 [{}, {}]，已校正为 {}",
                    envFileChunkBytes, MIN_ENV_FILE_CHUNK_BYTES, MAX_ENV_FILE_CHUNK_BYTES, clamped);
            envFileChunkBytes = clamped;
        }
        if (envSnapshotRetentionMinutes < 10) {
            LOGGER.warn("envSnapshotRetentionMinutes={} 过小，已校正为 10 分钟",
                    envSnapshotRetentionMinutes);
            envSnapshotRetentionMinutes = 10;
        }
    }

    /** 落盘（原子写，避免半写损坏）。 */
    public void save(Path path) {
        try {
            JsonUtil.writeFileAtomic(path, this);
        } catch (IOException e) {
            LOGGER.error("总配置保存失败: {}", path, e);
        }
    }

    /** 解析后的节点模式（配置串非法时兜底为 client）。 */
    public NodeMode nodeMode() {
        return NodeMode.fromId(mode, NodeMode.CLIENT);
    }
}
