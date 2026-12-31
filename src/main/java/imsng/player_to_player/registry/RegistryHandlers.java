package imsng.player_to_player.registry;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.util.ThreadPools;
import imsng.player_to_player.server.ConnectionIdentity;
import imsng.player_to_player.server.ExitTransactionHandlers;
import imsng.player_to_player.server.GroupTable;
import imsng.player_to_player.server.HelloHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * 区块注册表子系统的控制协议消息处理器（服务端侧，DESIGN.md 第 5 节；
 * 协议语义见 {@code netproto/MessageType.java} 20-29 段注释）。
 * <ul>
 *   <li>{@code CHUNK_CLAIM_REQUEST}（json: dimension, x, z, groupId，可选 forward）→
 *       {@code CHUNK_CLAIM_RESPONSE}（授予时附 hasServerData 指示走服务端数据还是种子生成，
 *       其他组占用时返回 blockingChunk 和 blockingGroup，中心交还模拟权时仅返回 granted=false）；</li>
 *   <li>{@code CHUNK_RELEASE}（json: dimension, x, z, groupId, releaseId；binary 可携带最终
 *       区块数据）→ {@code CHUNK_RELEASE_ACK}。规范"玩家卸载区块……将最后的区块
 *       数据由主客户端发给服务端"：binary 非空时先经 {@link ChunkWriteback} 写回
 *       世界日志并刷盘，<b>再</b>释放占用。顺序保证释放一经确认，其他组随后的申请
 *       立刻能看到 hasServerData=true；</li>
 *   <li>{@code CHUNK_PROBE_REQUEST}（json: dimension, x, z, groupId）→
 *       {@code CHUNK_PROBE_RESPONSE}（blocked / blockingChunk / blockingGroup）：
 *       与申请同一套"目标+四邻"检查但<b>不登记占用</b>（Phase 4 传送门预检、
 *       末影珍珠交接判定用，纯内存查表）；</li>
 *   <li>{@code PLAYER_POS_UPDATE}（json: uuid, dimension, x, y, z）：刷新玩家表，无应答。</li>
 * </ul>
 * <p>
 * 线程模型：claim 在同一会话内合批，耐久化后按区域探测存档，转 io() 池后应答；
 * release 在同一连接内收集独立坐标，解压、验证、世界日志和注册表刷盘都转入 IO 池。
 */
public final class RegistryHandlers {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/registry");

    private RegistryHandlers() {
    }

    /**
     * 把区块注册表相关处理器挂到控制服务器的分发表上。
     *
     * @param reg       消息路由注册表（ControlServer）
     * @param registry  区块注册表
     * @param players   玩家表
     * @param writeback 最终区块数据写回（Phase 2；null = 无写回能力，只释放占用）
     */
    public static void register(HandlerRegistry reg, ChunkRegistry registry, PlayerTable players,
                                ChunkWriteback writeback,
                                ExitTransactionHandlers exits, GroupTable groups) {
        ChunkReleaseExecutionTracker releaseTracker =
                new ChunkReleaseExecutionTracker();
        var claims = new ChunkClaimQueue<Claim>(ThreadPools.io(),
                (conn, batch) -> processClaims(conn, batch, registry, exits), RegistryHandlers::stale);
        reg.on(MessageType.CHUNK_CLAIM_REQUEST,
                (conn, msg) -> handleClaim(conn, msg, groups, claims));
        ChunkReleaseQueue releases = writeback instanceof ChunkWriteback.Batched batch
                ? new ChunkReleaseQueue(ThreadPools.io(),
                        (conn, items) -> processReleaseBatch(conn, items, registry, batch, exits, releaseTracker),
                        (conn, item) -> rejectRelease(conn, item, registry, releaseTracker))
                : null;
        reg.on(MessageType.CHUNK_RELEASE,
                (conn, msg) -> handleRelease(
                        conn, msg, registry, writeback, exits, releaseTracker, releases));
        reg.on(MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM,
                (conn, msg) -> handleReleaseConfirmation(
                        conn, msg, registry, exits, releaseTracker));
        reg.on(MessageType.CHUNK_PROBE_REQUEST, (conn, msg) -> handleProbe(conn, msg, registry));
        reg.on(MessageType.SIMULATION_LINKS, (conn, msg) -> handleLinks(conn, msg, registry, groups));
        reg.on(MessageType.PLAYER_POS_UPDATE,
                (conn, msg) -> handlePosUpdate(conn, msg, players, groups));
    }

    // ------------------------------------------------------------ 区块申请

    private record Claim(UUID group, ControlMessage request, BooleanSupplier authority) { }

    private static void stale(ControlConnection conn, Claim claim) {
        conn.send(error(claim.request(), "stale_session", "申请已被替换或会话正在退出"));
    }

    private static void handleClaim(ControlConnection conn, ControlMessage msg,
                                    GroupTable groups, ChunkClaimQueue<Claim> claims) {
        ChunkKey key = ChunkKey.fromControlJson(msg.json());
        UUID groupId = parseUuid(JsonUtil.getString(msg.json(), "groupId", ""));
        if (key == null || groupId == null || !groupId.equals(conn.peerId())) {
            conn.send(error(msg, "invalid_request", "dimension/x/z/groupId 缺失或非法"));
            return;
        }
        // 请求入队时固定组实例，实际授权时再检查一次，防止合并前排队的旧主请求复活。
        var authority = groups.primaryAuthority(groupId);
        // 只认 JSON 布尔值。方向只决定初次排队位置，没有授权含义。
        var hint = msg.json().get("forward");
        Boolean forward = hint != null && hint.isJsonPrimitive() && hint.getAsJsonPrimitive().isBoolean()
                ? hint.getAsBoolean() : null;
        claims.submit(conn, key, forward, new Claim(groupId, msg, authority));
    }

    /** 保留逐帧应答和请求编号，旧客户端不需要协商批量协议。锁序始终为会话 → 注册表 → 组。 */
    private static void processClaims(ControlConnection conn, List<ChunkClaimQueue.Attempt<Claim>> batch,
                                      ChunkRegistry registry, ExitTransactionHandlers exits) {
        UUID group = conn.peerId();
        Map<ChunkKey, ChunkRegistry.ClaimResult> results = new LinkedHashMap<>();
        boolean current;
        try {
            current = group != null && exits != null && exits.writeRealtimeIfAllowed(conn, () -> {
                Map<ChunkKey, BooleanSupplier> authorized = new LinkedHashMap<>();
                for (var attempt : batch) {
                    Claim claim = attempt.value();
                    // 同坐标超时重试可以替换已取出但仍在等待会话锁的申请。不同组代次分别校验。
                    if (group.equals(claim.group()) && attempt.dequeue()) {
                        authorized.put(attempt.key(), claim.authority());
                    }
                }
                if (authorized.isEmpty()) return false;
                results.putAll(registry.tryClaimBatch(group, authorized));
                return true;
            });
        } catch (RuntimeException failure) {
            LOGGER.error("批量区块申请未完成 group={} count={}", group, batch.size(), failure);
            for (var attempt : batch) {
                conn.send(error(attempt.value().request(), "claim_failed", "区块申请未完成，请重试"));
            }
            return;
        }
        for (var attempt : batch) {
            Claim claim = attempt.value();
            ChunkRegistry.ClaimResult result = results.get(attempt.key());
            if (!current || result == null || !claim.authority().getAsBoolean()) {
                stale(conn, claim);
                continue;
            }
            conn.send(claim.request().reply(MessageType.CHUNK_CLAIM_RESPONSE, claimResponse(result), null));
            LOGGER.debug("区块申请: {} 组={} granted={}", attempt.key().asString(), group, result.granted());
        }
    }

    /** 只有真实占用允许触发合并。临时预约仍保留组号供定向唤醒，中心交还模拟权时只重试。 */
    static JsonObject claimResponse(ChunkRegistry.ClaimResult result) {
        JsonObject out = new JsonObject();
        out.addProperty("granted", result.granted());
        if (!result.granted()) out.addProperty("mergeable", result.mergeable());
        if (result.granted()) {
            out.addProperty("hasServerData", result.hasServerData());
        } else if (!result.retryOnly()) {
            out.addProperty("blockingChunk", result.blockingChunk().asString());
            out.addProperty("blockingGroup", result.blockingGroup().toString());
        }
        return out;
    }

    // ------------------------------------------------------------ 区块释放

    private static void handleRelease(ControlConnection conn, ControlMessage msg,
                                      ChunkRegistry registry, ChunkWriteback writeback,
                                      ExitTransactionHandlers exits,
                                      ChunkReleaseExecutionTracker releaseTracker,
                                      ChunkReleaseQueue queue) {
        ChunkKey key = ChunkKey.fromControlJson(msg.json());
        UUID groupId = parseUuid(JsonUtil.getString(msg.json(), "groupId", ""));
        UUID releaseId = parseUuid(JsonUtil.getString(
                msg.json(), "releaseId", ""));
        if (key == null || groupId == null || releaseId == null
                || !groupId.equals(conn.peerId())) {
            conn.send(error(msg, "invalid_request",
                    "dimension/x/z/groupId/releaseId 缺失或非法"));
            return;
        }
        // 必须在进入 cached IO 队列前登记：排队中的旧重试同样会影响 receipt 的安全回收。
        if (!releaseTracker.begin(releaseId, groupId)) {
            conn.send(error(msg, "release_id_conflict",
                    "releaseId 已被另一组的在途释放请求占用"));
            return;
        }
        byte[] finalData = msg.binary();
        if (queue != null) {
            var release = new ChunkWriteback.Release(releaseId, key, finalData, registry.claimAuthority(key, groupId));
            // 排队只需操作数据和请求号，不能因附带无关的巨大 JSON 而突破二进制队列预算。
            var header = msg.reply(MessageType.CHUNK_RELEASE, null, null);
            queue.submit(conn, new ChunkReleaseQueue.Item(groupId, header, release));
            return;
        }
        // 未启用世界日志的兼容路径仍逐个交给 IO 池，不改变单列写回接口的调用方式。
        Runnable releaseTask = () -> {
            try {
                processRelease(conn, msg, registry, writeback, exits,
                        key, groupId, releaseId, finalData);
            } finally {
                // 成功、拒绝、异常都必须排空计数；若 confirmation 已到达，最后一个任务
                // 在这里安全回收 receipt，晚到旧请求便不可能再误伤后来重新 claim 的区块。
                releaseTracker.finish(releaseId, groupId, registry);
            }
        };
        try {
            ThreadPools.io().execute(releaseTask);
        } catch (RuntimeException schedulingFailure) {
            // 线程池关闭/拒绝执行时任务体不会进入 finally，必须在提交方补偿计数。
            releaseTracker.finish(releaseId, groupId, registry);
            LOGGER.warn("区块释放任务无法进入 IO 队列: {} 组={} releaseId={}",
                    key.asString(), groupId, releaseId, schedulingFailure);
            conn.send(error(msg, "release_scheduling_failed",
                    schedulingFailure.toString()));
        }
    }

    /** 同一短批只进入一次会话及退出保护，逐帧保留原请求号和独立回执。 */
    private static void processReleaseBatch(ControlConnection conn, List<ChunkReleaseQueue.Item> items,
                                            ChunkRegistry registry, ChunkWriteback.Batched writer,
                                            ExitTransactionHandlers exits, ChunkReleaseExecutionTracker tracker) {
        UUID group = items.get(0).group();
        Map<UUID, ChunkWriteback.Outcome> results = new LinkedHashMap<>();
        try {
            boolean accepted = exits != null && exits.writeRealtimeIfAllowed(conn, () -> {
                if (!group.equals(conn.peerId())) return false;
                results.putAll(writer.finalizeBatch(group, items.stream().map(ChunkReleaseQueue.Item::release).toList()));
                return true;
            });
            if (!accepted) results.clear();
        } catch (RuntimeException failure) {
            // 不推断磁盘提交位置。客户端使用相同 releaseId 重试，由回执判断谁已成功。
            results.clear();
            LOGGER.warn("区块释放批次未能确认，保留原操作号等待重试: 组={} 数量={}", group, items.size(), failure);
        } finally {
            for (var item : items) tracker.finish(item.release().id(), group, registry);
        }
        for (var item : items) {
            var request = item.release();
            switch (results.getOrDefault(request.id(), ChunkWriteback.Outcome.REJECTED)) {
                case RELEASED -> sendReleaseAck(conn, item.message(), true, request.payload().length > 0);
                case CONFLICT -> conn.send(error(item.message(), "release_id_conflict", "释放操作号绑定的内容不一致"));
                case REJECTED -> conn.send(error(item.message(), "release_rejected",
                        "会话、区块授权已失效或最终数据未落盘"));
            }
        }
    }

    /** 过载只拒绝本次尝试。先结算入队前的登记，关闭中的连接即便发不出应答也不能留下计数。 */
    private static void rejectRelease(ControlConnection conn, ChunkReleaseQueue.Item item,
                                      ChunkRegistry registry, ChunkReleaseExecutionTracker tracker) {
        tracker.finish(item.release().id(), item.group(), registry);
        try {
            conn.send(error(item.message(), "release_busy", "区块释放队列已满或已关闭，请重试"));
        } catch (RuntimeException closed) {
            LOGGER.debug("连接已关闭，未能发送区块释放繁忙应答", closed);
        }
    }

    /** 在 IO 线程执行一次释放；在途计数的进入和离开由调用方统一包住。 */
    private static void processRelease(
            ControlConnection conn, ControlMessage msg,
            ChunkRegistry registry, ChunkWriteback writeback,
            ExitTransactionHandlers exits, ChunkKey key,
            UUID groupId, UUID releaseId, byte[] finalData) {
        int payloadBytes = finalData != null ? finalData.length : 0;
        // 大区块 payload 的 SHA-256 同样属于重活，不能在 Netty 事件循环计算。
        String payloadSha256 = Sha256.hex(
                finalData != null ? finalData : ControlMessage.NO_BINARY);
        java.util.concurrent.atomic.AtomicReference<ChunkWriteback.ReleaseResult>
                resultRef = new java.util.concurrent.atomic.AtomicReference<>();
        boolean current;
        try {
            current = exits != null && exits.writeRealtimeIfAllowed(conn, () -> {
                boolean hasFinalData = payloadBytes > 0;
                ChunkWriteback.ReleaseTransaction transaction =
                        new ChunkWriteback.ReleaseTransaction() {
                            @Override
                            public ChunkWriteback.ReleaseResult replay() {
                                ChunkReleaseReceipt receipt =
                                        registry.findReleaseReceipt(
                                                releaseId, key, groupId,
                                                payloadBytes, payloadSha256);
                                return receipt != null
                                        ? new ChunkWriteback.ReleaseResult(
                                        receipt.finalDataWritten(), true)
                                        : null;
                            }

                            @Override
                            public ChunkWriteback.ReleaseResult commit(
                                    boolean finalDataWritten) {
                                if (hasFinalData != finalDataWritten) {
                                    return new ChunkWriteback.ReleaseResult(
                                            finalDataWritten, false);
                                }
                                ChunkReleaseReceipt completed =
                                        registry.completeRelease(
                                                new ChunkReleaseReceipt(
                                                        releaseId, key, groupId,
                                                        payloadBytes,
                                                        payloadSha256,
                                                        finalDataWritten));
                                return completed != null
                                        ? new ChunkWriteback.ReleaseResult(
                                        completed.finalDataWritten(), true)
                                        : new ChunkWriteback.ReleaseResult(
                                        finalDataWritten, false);
                            }
                        };
                ChunkWriteback.ReleaseResult result;
                if (writeback == null) {
                    result = transaction.replay();
                    if (result == null) {
                        if (hasFinalData) {
                            LOGGER.warn("收到最终区块数据但服务端没有写回能力: {} 组={}",
                                    key.asString(), groupId);
                            return false;
                        }
                        result = transaction.commit(false);
                    }
                } else {
                    // 写回实现持有与实时上行相同的区块锁，并在锁内先查询回执。
                    // 首次操作按“最终写回 -> WAL 原子回执+删除 ownership”完成；
                    // ACK 丢失后的重放直接返回回执，不再写 NBT。
                    result = writeback.finalizeAndRelease(
                            key, groupId, finalData, transaction);
                }
                resultRef.set(result);
                if (hasFinalData && (result == null
                        || !result.finalDataWritten())) {
                    LOGGER.warn("最终区块数据写回失败，保留占用并等待重试: {} 组={}",
                            key.asString(), groupId);
                }
                return result != null && result.released();
            });
        } catch (IllegalArgumentException conflict) {
            LOGGER.warn("拒绝冲突的区块释放重试: {} 组={} releaseId={}",
                    key.asString(), groupId, releaseId, conflict);
            conn.send(error(msg, "release_id_conflict", conflict.getMessage()));
            return;
        } catch (RuntimeException failure) {
            LOGGER.warn("区块释放处理异常: {} 组={} releaseId={}",
                    key.asString(), groupId, releaseId, failure);
            conn.send(error(msg, "release_failed", failure.toString()));
            return;
        }
        if (!current) {
            conn.send(error(msg, "release_rejected",
                    "连接已失效、退出已冻结或最终数据未落盘"));
            return;
        }
        ChunkWriteback.ReleaseResult result = resultRef.get();
        if (result == null || !result.released()) {
            LOGGER.warn("区块释放未生效（未占用或占用者不符）: {} 组={}",
                    key.asString(), groupId);
        }
        sendReleaseAck(conn, msg, result != null && result.released(), result != null && result.finalDataWritten());
    }

    private static void sendReleaseAck(ControlConnection conn, ControlMessage msg, boolean released, boolean written) {
        JsonObject out = new JsonObject();
        out.addProperty("released", released);
        out.addProperty("finalDataWritten", written);
        conn.send(msg.reply(MessageType.CHUNK_RELEASE_ACK, out, null));
    }

    /**
     * 正 ACK 已到达客户端后的回执回收。删除动作自身具备幂等性：即使本应答丢失，
     * 客户端重发时服务端在“回执已不存在”状态仍返回 accepted=true。
     */
    private static void handleReleaseConfirmation(
            ControlConnection conn, ControlMessage msg,
            ChunkRegistry registry, ExitTransactionHandlers exits,
            ChunkReleaseExecutionTracker releaseTracker) {
        UUID releaseId = parseUuid(JsonUtil.getString(
                msg.json(), "releaseId", ""));
        UUID groupId = parseUuid(JsonUtil.getString(
                msg.json(), "groupId", ""));
        if (releaseId == null || groupId == null
                || !groupId.equals(conn.peerId())) {
            conn.send(error(msg, "invalid_request",
                    "releaseId/groupId 缺失、非法或与连接身份不符"));
            return;
        }
        ThreadPools.io().execute(() -> {
            java.util.concurrent.atomic.AtomicBoolean accepted =
                    new java.util.concurrent.atomic.AtomicBoolean();
            boolean current;
            try {
                current = exits != null && exits.writeRealtimeIfAllowed(
                        conn, () -> {
                            accepted.set(releaseTracker.confirm(
                                    releaseId, groupId, registry));
                            return accepted.get();
                        });
            } catch (RuntimeException failure) {
                LOGGER.warn("释放回执确认落盘失败: group={} releaseId={}",
                        groupId, releaseId, failure);
                conn.send(error(msg, "receipt_confirm_failed",
                        failure.toString()));
                return;
            }
            JsonObject out = new JsonObject();
            out.addProperty("accepted", current && accepted.get());
            conn.send(msg.reply(
                    MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM, out, null));
        });
    }

    /** 网络输入只描述两个端点，组号完全来自中心的会话与占用表。旧端无此消息，仍走五格申请。 */
    private static void handleLinks(ControlConnection conn, ControlMessage msg, ChunkRegistry registry, GroupTable groups) {
        UUID source = conn.peerId();
        if (source == null || !msg.hasRid() || msg.binary().length != 0) {
            conn.send(error(msg, "invalid_request", "无效的计算依赖请求"));
            return;
        }
        if (!ConnectionIdentity.supportsSimulationLinks(source)) {
            conn.send(error(msg, "links_unavailable", "当前会话没有协商计算依赖"));
            return;
        }
        try {
            var links = SimulationLinks.decode(msg.json());
            if (!links.networks().isEmpty() && !ConnectionIdentity.supportsSimulationNetworks(source)) {
                conn.send(error(msg, "links_unavailable", "当前会话没有协商设备网络复核"));
                return;
            }
            var permission = groups.primaryAuthority(source);
            var result = new LinkedHashMap<UUID, MergeContact>();
            if (!HelloHandler.withCurrentSession(conn, () -> {
                if (!ConnectionIdentity.supportsSimulationLinks(source)
                        || !links.networks().isEmpty() && !ConnectionIdentity.supportsSimulationNetworks(source)) return false;
                // 长期持有的资格只做无锁连接比对和组代次检查，不能在 claimLock 里反向申请登录锁。
                result.putAll(registry.observeDependencies(source, links, () ->
                        conn == HelloHandler.connectionOf(source) && conn.isOpen() && permission.getAsBoolean()));
                return true;
            })) {
                conn.send(error(msg, "stale_session", "观察来源已离线"));
                return;
            }
            JsonObject reply = new JsonObject();
            var contacts = new JsonArray();
            result.forEach((id, contact) -> {
                JsonObject row = contact.toJson();
                row.addProperty("targetGroupId", id.toString());
                contacts.add(row);
            });
            reply.add("contacts", contacts);
            conn.send(msg.reply(MessageType.SIMULATION_LINKS, reply, null));
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            conn.send(error(msg, "links_rejected", "计算依赖格式错误或主端代次已变化"));
        }
    }

    // ------------------------------------------------------------ 区块探测

    /** 只读探测（Phase 4）：纯内存查表，Netty 线程直接应答，无磁盘 IO。 */
    private static void handleProbe(ControlConnection conn, ControlMessage msg, ChunkRegistry registry) {
        ChunkKey key = ChunkKey.fromControlJson(msg.json());
        UUID groupId = parseUuid(JsonUtil.getString(msg.json(), "groupId", ""));
        if (key == null || groupId == null) {
            conn.send(error(msg, "invalid_request", "dimension/x/z/groupId 缺失或非法"));
            return;
        }
        java.util.concurrent.atomic.AtomicReference<ChunkRegistry.ClaimResult> resultRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        if (!HelloHandler.withCurrentSession(conn, () -> {
            resultRef.set(registry.probe(key, groupId));
            return true;
        })) {
            conn.send(error(msg, "stale_session", "连接已被新会话替换"));
            return;
        }
        ChunkRegistry.ClaimResult result = resultRef.get();
        JsonObject out = new JsonObject();
        out.addProperty("blocked", !result.granted());
        if (!result.granted()) {
            out.addProperty("blockingChunk", result.blockingChunk().asString());
            out.addProperty("blockingGroup", result.blockingGroup().toString());
        }
        conn.send(msg.reply(MessageType.CHUNK_PROBE_RESPONSE, out, null));
    }

    // ------------------------------------------------------------ 玩家位置

    private static void handlePosUpdate(ControlConnection conn, ControlMessage msg,
                                        PlayerTable players, GroupTable groups) {
        UUID reportedUuid = parseUuid(JsonUtil.getString(msg.json(), "uuid", ""));
        if (reportedUuid == null) {
            return; // 无应答消息：非法数据静默丢弃并记日志即可
        }
        String playerName = JsonUtil.getString(msg.json(), "name", "");
        // 身份自洽校验 + **归一到组成员 ID**（复查 G-06 与 2026-10-16 复查）：
        // 只接受"本连接所在组成员"的坐标 —— 玩家表落库后这些坐标会直接成为跨组
        // /tp 的落点；而集成服里的副客户端实体 UUID 是原版**离线派生值**，与档案
        // UUID 不同，若直接按上报 UUID 落行会一人两行（/list 重复计数、/tp 随机落到
        // 0,0,0 的幽灵行）。归一到成员 ID 后，一人一行、位置落在正确的行上。
        String dimension = JsonUtil.getString(msg.json(), "dimension", "");
        double x = JsonUtil.getDouble(msg.json(), "x", Double.NaN);
        double y = JsonUtil.getDouble(msg.json(), "y", Double.NaN);
        double z = JsonUtil.getDouble(msg.json(), "z", Double.NaN);
        // 只有 HELLO 能建立玩家行或修改名字。断连、合并时迟到的位置帧允许丢弃。
        if (!HelloHandler.withCurrentSession(conn, () -> ConnectionIdentity.reportPosition(
                groups, players, conn.peerId(), reportedUuid, playerName, dimension, x, y, z))) {
            LOGGER.debug("忽略失效组的位置上报: 连接 {} 玩家 {}", conn.peerId(), reportedUuid);
        }
    }

    // ------------------------------------------------------------ 工具

    /** 防御性 UUID 解析：null / 格式非法返回 null 而非抛异常。 */
    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 构造保留 _rid 的 ERROR 应答（json: code, message）。 */
    private static ControlMessage error(ControlMessage request, String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("code", code);
        out.addProperty("message", message);
        return request.reply(MessageType.ERROR, out, null);
    }
}
