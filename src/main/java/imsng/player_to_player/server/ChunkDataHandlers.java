package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.ExitPayloadProtocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.ChunkReleaseReceipt;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.registry.ChunkWriteback;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.ChunkStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * 区块数据面处理器（服务端，Phase 2；DESIGN.md 路线图"区块数据上行与 MCA 单区块写回"）。
 * <p>
 * 规范出处：服务端"需要实时计算区块的更改更新本地区块文件（……服务端应该具有在
 * mca 文件中修改区块的能力）"、"若该区块在服务端有数据……则由服务端发送给主客户端加载"。
 * <ul>
 *   <li>{@link MessageType#CHUNK_DATA_REQUEST}（json: dimension, x, z）→
 *       {@link MessageType#CHUNK_DATA}（json: exists；binary: 压缩区块 NBT）——
 *       仅占用组可请求（申请授予后才有数据可拿，防任意区块窥探）；</li>
 *   <li>{@link MessageType#CHUNK_DATA_UPLOAD}（json: dimension, x, z；binary:
 *       压缩区块 NBT）：主客户端集成服务端存盘时的实时上行，写回 MCA；</li>
 *   <li>{@link ChunkWriteback}（CHUNK_RELEASE 携带的最终数据）：写回 + 阻塞刷盘，
 *       保证释放后其他组的 hasServerData 探测立刻可见。</li>
 * </ul>
 *
 * <h2>MCA 单区块写回的实现选择</h2>
 * 不自实现 MCA 格式（规范提示"可参考 MCA Selector"），而是直接走服务端自身的
 * {@link ChunkStorage#write}（{@code level.getChunkSource().chunkMap}）——
 * 它经由 IOWorker 在 region 文件内做单区块定位写入，正是 MCA Selector 同款能力，
 * 且与服务端自己的 region 文件句柄共用一套存储栈，天然避免双写句柄冲突；
 * IOWorker 邮箱线程安全，可从任意线程提交。
 * <p>
 * 配套的 {@code mixin.ChunkMapMixin} 已取消物理服务端<b>自身</b>的区块存盘
 * （suspendWorldTick 门控）：服务端内存中登录期加载的陈旧区块永远不会写盘，
 * MCA 的唯一写入来源就是本类 —— 上行数据不会被陈旧内存态覆盖。
 *
 * <h2>校验（入站不可信）</h2>
 * 占用组核对（注册表）、NBT 解压上限、xPos/zPos 与请求一致、DataVersion 不高于
 * 本服版本（防未来版本数据写入旧存档），任一不符即拒绝。
 * <p>
 * 线程模型：handler 在 Netty 事件循环上，解压/校验/磁盘 IO 一律转 {@link ThreadPools#io()}。
 */
public final class ChunkDataHandlers implements ChunkWriteback.Batched {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/chunk-data");

    /** 单区块 NBT 解压后大小上限（防解压炸弹；正常区块远小于此）。 */
    private static final long MAX_CHUNK_NBT_BYTES = 64L * 1024 * 1024;

    /** 压缩后大小上限：不超过协议帧长减去帧头/JSON 余量。 */
    private static final int MAX_COMPRESSED_BYTES = Protocol.MAX_FRAME_BYTES - 64 * 1024;

    private final MinecraftServer server;
    private final ChunkRegistry registry;
    private final ChunkWriteCoordinator writes = new ChunkWriteCoordinator();
    private final java.util.Set<ChunkKey> tickWrites = new java.util.HashSet<>();
    private final java.util.Set<UUID> tickPlayers = new java.util.HashSet<>();
    private final Object tickDrain = new Object();
    private boolean tickScheduled;
    private final ChunkUploadQueue uploadQueue = new ChunkUploadQueue(ThreadPools.io());
    /** 批次 WAL append 与 ownership release 的线性化锁。 */
    private final Object durableBatchLock = new Object();
    /** 运行期批次的耐久索引；为空时保留无 WAL 的单区块写回行为。 */
    private final DurableChunkJournal durableJournal;
    private volatile ExitTransactionHandlers exits;

    private ChunkDataHandlers(MinecraftServer server, ChunkRegistry registry,
                              DurableChunkJournal durableJournal) {
        this.server = server;
        this.registry = registry;
        this.durableJournal = durableJournal;
    }

    /**
     * 注册区块数据面处理器。
     *
     * @return 供 CHUNK_RELEASE 处理链使用的最终数据写回接口
     */
    public static ChunkDataHandlers register(HandlerRegistry reg, MinecraftServer server,
                                             ChunkRegistry registry) {
        return register(reg, server, registry, null);
    }

    /** 注册带 WAL 的 v5 批次处理器。 */
    public static ChunkDataHandlers register(HandlerRegistry reg, MinecraftServer server,
                                             ChunkRegistry registry,
                                             DurableChunkJournal durableJournal) {
        ChunkDataHandlers handlers = new ChunkDataHandlers(server, registry, durableJournal);
        reg.on(MessageType.CHUNK_DATA_REQUEST, handlers::handleDataRequest);
        reg.on(MessageType.CHUNK_DATA_UPLOAD, handlers::handleUpload);
        reg.on(MessageType.CHUNK_DATA_BATCH, handlers::handleBatch);
        return handlers;
    }

    void setExitTransactions(ExitTransactionHandlers exits) {
        this.exits = exits;
    }

    /**
     * 旧主批次从 owner 校验到写入世界 WAL 期间不能切换归属。与单块最终释放一样，
     * 必须先进入写回临界区，再取得注册表锁，避免迟到的旧主数据覆盖新主的存档。
     */
    <T> T withWriteBarrier(java.util.function.Supplier<T> action) {
        synchronized (durableBatchLock) {
            return action.get();
        }
    }

    /** 服务端重启后把 WAL 索引中的领先快照重新排入 MCA 物化队列。 */
    void materializeRecovered() {
        if (durableJournal == null) {
            return;
        }
        // 索引包含冷数据。单线程逐列投递，定期排空原版 IOWorker，避免启动时一次性
        // 构造所有 ChunkDelta，或把整个世界积压到异步存储队列里。
        ThreadPools.io().execute(() -> {
            try {
                int[] count = {0};
                durableJournal.forEachLatest(entry -> {
                    materializeOne(entry.key(), entry.payload());
                    if (++count[0] % 512 == 0) flushAll();
                });
            } catch (RuntimeException failure) {
                LOGGER.error("恢复区块后台写入失败，保留日志权威读取", failure);
            }
        });
    }

    /** 退出 COMMIT 已写入 WAL 后的非阻塞 MCA 物化入口。 */
    void materializeDurable(ChunkKey key, byte[] gzipNbt) {
        scheduleMaterialization(key, gzipNbt);
    }

    /** 退出复合提交只向 IO 池排一个任务，任务内顺序物化整批区块。 */
    void materializeDurableBatch(List<ChunkDelta> deltas) {
        scheduleBatchMaterialization(deltas);
    }

    // ------------------------------------------------------------ 数据下发

    /** 中心接管与组端下发共用同一读取顺序，WAL 领先于异步写入的三种 MCA 文件。 */
    java.util.concurrent.CompletableFuture<Optional<CompoundTag>> readAuthoritative(
            ServerLevel level, ChunkKey key, ChunkPos pos) {
        return readJournal(key).thenCompose(entry -> readTerrain(level, pos, entry))
                .thenCompose(tag -> ChunkState.readColumns(level, pos, tag));
    }

    /** 目录命中可能触发封存段的位置读取，禁止占用 Netty 或 Minecraft 主线程。 */
    private java.util.concurrent.CompletableFuture<Optional<DurableChunkJournal.Entry>> readJournal(ChunkKey key) {
        return durableJournal == null ? java.util.concurrent.CompletableFuture.completedFuture(Optional.empty())
                : java.util.concurrent.CompletableFuture.supplyAsync(() -> durableJournal.latest(key), ThreadPools.io());
    }

    private java.util.concurrent.CompletableFuture<Optional<CompoundTag>> readTerrain(
            ServerLevel level, ChunkPos pos, Optional<DurableChunkJournal.Entry> durable) {
        // 旧 WAL 与原版 MCA 均无附属列。补读只使用中心维度的原版 I/O 队列，不触发区块生成。
        return durable.isEmpty()
                ? level.getChunkSource().chunkMap.read(pos)
                : java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return Optional.of(NbtIo.readCompressed(
                                new ByteArrayInputStream(durable.get().payload()),
                                NbtAccounter.create(MAX_CHUNK_NBT_BYTES)));
                    } catch (IOException failure) {
                        throw new java.util.concurrent.CompletionException(failure);
                    }
                }, ThreadPools.io());
    }

    /** CHUNK_DATA_REQUEST → CHUNK_DATA（占用组专属；读经 IOWorker，压缩在 io 池）。 */
    private void handleDataRequest(ControlConnection conn, ControlMessage msg) {
        ChunkKey key = parseKey(msg.json());
        UUID peer = conn.peerId();
        if (key == null || peer == null) {
            conn.send(error(msg, "invalid_request", "dimension/x/z 缺失或非法"));
            return;
        }
        // 只有占用组可请求区块数据：申请授予（CHUNK_CLAIM_RESPONSE granted）在先
        UUID owner = registry.ownerOf(key);
        if (owner == null || !owner.equals(peer)) {
            conn.send(error(msg, "not_owner", "该区块未被你的组占用: " + key.asString()));
            return;
        }
        // WAL 是 MCA 的领先视图。优先返回它可见的数据，避免后台物化尚未完成时
        // 新接管客户端拿到旧的 region 内容。
        ServerLevel level = resolveLevel(key.dimension());
        if (level == null) {
            conn.send(error(msg, "unknown_dimension", "维度不存在: " + key.dimension()));
            return;
        }
        ChunkPos pos = new ChunkPos(key.x(), key.z());
        var authority = registry.claimAuthority(key, peer);
        var storage = readJournal(key);
        var terrain = storage.thenCompose(entry -> readTerrain(level, pos, entry));
        terrain.thenCompose(tag -> ChunkState.readColumns(level, pos, tag))
                .whenCompleteAsync((opt, err) -> {
                    try {
                        if (err != null) {
                            LOGGER.warn("区块读取失败: {}", key.asString(), err);
                            conn.send(error(msg, "read_failed", String.valueOf(err)));
                            return;
                        }
                        if (!authority.getAsBoolean()) {
                            conn.send(error(msg, "not_owner", "区块读取期间授权发生变化"));
                            return;
                        }
                        var durable = storage.getNow(Optional.empty());
                        JsonObject out = new JsonObject();
                        out.addProperty("dimension", key.dimension());
                        out.addProperty("x", key.x());
                        out.addProperty("z", key.z());
                        if (opt.isEmpty()) {
                            // 1.20.4 的 RegionFile 也可能把异常槽位返回成空。原版读空后
                            // 再查一次 WAL 和位置表，避免把损坏或并发写入误判为从未生成。
                            if (registry.hasServerData(key)) {
                                conn.send(error(msg, "read_failed", "存储仍有记录或不可读，禁止重新生成"));
                                return;
                            }
                            out.addProperty("exists", false);
                            conn.send(msg.reply(MessageType.CHUNK_DATA, out, null));
                            return;
                        }
                        if (durable.isPresent() && terrain.getNow(Optional.empty()).orElse(null) == opt.get()) {
                            // 只有补读旧附属列时才创建一份新的地形对象。新 WAL 的压缩字节可直接发送。
                            out.addProperty("exists", true);
                            conn.send(replyFromJournal(msg, out, durable.get(), opt.get()));
                            return;
                        }
                        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
                        NbtIo.writeCompressed(opt.get(), bos);
                        out.addProperty("exists", true);
                        conn.send(msg.reply(MessageType.CHUNK_DATA, out, bos.toByteArray()));
                        LOGGER.debug("区块数据下发: {} → {} ({} 字节压缩)",
                                key.asString(), peer, bos.size());
                    } catch (Exception e) {
                        LOGGER.warn("区块数据下发失败: {}", key.asString(), e);
                        conn.send(error(msg, "serialize_failed", e.toString()));
                    }
                }, ThreadPools.io());
    }

    /** 请求方不能用缓存跳过归属和存档校验。只有完整权威列命中时才省略二进制部分。 */
    static ControlMessage replyFromJournal(ControlMessage request, JsonObject response,
                                           DurableChunkJournal.Entry entry, CompoundTag decoded) {
        if (entry.sha256().equals(JsonUtil.getString(request.json(), "cachedSha256", ""))) {
            response.addProperty("reuseSha256", entry.sha256());
            return request.reply(MessageType.CHUNK_DATA, response, null);
        }
        // 只有收到本次副本的额外提议才计算无时钟摘要。decoded 必须来自同一条完整 WAL 记录，
        // 补读过旧版附属列或读取 MCA 的场景不走这里。两个修正值始终取自中心。
        String base = JsonUtil.getString(request.json(), "cachedClockBaseSha256", "");
        if (base.length() == 64 && base.equals(imsng.player_to_player.group.CheckpointNbt.replicaBase(entry.key(), decoded))) {
            response.addProperty("reuseClockBaseSha256", base);
            response.addProperty("lastUpdate", decoded.getLong("LastUpdate"));
            response.addProperty("inhabitedTime", decoded.getLong("InhabitedTime"));
            response.addProperty("payloadBytes", entry.payloadLength());
            return request.reply(MessageType.CHUNK_DATA, response, null);
        }
        return request.reply(MessageType.CHUNK_DATA, response, entry.payload());
    }

    // ------------------------------------------------------------ 数据上行

    /** CHUNK_DATA_UPLOAD：实时上行；完成校验并提交 IOWorker 后返回 written 确认。 */
    private void handleUpload(ControlConnection conn, ControlMessage msg) {
        ChunkKey key = parseKey(msg.json());
        UUID peer = conn.peerId();
        UUID uploadId = parseUploadId(msg.json());
        if (key == null || peer == null || uploadId == null) {
            conn.send(error(msg, "invalid_request", "dimension/x/z 缺失或非法"));
            return;
        }
        byte[] gzipNbt = msg.binary();
        Predicate<ChunkKey> authority = registry.uploadAuthority(peer);
        if (!uploadQueue.submit(conn, () -> {
            ExitTransactionHandlers currentExits = exits;
            boolean written = currentExits != null
                    && currentExits.writeRealtimeIfAllowed(conn,
                    () -> durableJournal != null
                            ? appendLegacySingle(peer, key, gzipNbt, uploadId, authority)
                            : authority.test(key) && validateAndWrite(key, peer, gzipNbt, true, false));
            if (!written) {
                conn.send(error(msg, "upload_rejected", "区块上行被拒: " + key.asString()));
                return;
            }
            JsonObject out = new JsonObject();
            out.addProperty("written", true);
            conn.send(msg.reply(MessageType.CHUNK_DATA_UPLOAD, out, null));
        })) conn.send(error(msg, "upload_busy", "前序区块写回尚未完成，请重试"));
    }

    /** v5 单区块快速路径同样进入 WAL，避免每次实时上行都 flush MCA。 */
    private boolean appendLegacySingle(UUID peer, ChunkKey key, byte[] gzipNbt,
                                       UUID uploadId, Predicate<ChunkKey> authority) {
        synchronized (durableBatchLock) {
            try {
                if (!authority.test(key)) {
                    return false;
                }
                return appendDurableSingle(
                        peer, key, gzipNbt, MAX_COMPRESSED_BYTES, uploadId);
            } catch (Exception e) {
                LOGGER.warn("单区块实时上行写入 WAL 失败: {}", key.asString(), e);
                return false;
            }
        }
    }

    /** 调用方必须持有 durableBatchLock；ownership 校验与 WAL append 不可被释放穿插。 */
    private boolean appendDurableSingle(UUID peer, ChunkKey key, byte[] gzipNbt,
                                        int maxCompressedBytes)
            throws IOException {
        // 释放和旧退出恢复没有网络请求 ID；每次被授权执行都必须是新的顺序事件，
        // 不能按内容寻址，否则 A→B→A 会把第三次 A 错判为第一次 A 的重放。
        return appendDurableSingle(peer, key, gzipNbt, maxCompressedBytes,
                UUID.randomUUID());
    }

    private boolean appendDurableSingle(UUID peer, ChunkKey key, byte[] gzipNbt,
                                        int maxCompressedBytes, UUID eventId)
            throws IOException {
        UUID owner = registry.ownerOf(key);
        if (eventId == null || owner == null || !owner.equals(peer)
                || decodeValidatedChunk(key, gzipNbt, maxCompressedBytes) == null) {
            return false;
        }
        ChunkDeltaBatch batch = new ChunkDeltaBatch(eventId, 0, 0,
                List.of(ChunkDelta.of(key, 0, gzipNbt)));
        durableJournal.append(peer, batch);
        scheduleMaterialization(key, gzipNbt);
        return true;
    }

    /**
     * v5 客户端提供稳定 uploadId；缺失字段的兼容请求按一次独立接收事件处理。
     * 非法 UUID 必须拒绝，避免攻击者把不同载荷强行绑定到不可预测身份。
     */
    private static UUID parseUploadId(JsonObject json) {
        String value = JsonUtil.getString(json, "uploadId", "");
        if (value.isBlank()) {
            return UUID.randomUUID();
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * CHUNK_DATA_BATCH：完整校验后一次追加 WAL。MCA 写回只进入后台队列，不阻塞 ACK；
     * 因而 RTT 与区块数量无关，退出时只需等待最后一个批次的 durable ACK。
     */
    private void handleBatch(ControlConnection conn, ControlMessage msg) {
        UUID peer = conn.peerId();
        Predicate<ChunkKey> authority = registry.uploadAuthority(peer);
        if (!uploadQueue.submit(conn, () -> {
            JsonObject out = new JsonObject();
            boolean accepted = false;
            try {
                ChunkDeltaBatch batch = ChunkDeltaBatch.decode(msg.binary());
                if (peer == null || batch.deltas().isEmpty()
                        || msg.binary().length >= Protocol.MAX_FRAME_BYTES) {
                    throw new IllegalArgumentException("批次身份或帧长度非法");
                }
                String jsonBatchId = JsonUtil.getString(msg.json(), "batchId", "");
                int jsonSequence = JsonUtil.getInt(msg.json(), "sequence", -1);
                String jsonSha256 = JsonUtil.getString(msg.json(), "sha256", "");
                if (!batch.batchId().toString().equals(jsonBatchId)
                        || batch.sequence() != jsonSequence
                        || !imsng.player_to_player.util.Sha256.hex(msg.binary())
                        .equals(jsonSha256)) {
                    throw new IllegalArgumentException("批次 JSON 与二进制身份不一致");
                }
                ExitTransactionHandlers currentExits = exits;
                java.util.concurrent.atomic.AtomicReference<DurableChunkJournal.AppendResult>
                        resultRef = new java.util.concurrent.atomic.AtomicReference<>();
                java.util.function.BooleanSupplier operation = () -> {
                    resultRef.set(appendValidatedBatch(peer, batch, authority));
                    return true;
                };
                accepted = currentExits == null
                        ? operation.getAsBoolean()
                        : currentExits.writeRealtimeIfAllowed(conn, operation);
                if (!accepted) {
                    throw new IllegalStateException("批次上行被 ownership/退出保护拒绝");
                }
                DurableChunkJournal.AppendResult result = resultRef.get();
                out.addProperty("accepted", true);
                out.addProperty("written", true);
                out.addProperty("durableEpoch",
                        result != null ? result.durableEpoch() : 0L);
                out.addProperty("duplicate", result != null && result.duplicate());
                conn.send(msg.reply(MessageType.CHUNK_DATA_BATCH, out, null));
            } catch (Exception e) {
                LOGGER.warn("区块增量批次处理失败", e);
                out.addProperty("accepted", false);
                out.addProperty("written", false);
                conn.send(msg.reply(MessageType.CHUNK_DATA_BATCH, out, null));
            }
        })) conn.send(error(msg, "upload_busy", "前序区块写回尚未完成，请重试"));
    }

    private DurableChunkJournal.AppendResult appendValidatedBatch(UUID peer,
                                                                    ChunkDeltaBatch batch,
                                                                    Predicate<ChunkKey> authority) {
        synchronized (durableBatchLock) {
            for (ChunkDelta delta : batch.deltas()) {
                ChunkKey key = delta.key();
                if (!authority.test(key)) {
                    throw new IllegalStateException("批次区块 ownership 校验失败");
                }
                try {
                    if (decodeValidatedChunk(key, delta.payload(), MAX_COMPRESSED_BYTES) == null) {
                        throw new IllegalStateException("批次区块 NBT 校验失败");
                    }
                } catch (IOException e) {
                    throw new IllegalStateException("批次区块 NBT 解码失败", e);
                }
            }
            if (durableJournal == null) {
                // 没有 WAL 的兼容测试/旧部署：仍保证一个请求内完成全部写回。
                for (ChunkDelta delta : batch.deltas()) {
                    if (!validateAndWrite(delta.key(), peer, delta.payload(), false, false)) {
                        throw new IllegalStateException("兼容批次区块写回失败");
                    }
                }
                return null;
            }
            DurableChunkJournal.AppendResult result = durableJournal.append(peer, batch);
            scheduleBatchMaterialization(batch.deltas());
            return result;
        }
    }

    /** 后台物化单区块，失败可由启动恢复扫描再次补做，不影响已返回的 durable ACK。 */
    private void scheduleMaterialization(ChunkKey key, byte[] gzipNbt) {
        scheduleBatchMaterialization(List.of(ChunkDelta.of(key, 0, gzipNbt)));
    }

    /** 每个网络/WAL 批次只提交一个后台任务，避免无界 cached pool 瞬间扩张。 */
    private void scheduleBatchMaterialization(List<ChunkDelta> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return;
        }
        List<ChunkDelta> immutable = List.copyOf(deltas);
        ThreadPools.io().execute(() -> {
            for (ChunkDelta delta : immutable) {
                materializeOne(delta.key(), delta.payload());
            }
        });
    }

    private void materializeOne(ChunkKey key, byte[] gzipNbt) {
        writes.withLock(key, () -> {
            try {
                if (durableJournal != null) {
                    String expected = imsng.player_to_player.util.Sha256.hex(gzipNbt);
                    boolean stillLatest = durableJournal.latest(key)
                            .map(entry -> expected.equals(entry.sha256()))
                            .orElse(false);
                    if (!stillLatest) {
                        return true; // 已有更新 epoch，旧物化任务直接丢弃
                    }
                }
                CompoundTag tag = decodeValidatedChunk(key, gzipNbt, MAX_COMPRESSED_BYTES);
                if (tag == null) {
                    return false;
                }
                ServerLevel level = resolveLevel(key.dimension());
                if (level == null) {
                    return false;
                }
                ChunkPos pos = new ChunkPos(key.x(), key.z());
                ChunkState.writeColumns(level, pos, tag);
                level.getChunkSource().chunkMap.write(pos, tag);
                return true;
            } catch (Exception e) {
                LOGGER.warn("区块耐久批次异步物化失败，将由后续恢复重试: {}",
                        key.asString(), e);
                return false;
            }
        });
    }

    /**
     * CHUNK_RELEASE 携带的最终数据写回（{@link ChunkWriteback} 实现）：
     * v5 先把最终快照同步 force 到世界 WAL，再与 ownership 回执线性化提交；MCA 只作
     * 后台物化视图，不进入释放 ACK 的关键路径。无 WAL 的兼容路径仍同步刷 IOWorker。
     * 调用方（RegistryHandlers）已在 io 池上，WAL 与兼容磁盘等待都不会阻塞 Netty。
     */
    @Override
    public ChunkWriteback.ReleaseResult finalizeAndRelease(
            ChunkKey key, UUID uploader, byte[] gzipNbt,
            ChunkWriteback.ReleaseTransaction transaction) {
        boolean hasFinalData = gzipNbt != null && gzipNbt.length > 0;
        if (durableJournal == null) {
            return writes.finalizeAndRelease(
                    key,
                    hasFinalData,
                    hasFinalData
                            ? () -> validateAndWriteLocked(
                            key, uploader, gzipNbt, true, false,
                            MAX_COMPRESSED_BYTES)
                            : null,
                    transaction);
        }

        // 锁序固定为“区块锁 -> 批次 WAL 锁 -> registry claimLock”。运行期批次只取
        // 批次锁，因此最终 WAL 记录与 ownership 删除之间不再存在可插入窗口。
        return writes.withLock(key, () -> {
            synchronized (durableBatchLock) {
                return writes.finalizeAndReleaseWithinChunkLock(
                        hasFinalData,
                        hasFinalData
                                ? () -> appendReleaseFinal(
                                key, uploader, gzipNbt)
                                : null,
                        transaction);
            }
        });
    }

    /** 调用方同时持有区块锁与 durableBatchLock。 */
    private boolean appendReleaseFinal(ChunkKey key, UUID uploader,
                                       byte[] gzipNbt) {
        try {
            return appendDurableSingle(
                    uploader, key, gzipNbt, MAX_COMPRESSED_BYTES);
        } catch (IOException e) {
            LOGGER.warn("区块释放最终数据写入 WAL 失败: {}",
                    key.asString(), e);
            return false;
        }
    }

    /** RegistryHandlers 只为持有权威 WAL 的中心开启合批。兼容实例依旧逐列同步写回。 */
    ChunkWriteback releaseWriteback() {
        return durableJournal == null ? this::finalizeAndRelease : this;
    }

    /**
     * 同一会话已通过退出保护检查。入站时冻结的是每列那一次授权，不能在这里重新捕获。
     * 摘要在 IO 线程上生成，不在 Netty 线程或跨组的写屏障内处理大块数据。
     */
    @Override
    public Map<UUID, Outcome> finalizeBatch(UUID uploader, List<Release> requests) {
        if (durableJournal == null) throw new IllegalStateException("批量释放需要世界日志");
        if (requests.isEmpty() || requests.size() > MAX_ITEMS) throw new IllegalArgumentException("释放批次大小越界");
        Map<UUID, ChunkReleaseReceipt> expected = new LinkedHashMap<>();
        var keys = new LinkedHashSet<ChunkKey>();
        long total = 0;
        for (var request : requests) {
            var payload = request.payload();
            total += payload.length;
            if (total > Protocol.MAX_FRAME_BYTES || !keys.add(request.key()) || expected.containsKey(request.id())) {
                throw new IllegalArgumentException("释放批次过大或坐标、操作号重复");
            }
            expected.put(request.id(), new ChunkReleaseReceipt(request.id(), request.key(), uploader,
                    payload.length, Sha256.hex(payload), payload.length > 0));
        }
        return writes.withLocks(List.copyOf(keys), () -> withWriteBarrier(
                () -> commitReleases(uploader, requests, expected)));
    }

    /**
     * 持有所有相关的列锁和写屏障，顺序与单列路径一致。先查原回执，再筛除错误项。
     * 只有真实的新写入会进入本轮世界日志。刷盘失败不得摘除占用或给任何新操作发正回执。
     */
    private Map<UUID, Outcome> commitReleases(UUID group, List<Release> requests,
                                              Map<UUID, ChunkReleaseReceipt> expected) {
        Map<UUID, Outcome> results = new LinkedHashMap<>();
        List<ChunkDelta> dirty = new ArrayList<>();
        List<ChunkReleaseReceipt> fresh = new ArrayList<>();
        for (var request : requests) {
            UUID id = request.id();
            ChunkKey key = request.key();
            var receipt = expected.get(id);
            try {
                if (registry.findReleaseReceipt(id, key, group, receipt.payloadBytes(), receipt.payloadSha256()) != null) {
                    results.put(id, Outcome.RELEASED);
                    continue;
                }
            } catch (IllegalArgumentException conflict) {
                results.put(id, Outcome.CONFLICT);
                continue;
            }
            results.put(id, Outcome.REJECTED);
            if (!request.authority().getAsBoolean() || !group.equals(registry.ownerOf(key))) continue;
            if (receipt.finalDataWritten()) {
                // 维度长度限制属于批次编码，须逐列预检，不能让一项拖累其他已验证的快照。
                if (!key.hasEncodableDimension()) continue;
                try {
                    if (decodeValidatedChunk(key, request.payload(), MAX_COMPRESSED_BYTES) == null) continue;
                    dirty.add(new ChunkDelta(key, 0, request.payload(), receipt.payloadSha256()));
                } catch (IOException | RuntimeException invalid) {
                    // 一个损坏的 NBT 只能阻止自己的释放，不能拖住整片岛的其他有效坐标。
                    LOGGER.warn("拒绝无效的区块释放快照: {} 原因={}", key.asString(), invalid.toString());
                    continue;
                }
            }
            fresh.add(receipt);
        }
        if (!dirty.isEmpty()) {
            // 每次获准的新写入生成独立事件号。操作号由注册表回执去重，避免按内容误合并 A→B→A。
            durableJournal.append(group, new ChunkDeltaBatch(UUID.randomUUID(), 0, 0, dirty));
            scheduleBatchMaterialization(dirty);
        }
        for (UUID id : registry.completeReleases(fresh)) results.put(id, Outcome.RELEASED);
        return results;
    }

    /**
     * 退出事务区块写入。v5 新事务只会传实际 written 数据；preserveExisting 分支
     * 仅供升级前已经 committed 的 data/marker 暂存恢复。两种情况都要求事务组仍持有区块。
     */
    boolean writeExit(UUID groupId, ChunkKey key, byte[] gzipNbt,
                      boolean preserveExisting) {
        return writes.withLock(key, () -> {
            UUID owner = registry.ownerOf(key);
            if (owner == null || !owner.equals(groupId)) {
                LOGGER.warn("拒绝退出区块写入（所有权不符）: {} 事务组={} 占用组={}",
                        key.asString(), groupId, owner);
                return false;
            }
            if (preserveExisting) {
                return existingChunkIsReadable(key);
            }
            if (durableJournal != null) {
                synchronized (durableBatchLock) {
                    try {
                        return appendDurableSingle(groupId, key, gzipNbt,
                                ExitPayloadProtocol.MAX_ASSEMBLED_BYTES);
                    } catch (IOException e) {
                        LOGGER.warn("旧退出事务区块写入 WAL 失败: {}", key.asString(), e);
                        return false;
                    }
                }
            }
            return validateAndWriteLocked(key, groupId, gzipNbt, false, true,
                    ExitPayloadProtocol.MAX_ASSEMBLED_BYTES);
        });
    }

    /** pending 暂存前只做所有权与 NBT 校验，不修改正式 region；preserve 仅兼容旧恢复。 */
    boolean validateExit(UUID groupId, ChunkKey key, byte[] gzipNbt,
                         boolean preserveExisting) {
        return writes.withLock(key, () -> {
            UUID owner = registry.ownerOf(key);
            if (owner == null || !owner.equals(groupId)) {
                return false;
            }
            if (preserveExisting) {
                return existingChunkIsReadable(key);
            }
            try {
                return decodeValidatedChunk(key, gzipNbt,
                        ExitPayloadProtocol.MAX_ASSEMBLED_BYTES) != null;
            } catch (Exception e) {
                LOGGER.warn("退出区块暂存校验失败: {}", key.asString(), e);
                return false;
            }
        });
    }

    boolean canDeferProfiles() { return server != null && durableJournal != null; }

    /** 网络确认以 WAL 为准。两秒内反复更新同一列只保留坐标，落盘时再读当前最新值。 */
    void materializeTick(imsng.player_to_player.group.TickFrame frame) {
        if (server == null || durableJournal == null) return;
        synchronized (tickWrites) {
            tickPlayers.addAll(frame.playerIds());
            for (var column : frame.columns()) tickWrites.add(column.key());
            if (tickScheduled) return;
            tickScheduled = true;
            ThreadPools.scheduler().schedule(() -> ThreadPools.io().execute(() -> {
                synchronized (tickWrites) { tickScheduled = false; }
                drainTickWrites();
            }), 2, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    void drainTickWrites() {
        synchronized (tickDrain) {
            java.util.List<ChunkKey> pending;
            java.util.List<UUID> profiles;
            synchronized (tickWrites) {
                if (tickWrites.isEmpty() && tickPlayers.isEmpty()) return;
                pending = java.util.List.copyOf(tickWrites);
                profiles = java.util.List.copyOf(tickPlayers);
                tickWrites.clear();
                tickPlayers.clear();
            }
            if (!profiles.isEmpty()) {
                var directory = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR);
                for (var player : profiles) {
                    if (!PlayerDataFileStore.refreshProgress(directory, player)) {
                        synchronized (tickWrites) { tickPlayers.add(player); }
                    }
                }
            }
            for (var key : pending) {
                try {
                    durableJournal.latest(key).ifPresent(entry -> materializeOne(key, entry.payload()));
                } catch (RuntimeException error) {
                    LOGGER.warn("本轮物化尚未完成，重启时将从时间帧重建该列 {}", key, error);
                }
            }
        }
    }

    /** 刷新全部维度的 I/O worker；退出提交确认前调用。 */
    void flushAll() {
        drainTickWrites();
        for (ServerLevel level : server.getAllLevels()) {
            level.getChunkSource().chunkMap.flushWorker();
            ChunkState.flush(level);
        }
    }

    /**
     * 校验并写回单区块（io 线程）。
     *
     * @param flush 是否阻塞至 IOWorker 落盘（释放路径 true，实时上行 false）
     */
    private boolean validateAndWrite(ChunkKey key, UUID uploader, byte[] gzipNbt,
                                     boolean flush, boolean allowExitFrozen) {
        return writes.withLock(key, () -> validateAndWriteLocked(
                    key, uploader, gzipNbt, flush, allowExitFrozen,
                    MAX_COMPRESSED_BYTES));
    }

    private boolean validateAndWriteLocked(ChunkKey key, UUID uploader, byte[] gzipNbt,
                                           boolean flush, boolean allowExitFrozen,
                                           int maxCompressedBytes) {
        try {
            // ---- 权威校验：上传方必须是注册表登记的占用组 ----
            // （Phase 1/2 约定 groupId == 主客户端 clientId，故直接与 peerId 比对）
            UUID owner = registry.ownerOf(key);
            if (owner == null || !owner.equals(uploader)) {
                LOGGER.warn("拒绝区块上行（非占用组）: {} 上传方={} 占用组={}",
                        key.asString(), uploader, owner);
                return false;
            }
            if (!allowExitFrozen && registry.isExitFrozen(uploader)) {
                LOGGER.info("拒绝退出冻结后的迟到区块上行: {} 组={}",
                        key.asString(), uploader);
                return false;
            }
            CompoundTag tag = decodeValidatedChunk(
                    key, gzipNbt, maxCompressedBytes);
            if (tag == null) {
                return false;
            }
            ServerLevel level = resolveLevel(key.dimension());
            if (level == null) {
                LOGGER.warn("拒绝区块上行（维度不存在）: {}", key.dimension());
                return false;
            }
            // ---- 写回：服务端自身存储栈的单区块写入（IOWorker 线程安全）----
            ChunkStorage storage = level.getChunkSource().chunkMap;
            ChunkPos pos = new ChunkPos(key.x(), key.z());
            ChunkState.writeColumns(level, pos, tag);
            storage.write(pos, tag);
            if (flush) {
                ChunkState.flush(level);
                storage.flushWorker(); // 阻塞至落盘（io 线程上允许）
            }
            LOGGER.debug("区块写回完成: {} ({} 字节压缩, flush={})",
                    key.asString(), gzipNbt.length, flush);
            return true;
        } catch (IOException e) {
            LOGGER.warn("区块上行数据解析失败: {}", key.asString(), e);
            return false;
        } catch (Exception e) {
            LOGGER.error("区块写回异常: {}", key.asString(), e);
            return false;
        }
    }

    /** 时间只能单独出现一次。按有序 NBT 重建后，调用方仍须复核源端完整内容的长度和摘要。 */
    static byte[] restoreCheckpointClock(ChunkKey key, byte[] content, Long stamp, Long inhabited) throws IOException {
        var tag = decodeValidatedChunk(key, content, ExitPayloadProtocol.FRAGMENT_BYTES);
        if (tag == null) return null;
        if (stamp == null) return inhabited == null ? content : null;
        if (tag.contains("LastUpdate") || (inhabited != null && tag.contains("InhabitedTime"))) return null;
        tag = imsng.player_to_player.group.CheckpointNbt.ordered(tag);
        tag.putLong("LastUpdate", stamp);
        if (inhabited != null) tag.putLong("InhabitedTime", inhabited);
        return imsng.player_to_player.group.ChunkUploadService.compress(tag);
    }

    /** 断主接管只从已写入、可解码且到达 FULL 的目标列启动，缺失数据不能凭种子猜测。 */
    static boolean isRecoveryAnchor(DurableChunkJournal.Entry entry) throws IOException {
        var tag = decodeValidatedChunk(entry.key(), entry.payload(), ChunkDelta.MAX_PAYLOAD_BYTES);
        if (tag == null || !tag.contains(ChunkState.KEY)) return false;
        String status = tag.getString("Status");
        return "minecraft:full".equals(status) || "full".equals(status);
    }

    private static CompoundTag decodeValidatedChunk(ChunkKey key, byte[] gzipNbt,
                                              int maxCompressedBytes)
            throws IOException {
        if (gzipNbt == null || gzipNbt.length == 0
                || gzipNbt.length > maxCompressedBytes) {
            LOGGER.warn("拒绝区块上行（数据缺失或超限）: {} ({} 字节)",
                    key.asString(), gzipNbt == null ? 0 : gzipNbt.length);
            return null;
        }
        CompoundTag tag = NbtIo.readCompressed(new ByteArrayInputStream(gzipNbt),
                NbtAccounter.create(MAX_CHUNK_NBT_BYTES));
        int xPos = tag.getInt("xPos");
        int zPos = tag.getInt("zPos");
        // getInt 在字段缺失时返回 0，原点也必须显式包含两个整型坐标。
        if (!tag.contains("xPos", 3) || !tag.contains("zPos", 3)
                || xPos != key.x() || zPos != key.z()) {
            LOGGER.warn("拒绝区块上行（坐标不符）: 声称 {} 实际 xPos={} zPos={}",
                    key.asString(), xPos, zPos);
            return null;
        }
        try {
            ChunkState.validate(new ChunkPos(xPos, zPos), tag);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("区块附属数据校验失败 " + key, invalid);
        }
        int dataVersion = ChunkStorage.getVersion(tag);
        int current = SharedConstants.getCurrentVersion().getDataVersion().getVersion();
        if (dataVersion > current) {
            LOGGER.warn("拒绝区块上行（DataVersion {} 高于本服 {}）: {}",
                    dataVersion, current, key.asString());
            return null;
        }
        return tag;
    }

    /** legacy preserve marker 只有在 IOWorker 能实际读到该区块时才能完成恢复。 */
    private boolean existingChunkIsReadable(ChunkKey key) {
        try {
            ServerLevel level = resolveLevel(key.dimension());
            if (level == null) {
                return false;
            }
            level.getChunkSource().chunkMap.flushWorker();
            boolean exists = level.getChunkSource().chunkMap
                    .read(new ChunkPos(key.x(), key.z())).join().isPresent();
            if (!exists) {
                LOGGER.warn("退出事务要求保留服务端区块，但实际不存在: {}",
                        key.asString());
            }
            return exists;
        } catch (Exception e) {
            LOGGER.warn("验证退出保留区块失败: {}", key.asString(), e);
            return false;
        }
    }

    // ------------------------------------------------------------ 工具

    /** 按维度标识解析 ServerLevel；未知维度返回 null。 */
    private ServerLevel resolveLevel(String dimension) {
        ResourceLocation location = ResourceLocation.tryParse(dimension);
        if (location == null) {
            return null;
        }
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, location));
    }

    /** 从 JSON 解析 ChunkKey（dimension/x/z）；缺失/非法返回 null。 */
    private static ChunkKey parseKey(JsonObject json) {
        String dimension = JsonUtil.getString(json, "dimension", "");
        if (dimension.isEmpty() || !json.has("x") || !json.has("z")) {
            return null;
        }
        try {
            return new ChunkKey(dimension, json.get("x").getAsInt(), json.get("z").getAsInt());
        } catch (Exception e) {
            return null; // x/z 不是数字（入站数据不可信）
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
