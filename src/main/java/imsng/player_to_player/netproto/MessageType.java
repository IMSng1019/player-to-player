package imsng.player_to_player.netproto;

import java.util.HashMap;
import java.util.Map;

/**
 * 控制协议消息类型总表。
 * <p>
 * 编号分区（便于扩展与阅读）：
 * <pre>
 *   1-9    连接管理（握手/心跳/错误）
 *   10-19  环境文件同步与 mod 分发
 *   20-29  区块注册表（申请/释放/数据/探测）
 *   30-39  算力与角色
 *   40-49  P2P 打洞协助
 *   50-59  中转（relay）
 *   60-69  日志
 *   70-79  指令与聊天路由（Phase 4）
 *   80-89  合并与分离（Phase 3）
 *   90-99  特殊加载：末影珍珠/传送门（Phase 4）
 *   100-109 主客户端耐久退出事务
 * </pre>
 * 新增类型只增不改号，保证协议向后兼容。
 */
public enum MessageType {

    // ---------------------------------------------------------- 连接管理 1-9
    /** C→S 握手。玩家身份和算力信息之外，正式登录带 monitorBinding，受限退出重连带 exitBinding。 */
    HELLO(1),
    /** S→C 握手应答。playBindingPending 只表示等待，playBound 和 exitOnly 表明配对和用途。 */
    HELLO_ACK(2),
    /** 双向心跳请求。 */
    PING(3),
    /** 双向心跳应答。 */
    PONG(4),
    /** 通用错误应答（json: code, message）。 */
    ERROR(5),

    // ------------------------------------------------ 环境同步与 mod 分发 10-19
    /** C→S 请求环境清单。 */
    ENV_MANIFEST_REQUEST(10),
    /** S→C 环境清单（相对路径 → sha256/大小 + 全局哈希）。 */
    ENV_MANIFEST(11),
    /** C→S 请求某个环境文件的某一块（json: path, offset）。 */
    ENV_FILE_REQUEST(12),
    /** S→C 环境文件数据块（json: path, offset, total, last；binary: 文件内容）。 */
    ENV_FILE_DATA(13),
    /** C→S 请求按前缀过滤后的 mod 清单（json: role）。 */
    MOD_LIST_REQUEST(14),
    /** S→C mod 清单（文件名 + 前缀解析结果 + sha256）。 */
    MOD_LIST(15),
    /** v8：登录前只读环境会话，不登记玩家、不授予世界写权限。 */
    ENV_PREFLIGHT(16),
    /** v8：环境版本已变化；客户端准备新缓存，不能直接覆盖运行中的实例。 */
    ENV_CHANGED(17),
    /** v8：主客户端提交携带基础版本的环境文件变更（分块与提交共用此类型）。 */
    ENV_UPLOAD(18),
    /** v8：环境变更的接受、冲突或拒绝结果。 */
    ENV_UPLOAD_RESULT(19),

    // ---------------------------------------------------------- 区块注册 20-29
    /** C→S 申请加载区块（json: dimension, x, z, groupId；可选布尔 forward 仅提示同连接排队次序）。服务端检查本块+四邻。 */
    CHUNK_CLAIM_REQUEST(20),
    /** S→C 申请结果（granted / 拒绝原因：占用组、阻塞区块；hasServerData 指示走服务端数据还是种子生成）。 */
    CHUNK_CLAIM_RESPONSE(21),
    /** C→S 卸载区块（json: dimension, x, z, groupId, releaseId；binary: 可选最终区块数据）。 */
    CHUNK_RELEASE(22),
    /** S→C 卸载确认（json: released, finalDataWritten；相同 releaseId 重放原结果）。 */
    CHUNK_RELEASE_ACK(23),
    /** C→S 区块数据增量上传（主客户端实时同步修改；Phase 2）。 */
    CHUNK_DATA_UPLOAD(24),
    /** C→S 请求服务端已有区块数据（之前被加载过的区块）。 */
    CHUNK_DATA_REQUEST(25),
    /** S→C 区块数据（binary: 区块 NBT）。 */
    CHUNK_DATA(26),
    /**
     * C→S 区块占用<b>只读探测</b>（Phase 4；json: dimension, x, z, groupId）：
     * 与 {@link #CHUNK_CLAIM_REQUEST} 同一套"目标 + 四邻"检查，但<b>不登记任何占用</b>。
     * 传送门预检（玩家站进传送门时提前检查对面维度是否被其他组占用，被占则提前
     * 触发预连接/合并）与末影珍珠交接判定（珍珠即将飞入的区块归属查询）共用。
     */
    CHUNK_PROBE_REQUEST(27),
    /** S→C 探测结果（json: blocked, blockingChunk, blockingGroup；空闲时 blocked=false）。 */
    CHUNK_PROBE_RESPONSE(28),
    /**
     * C→S 客户端已收到正释放 ACK，可回收对应耐久回执（json: releaseId, groupId）。
     * 服务端以同类型回复 accepted；重复确认始终安全。
     */
    CHUNK_RELEASE_RECEIPT_CONFIRM(29),

    // ---------------------------------------------------------- 算力角色 30-39
    /** C→S 算力上报（json: ComputeScore 序列化）。 */
    COMPUTE_REPORT(30),
    /** S→C 角色指派（json: role=primary/secondary, groupId, primaryClientId）。 */
    ROLE_ASSIGN(31),
    /** C→S 玩家位置更新（玩家表；json: uuid, dimension, x, y, z）。 */
    PLAYER_POS_UPDATE(32),
    /**
     * C→S 角色指派申请（Phase 2）：客户端环境同步完成、准备进入世界时发出。
     * 服务端按玩家存档位置查区块注册表/组表决定主副角色，以 {@link #ROLE_ASSIGN}
     * 作为应答（携带 _rid）。
     */
    ROLE_REQUEST(33),
    /**
     * C→S 组世界就绪通告（Phase 4）：主客户端的集成服务端完成 LAN 发布、可以
     * 接待副客户端隧道时发出（json: groupId）。服务端据此冲刷组分离时暂存的
     * 副客户端重定向指派（新主的世界没就绪前推送重定向必然失败）。
     */
    GROUP_WORLD_READY(34),

    // ---------------------------------------------------------- 打洞协助 40-49
    /** C→S 请求与目标组的主客户端建立 P2P（json: targetGroupId 或 targetClientId）。 */
    P2P_CONNECT_REQUEST(40),
    /** S→C 向双方下发对方公网 endpoint（json: peerClientId, ip, port, natType, sessionId）。 */
    P2P_ENDPOINT_EXCHANGE(41),
    /** C→S 打洞结果。双方成功时通过 directFallback 协商是否给该直连预备中转。 */
    P2P_RESULT(42),
    /**
     * S→C 中转降级指示（Phase 2）：某次打洞会话至少一方回报失败且中转可用时，
     * 服务端向<b>双方</b>下发本消息（json: sessionId, peerClientId, relayAddress,
     * relayPort；relayAddress 空串 = 复用服务端主机地址）。双方各自与中转端建立
     * {@code RelayClient} 会话。成功指示含独立 relayContext、对端指纹和二进制公钥；
     * rejected=true 表示无法交付业务通道。
     */
    P2P_USE_RELAY(43),
    /**
     * C→S P2P 公钥指纹上报。JSON 附带身份与能力，二进制附件为同一把公钥的 X.509 编码。
     * <p>
     * 客户端把本次控制会话所用 X25519 公钥的 SHA-256 指纹（64 位小写十六进制）
     * 报给服务端；服务端在撮合时把该指纹作为 {@link #P2P_ENDPOINT_EXCHANGE}
     * 的 {@code peerKeyFingerprint} 下发给对端，双方在 UDP 明文 KEY 交换后
     * 比对指纹 —— 路径攻击者无法再用"替换公钥"的方式做中间人。
     * <p>
     * <b>身份以 HELLO 锚定的连接身份为准</b>：json 里的 clientId 只作日志对照，
     * 与连接身份不符的上报一律拒绝（防伪造他人指纹）。
     */
    P2P_KEY_REPORT(44),
    /**
     * S→C 要求客户端上报 P2P 公钥指纹（无字段）。
     * <p>
     * 撮合时若任一方指纹尚未就绪，服务端先发本消息按需索要，收到
     * {@link #P2P_KEY_REPORT} 后再下发 endpoint；服务端有超时兜底
     * （见 P2PBrokerHandlers），不会永久卡住撮合。
     */
    P2P_KEY_REQUEST(45),

    // -------------------------------------------------------------- 中转 50-59
    /** C→Relay 在中转端注册自己（json: clientId），建立可被寻址的中转会话。 */
    RELAY_REGISTER(50),
    /** 双向中转。JSON 提供路由头，二进制附件为两端封装的密文。 */
    RELAY_FORWARD(51),

    // -------------------------------------------------------------- 日志 60-69
    /** C→S 主客户端日志上传（json: playerName, append；binary: 日志文本）。 */
    LOG_UPLOAD(60),

    // ------------------------------------------------ 指令与聊天路由 70-79（Phase 4）
    /**
     * 指令逐级传递（规范"服务器的指令处理"：副→主→中转→服务端→其他主→其他副）。
     * 各种用法靠 JSON 字段区分，请求一律 reply 同类型（_rid 关联）：
     * <ul>
     *   <li><b>上送</b> C→S（json: playerUuid, playerName, command, dimension, x, y, z）：
     *       玩家在聊天栏敲的<a>每一条</a>指令都由主客户端的集成服务端无条件上送
     *       （本地执行已被拦截取消），副客户端的指令经隧道汇聚到主客户端，同一入口；</li>
     *   <li><b>转发执行</b> S→C（json: execute=true, command, sourceUuid, sourceName,
     *       permissionLevel, origin, dimension）：服务端把指令下发给目标组的主客户端，
     *       应答 {executed, message}。origin=true 表示"发起组自己那一次执行"——
     *       指令源用发起玩家实体（@s/@p/~ 保持原版语义）；origin=false 的虚拟源锚在
     *       该组主世界出生点（只服务世界状态类/绝对坐标/具名目标类指令）；</li>
     *   <li><b>上送应答</b> S→C reply（json: message[, messageJson][, action]）：服务端聚合后的
     *       结果文案，发起端直接显示（规范"如果被执行 则将执行端的消息返回发出指令的端"
     *       /"在指令被传递完所有的端都报错后则返回本地的报错信息"）；messageJson 是解析类
     *       报错的可本地化组件；action="teleport" 时附 dimension/x/y/z —— 服务端按玩家表
     *       解析出的跨组 tp，由发起方主客户端在本地执行传送（随后的移动由加载门控/分离
     *       监视接管）。
     *       <b>handled 字段已废弃</b>（保留仅为向后兼容的读出方无感）：服务端一律置 true，
     *       客户端按 message/messageJson/action 决定显示与行为。</li>
     *   <li><b>跨组传送反馈</b> S→C 单向通知（json: feedbackTo, message，无 _rid）：
     *       仅发给声明 commandRouting &gt;= 2 且仍在线的原发令人。旧组的请求另回空文本，
     *       此通知不允许携带执行指令，也不交给计算服执行。</li>
     * </ul>
     */
    COMMAND_RELAY(70),
    /**
     * 聊天/系统消息全网分发（规范"服务器的信息处理"）。
     * <ul>
     *   <li>C→S（json: playerUuid, playerName, text）：主客户端上送本组聊天
     *       （含副客户端 —— 它们的聊天经隧道天然汇聚到主客户端的集成服务端）；</li>
     *   <li>S→C（json: playerName, text [, playerUuid, directChat, privateTo]）：
     *       若同一目标组全员 HELLO 声明 directChat，中心以 directChat=true 逐人下发公聊，
     *       玩家进程自行显示；否则仍发给该组主客户端在组服内广播。
     *       privateTo 非空 = 跨组私聊（/msg），只投递给该玩家。</li>
     * </ul>
     */
    CHAT_RELAY(71),
    /**
     * 权限下发（S→C，单向，无应答）：把<b>该组全部成员</b>在物理服务端 ops 名单上的
     * 真实权限等级推给该组全部成员（json: groupId, members:[{uuid, name, level, properties?}],
     * onlinePlayers?:[{uuid, name, groupId?, primary?}]）。properties 为原版认证资料。
     * onlinePlayers 用于跨组补全、玩家列表及进退提示，缺少完整分组信息时仅用于补全。
     * 两个字段均为加性字段，旧节点可忽略；权限仍只授权 members 中的本组成员。
     * <p>
     * 主客户端据此在<b>自己的集成服务端</b>里按名单精确落权（本地权限位 = 真实等级，
     * 不做钳制）—— F3+F4 的游戏模式切换、指令补全树、以及未被拦截的执行路径
     * （告示牌/命令方块/第三方程序化调用）都按该等级生效；而<b>跨组广播执行</b>的
     * 权限仍单独钳制到 {@code FORWARD_PERMISSION_CAP}，两者作用面不同。
     * <p>
     * 触发时机：角色指派（ROLE_REQUEST 后强制重推，客户端此刻已注册好处理器）、
     * 合并提交、分离、HELLO 重连、离线，以及权限与目录的周期性 diff。
     * 语义上它是"缓存"，权威始终在物理服务端。
     */
    PERMISSION_RELAY(72),

    // ---------------------------------------------------- 合并与分离 80-89（Phase 3）
    /**
     * C→S 合并申请（json: targetGroupId, reason, requestedChunk, blockingChunk, recheckContact）。
     * 仅真实区块申请被拒时发出，服务端核实申请格、阻塞格与持有者。
     * 旧 v11 只有 blockingChunk，代表申请格，不开启反向复查请求。
     * 以 {@link #MERGE_PLAN}（携带 _rid）应答。
     */
    MERGE_REQUEST(80),
    /**
     * S→C 合并计划（json: mergeId, newPrimaryClientId, oldPrimaryClientId,
     * groupAId, groupBId, members[]）：服务端按算力表选出新主客户端
     * （规范"算力分配"：单核分最高且剩余内存达标者），双方主客户端各收一份。
     * 收到后 A（让出方）与 B（接管方）预建传输，等 MERGE_START 后开始预同步。
     */
    MERGE_PLAN(81),
    /**
     * C→S 合并阶段回报（json: mergeId, phase, success, detail）。
     * 新版申请组以及在 transport_ready 声明 recheckContact 的对端主客户端，
     * 可接收 S→C check_contact，用 C→S contact_checked 回复仍被对方阻塞的真实请求。
     * 其余 phase 包括 transport_ready / presync_started / snapshot_done / caught_up / switched / failed。
     * 服务端据此推进/回滚合并状态机（失败 → MERGE_ABORT 双方，各自恢复原状）。
     */
    MERGE_PROGRESS(82),
    /**
     * S→C 合并中止（json: mergeId, reason）：任一方失败/掉线时服务端向双方下发，
     * A 继续运行，B 丢弃影子实例（规范"若 B 追赶失败或断开，A 继续运行，
     * 服务端取消合并"）。
     */
    MERGE_ABORT(83),
    /**
     * S→C 合并完成确认（json: mergeId, groupId, primaryClientId, members[]）：
     * 服务端在收到 switched 回报后更新组表/注册表归属，向新组全体成员广播
     * 最终成员视图；副客户端据此把隧道重定向到新主客户端。
     */
    MERGE_COMMIT(84),
    /**
     * C→S v7两阶段分离（json: groupId, splitId, phase）：prepare额外携带
     * departingClientIds[]、regions[]，只预约边界并通知成员断开；源端排空旧区块、
     * 最终玩家数据确认后发commit。cancel安全回滚，status消除应答丢失的不确定性。
     */
    SPLIT_REQUEST(85),
    /** S→C 分离状态（json: granted, splitId, phase, newGroupId, newPrimaryClientId）。 */
    SPLIT_ACK(86),
    /**
     * C→S 玩家数据上行（json: playerUuid, playerName, uploadSequence；binary: gzip 玩家 NBT）。
     * 分离前主客户端上传离组玩家的最终数据；合并/退出时亦可用（Phase 3/4 玩家数据
     * 上行的收口）。服务端写入世界 playerdata/&lt;uuid&gt;.dat ——
     * {@code RoleAssignHandler} 的存档定位与环境同步天然消费同一份数据。
     */
    PLAYER_DATA_UPLOAD(87),
    /** C→S 请求玩家数据（json: playerUuid）；本人或其组主客户端可请求。 */
    PLAYER_DATA_REQUEST(88),
    /** S→C 玩家数据（json: exists；binary: gzip 玩家 NBT）。 */
    PLAYER_DATA(89),

    // ---------------------------------------------------- 特殊加载 90-99（Phase 4）
    /**
     * 末影珍珠交接（规范"末影珍珠"特殊加载）。双向复用：
     * <ul>
     *   <li>C→S（json: targetGroupId, dimension, throwerUuid, throwerName；
     *       binary: gzip 珍珠 NBT）：珍珠即将飞入被其他组占用/缓冲的区块时，
     *       抛出者所在组把珍珠实体整体交给目标组演算（避免为一颗珍珠触发合并 ——
     *       规范"该加载方案可以使合并次数大量减少"）；</li>
     *   <li>S→C（同 json + binary）：服务端转发给目标组主客户端，其在本组
     *       集成服务端内重生成珍珠实体继续飞行。</li>
     * </ul>
     */
    PEARL_HANDOFF(90),
    /**
     * 末影珍珠落点回报（json: throwerUuid, dimension, x, y, z）。
     * 落点组主客户端→S→抛出者所在组主客户端：规范"当末影珍珠落地后则看做一个
     * 小型的 tp 指令"——抛出者的主客户端把玩家传送到落点（含跨维度 + 原版 5 点
     * 摔落伤害），随后的合并/分离由加载门控与分离监视自然接管。
     */
    PEARL_LANDED(91),

    // ---------------------------------------------------- 主客户端耐久退出 100-109
    /**
     * C→S 退出保护意图（json: shutdownId/clientId/groupId/players[]/chunks[]）。
     * 服务端先持久化 pending 元数据再应答；pending 期间主客户端断线不得释放组占用。
     * 同类型应答 json: accepted, committed。
     */
    EXIT_BEGIN(100),
    /**
     * C→S 最终玩家 NBT 分片（json: shutdownId, playerUuid, fragmentIndex,
     * fragmentCount, totalBytes, sha256；binary: gzip NBT 片段）。服务端完整重组、
     * 校验并耐久替换 playerdata 后，以同类型应答 json: accepted, written。
     */
    EXIT_PLAYER_DATA(101),
    /**
     * C→S 实际需要覆盖的最终区块 NBT 分片（除区块键外，字段同玩家分片）。
     * 干净区块不发送本消息；同类型应答 json: accepted, written。
     */
    EXIT_CHUNK_DATA(102),
    /**
     * C→S 提交退出事务（json: shutdownId, writtenChunks[]）。服务端验证已收到集合，
     * 将玩家数据、written 区块尾部和 ownership release 意图作为一个复合 WAL 事务
     * （多条有界数据片 + 终结标记）一次 force 后立即应答 committed；正式玩家文件、
     * MCA 与注册表 checkpoint 异步物化。
     */
    EXIT_COMMIT(103),
    /**
     * C→S 运行期区块增量批次（binary: {@link imsng.player_to_player.group.ChunkDeltaBatch}）。
     * 服务端先追加 WAL 并 force 一次，再异步物化 MCA；ACK 携带 durableEpoch。
     */
    CHUNK_DATA_BATCH(104),
    /** C→S 退出尾部区块批次；阶段 ACK 只表示已暂存，最终耐久性由 EXIT_COMMIT 提供。 */
    EXIT_CHUNK_BATCH(105),
    /** C→S 断线重连查询退出事务状态（json: shutdownId）。 */
    EXIT_STATUS(106),
    /** S→C 真实接触复核通过，允许原主开始预同步。计划带 startReceiver 时接管端也等此消息。 */
    MERGE_START(107),
    /** S→C 权威归属已变化；仅提示重试，绝不代表区块已经授予。v6。 */
    CHUNK_OWNERSHIP_CHANGED(109),
    /** S→C 原组其余成员已执行编排性断开，原主可以关闭旧 LAN。v6。 */
    MERGE_DRAINED(110),
    /** v7：离组成员先断开旧游戏连接，控制连接保留，等待旧区域耐久卸载。 */
    SPLIT_PREPARE(111),
    /** v7：源主取消分离准备；只有源排空/恢复屏障后才允许成员回原组。 */
    SPLIT_ABORT(112),
    /** v7：交接超时/源离线，离组端结束等待并显示明确错误，不能私自恢复旧写者。 */
    SPLIT_FAILED(113),
    /** 冻结尾部的临时分片，按 mergeId 归集，收片确认不等价于已合并。 */
    MERGE_CHECKPOINT(114),
    /** 查询已知合并决定，不重新授予区块或玩家写权。 */
    MERGE_STATUS(115),
    /** 计算端定期查询中心交回的强加载与传送门坐标。清单只提示加载，仍需逐区块申请归属。 */
    IDLE_TICKETS(116),
    /** v14：中心请求已授权主端的本维度强加载清单，只读，不能借此安装票据。 */
    FORCELOAD_QUERY(117),
    /** v14：管理员按需查询一个固定视窗，返回只读组统计和连续段压缩的区块图。 */
    MONITOR_SNAPSHOT(118),
    /** v15：可选的逐 Tick 复合提交，分片接收与整帧耐久确认严格区分。 */
    TICK_COMMIT(119),

    /** v8：仅父子进程回环通道使用的运行时请求，不能在协调服务端注册。 */
    WORKER_CONTROL(120),
    /** v8：仅父子进程回环通道使用的就绪、退出与状态事件。 */
    WORKER_EVENT(121),

    /** v15 可选能力 simulationLinks=1，计算端报告活跃依赖，中心只返回需要复核的异组端点。 */
    SIMULATION_LINKS(122),

    /** v9：请求当前世界字段快照（首次加入、重连及无法补齐时使用）。 */
    METADATA_SNAPSHOT_REQUEST(130),
    /** v9：带世界身份、任期和版本的有类型 NBT 全量快照。 */
    METADATA_SNAPSHOT(131),
    /** v9：携带基础版本及稳定操作 ID 的字段修改或全局命令请求。 */
    METADATA_CHANGE(132),
    /** v9：已耐久提交的结果补丁，含显式删除集合。 */
    METADATA_PATCH(133),
    /** v9：计算进程应用确认；不代表实体和区块迁移完成。 */
    METADATA_ACK(134),
    /** v9：请求缺失版本；日志不足时退回新快照。 */
    METADATA_CATCHUP(135),
    /** v9：睡眠报告、唯一生成尝试和计划函数派发。 */
    METADATA_EVENT(136);

    private final int id;

    private static final Map<Integer, MessageType> BY_ID = new HashMap<>();

    static {
        for (MessageType type : values()) {
            MessageType previous = BY_ID.put(type.id, type);
            if (previous != null) {
                throw new IllegalStateException("消息类型编号冲突: " + type + " 与 " + previous);
            }
        }
    }

    MessageType(int id) {
        this.id = id;
    }

    public int id() {
        return id;
    }

    /** 按编号解析；未知编号返回 null（上层应答 ERROR 并记日志，不抛异常防止恶意帧打崩连接）。 */
    public static MessageType fromId(int id) {
        return BY_ID.get(id);
    }
}
