package imsng.player_to_player.group;

import imsng.player_to_player.p2p.ReliableChannel;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.mixin.ChunkMapSplitAccess;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.netproto.ControlMessage;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.DigestOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 预同步发送端（Phase 3，合并让出方 A 侧；规范"预同步"）。
 * <p>
 * 在一条 {@link ReliableChannel}（P2P 直连或中转，上层透明）上执行完整的
 * 快照 + 增量追赶 + 原子切换序列（协议见 {@link PresyncProtocol}）：
 * <ol>
 *   <li><b>先挂增量分接</b>（{@link PresyncTaps}）再拍快照 —— 快照期间发生的
 *       写盘不会漏；增量按区块合并（同键覆盖，幂等最终态）；</li>
 *   <li><b>快照</b>：遍历本组占用区块，在<b>服务器主线程</b>按个数与时间预算
 *       分批序列化（NBT 生成后仅只读使用），gzip 与发送在后台工作线程。
 *       一批消费完再申请下一批，避免每块都独立排队或全量 NBT 同时驻留内存；
 *       单块序列化不可中断，时间预算是软上限。玩家数据仅在冻结后传输；</li>
 *   <li><b>追赶</b>：SNAPSHOT_DONE / ACK_SNAPSHOT 握手后循环发送积累的增量，
 *       直至增量队列吃空（B 已接近同步）；</li>
 *   <li><b>切换尾部</b>：{@link GroupRuntime#requestTransferFreeze 在完整维度轮次后冻结} A 的后续世界演算
 *       → 发送已有存盘增量 → 重新采集完整区块和玩家最终态 → 发送尾部
 *       → 等待中心收齐检查点 → TAIL_DONE / ACK_TAIL 握手。冻结持续到中心裁决，
 *       实际时长包括上行与持久化，300ms 是目标而非保证。</li>
 * </ol>
 * 任何失败即抛出（调用方回报 MERGE_PROGRESS failed 并解冻），A 继续运行 ——
 * 规范"若 B 追赶失败或断开，A 继续运行，服务端取消合并"。
 * <p>
 * 线程模型：{@link #run} 整体在 io 线程（阻塞流读写允许）；序列化经
 * {@link GroupControlTasks} 回主线程；增量分接的消费在主线程（只做 map put）。
 * 区块等待中的轮询不是完整 tick 边界，不能据此宣称迁移了任意模组的在途调用栈。
 */
public final class PresyncSender {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/presync-send");

    /** 等待对端 ACK 的上限（毫秒）：超时按失败处理（B 死亡/网络断）。 */
    private static final long ACK_TIMEOUT_MILLIS = 60_000;

    /** 追赶阶段的最大轮数：防对端消费极慢时无限追（超过即失败，A 继续运行）。 */
    private static final int MAX_CATCHUP_ROUNDS = 50;

    /** 单次主线程快照任务的双重上限，避免一批大 NBT 长时间占住游戏 tick。 */
    private static final int SNAPSHOT_BATCH_CHUNKS = 32;
    private static final int COMPRESSION_BATCH_CHUNKS = 16;
    private static final long SNAPSHOT_BATCH_NANOS = TimeUnit.MILLISECONDS.toNanos(2);
    // 世界已冻结，无需继续按活跃模拟的 2 ms 分片。限制主线程单次占用与超前 NBT 内存。
    private static final long FROZEN_BATCH_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    private static final long FROZEN_BATCH_BYTES = 4L << 20;

    private final PresyncChannel channel;
    private final SnapshotSource source;
    private final boolean early;
    private final String label;
    /** 进度回调（阶段名；MergeClient 转成 MERGE_PROGRESS 上报服务端）。 */
    private final Consumer<String> progress;

    /** 增量队列：分接器捕获的快照后写盘（主线程写，io 线程锁内摘取）。 */
    private final LinkedHashMap<ChunkKey, CompoundTag> deltas = new LinkedHashMap<>();
    /** 只缓存本流最后一次实发的内容指纹，不跨会话复用，不能跳过 A→B→A 的最后一次 A。 */
    private final Map<String, SentChunk> sent = new LinkedHashMap<>();
    private record SentChunk(String digest, Long lastUpdate, Long inhabitedTime) { }

    /** 挂在分接器上的消费者（结束时摘除）。 */
    private final BiConsumer<ChunkKey, CompoundTag> tap = (key, tag) -> {
        synchronized (deltas) {
            deltas.put(key, tag);
        }
    };

    public PresyncSender(PresyncChannel channel, MinecraftServer server,
                         ChunkClaimClient claims, String label, Consumer<String> progress, boolean boundarySync) {
        this(channel, new MinecraftSnapshotSource(server, claims, label, boundarySync), label, progress);
    }

    /** 世界读取和传输分离，使同一真实协议流程可以验证悬置区块与尾部覆盖顺序。 */
    PresyncSender(PresyncChannel channel, SnapshotSource source,
                  String label, Consumer<String> progress) {
        this.channel = channel;
        this.source = source;
        this.early = !source.boundarySync() && source.earlyCheckpoints();
        this.label = label;
        this.progress = progress;
    }

    /** A、B 分别计算完整流的摘要，A 另报中心应已收齐的最终区块数。 */
    public record Proof(String tailDigest, int checkpointChunks) {
        public Proof {
            if (tailDigest == null || !tailDigest.matches("[a-f0-9]{64}") || checkpointChunks < 0)
                throw new IllegalArgumentException("预同步尾部证明非法");
        }
    }

    /**
     * 建立迁移流之前在原服主线程检查一次。菜单未结算、活人所在列尚未获准时先等原版
     * 继续推进。缺列只发有限期短票，不在主线程等待归属，也不对已脱离世界的玩家发票。
     * 快照期间仍可移动或死亡，因此不能用此预检代替冻结后的最终检查。
     */
    public static boolean preparePlayers(MinecraftServer server) {
        if (!server.isSameThread() || server != GroupRuntime.server() || !GroupRuntime.canSimulate()
                || GroupRuntime.isExitDraining()) return false;
        boolean ready = true;
        for (var player : server.getPlayerList().getPlayers()) {
            if (hasOpenItems(player)) ready = false;
            if (player.wonGame || player.getHealth() <= 0) continue;
            ChunkPos pos = player.chunkPosition();
            ChunkKey key = new ChunkKey(player.serverLevel().dimension().location().toString(), pos.x, pos.z);
            if (!CommandRelayClient.prepareJoinChunk(server, key)) ready = false;
        }
        return ready;
    }

    static boolean hasOpenItems(net.minecraft.server.level.ServerPlayer player) {
        return player.containerMenu != player.inventoryMenu || !player.inventoryMenu.getCarried().isEmpty()
                || !player.inventoryMenu.getCraftSlots().isEmpty();
    }

    /** 在 IO 线程完成预同步。成功后 A 保持冻结，调用方立即回报 switched 并等待中心裁决。 */
    public Proof run() throws Exception {
        var timing = new imsng.player_to_player.util.WorkflowTrace("presync", label);
        var digest = Sha256.newDigest();
        DataOutputStream out = new DataOutputStream(new DigestOutputStream(channel.outputStream(), digest));
        DataInputStream in = new DataInputStream(channel.inputStream());
        // 边界同步使用新事务和空的初始快照。接收方冻结后才读流并确认快照标记，
        // 此后只发送本轮冻结的完整最终态，不引用上一笔缓存，也不再追赶运动中的增量。
        boolean boundary = source.boundarySync();
        PresyncCheckpoint checkpoint = new PresyncCheckpoint(label, frame -> {
            if (!channel.isOpen()) return CompletableFuture.failedFuture(new IOException("预同步已中止"));
            return source.requestCheckpoint(frame);
        });
        if (!boundary) PresyncTaps.add(tap);
        boolean frozen = false;
        try {
            progress.accept("presync_started");

            // ---- 1. 快照：占用区块。玩家状态只发送冻结后的最终版本 ----
            Set<ChunkKey> snapshot = boundary ? Set.of() : source.claimedChunks();
            LOGGER.info("预同步 {} 快照开始: {} 个区块", label, snapshot.size());
            SnapshotTiming snapshotTiming = new SnapshotTiming();
            SnapshotBatchCollector<ChunkKey, CompoundTag> collector = new SnapshotBatchCollector<>(
                    snapshot.iterator(), source.executor(), this::captureChunkOnMainThread,
                    SNAPSHOT_BATCH_CHUNKS, SNAPSHOT_BATCH_NANOS, System::nanoTime);
            boolean snapshotFinished = snapshot.isEmpty();
            while (!snapshotFinished) {
                var pending = collector.next();
                SnapshotBatchCollector.Batch<ChunkKey, CompoundTag> batch;
                try {
                    batch = pending.get(ACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (Exception error) {
                    // 主线程没能及时采集时终止预同步，不能把整批超时误报为正常空区块。
                    pending.cancel(false);
                    throw error;
                }
                snapshotFinished = batch.finished();
                snapshotTiming.batches++;
                snapshotTiming.queueNanos += batch.queueNanos();
                snapshotTiming.captureNanos += batch.captureNanos();
                writeBatch(out, batch.values(), snapshotTiming, early ? checkpoint : null, true);
            }
            PresyncProtocol.writeMarker(out, PresyncProtocol.TYPE_SNAPSHOT_DONE);
            timing.mark("snapshot_sent");
            LOGGER.info("预同步 {} 快照发送分项: batches={} chunks={} skipped={} players={} gzip_bytes={}"
                            + " main_queue_ms={} main_capture_ms={} compress_wait_ms={} channel_write_ms={}",
                    label, snapshotTiming.batches, snapshotTiming.chunks,
                    snapshot.size() - snapshotTiming.chunks, snapshotTiming.players,
                    snapshotTiming.compressedBytes, snapshotTiming.queueNanos / 1_000_000,
                    snapshotTiming.captureNanos / 1_000_000,
                    snapshotTiming.compressNanos / 1_000_000, snapshotTiming.writeNanos / 1_000_000);
            long snapshotAckStart = System.nanoTime();
            awaitAck(in, PresyncProtocol.TYPE_ACK_SNAPSHOT);
            if (early) checkpoint.finish(); // 在冻结前完成暂存，等待期间主端仍继续模拟并记录增量。
            progress.accept("snapshot_done");
            timing.mark("snapshot_ack");
            LOGGER.info("预同步 {} 快照完成: 实发 {} 个区块，ack_wait_ms={}，进入增量追赶",
                    label, snapshotTiming.chunks, (System.nanoTime() - snapshotAckStart) / 1_000_000);

            // ---- 2. 增量追赶：循环吃空快照期间与追赶期间的写盘增量 ----
            int rounds = 0;
            while (!boundary) {
                Map<ChunkKey, CompoundTag> batch = drainDeltas();
                if (batch.isEmpty()) {
                    break; // 已追平（无新增量），可以进入冻结切换
                }
                if (++rounds > MAX_CATCHUP_ROUNDS) {
                    throw new IOException("增量追赶超过 " + MAX_CATCHUP_ROUNDS + " 轮仍未收敛");
                }
                for (Map.Entry<ChunkKey, CompoundTag> e : batch.entrySet()) {
                    writeEncoded(out, encode(e.getKey(), e.getValue(), false), null);
                }
            }
            progress.accept("caught_up");
            timing.mark("catchup_sent");

            // ---- 3. 切换尾部：冻结 → 历史增量 → 当前完整区块最终态 ----
            long freezeStart = System.nanoTime();
            timing.mark("freeze_begin");
            // 只在发送线程等。即使主线程正通过 managedBlock 推进控制队列，也必须先让
            // 原版完整结算本轮计划刻、方块事件、实体及下一个维度，才能读取交权尾部。
            var boundaryReached = source.freeze();
            frozen = true;
            boundaryReached.get(10, TimeUnit.SECONDS);
            if (!channel.isOpen()) throw new IOException("预同步已取消，撤销本轮冻结");
            // 玩家背包的游标、合成格和打开的工作台不是普通 playerdata 的一部分。
            // 在读取任何最终态之前用主线程验证，避免提交后丢失或重复物品。
            CompletableFuture.runAsync(source::validateFrozen, source.executor())
                    .get(ACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            timing.mark("frozen_validated");
            // pauseUploads 返回前已在发送入口封住普通上行。已发出的请求只剩回执和落盘，
            // 可以同时采集冻结后的列。此时两端得到的只是候选，接收方尚不能安装或取得写权。
            long drainStarted = System.nanoTime();
            CompletableFuture<Void> uploads = source.pauseUploads();
            if (uploads.isCompletedExceptionally()) uploads.join();
            // 不能调用 saveAllChunks(true)：它等待 holder.chunkToSave，其中含等待
            // 他组归属的加载链；只有 COMMIT 才能解开该链，COMMIT 又在尾部之后。
            // 先发送旧存盘事件，再重采集内存最终态，避免旧 NBT 覆盖未保存修改。
            Map<ChunkKey, CompoundTag> tail = drainDeltas();
            for (Map.Entry<ChunkKey, CompoundTag> e : tail.entrySet()) {
                writeEncoded(out, encode(e.getKey(), e.getValue(), false), null);
            }
            SnapshotTiming tailTiming = new SnapshotTiming();
            sendFinalChunks(out, tailTiming, checkpoint, uploads);
            timing.mark("final_chunks_captured");
            LOGGER.info("预同步 {} 尾部统计: batches={} main_queue_ms={} main_capture_ms={} compress_wait_ms={} channel_write_ms={}",
                    label, tailTiming.batches, tailTiming.queueNanos / 1_000_000,
                    tailTiming.captureNanos / 1_000_000, tailTiming.compressNanos / 1_000_000,
                    tailTiming.writeNanos / 1_000_000);
            // 回执失败时不得发出玩家最终版本或 TAIL_DONE。超时预算从封住上行开始计算，
            // 采集花掉的时间不能再次用于等待；若提前完成则立即取得结果。
            long remaining = TimeUnit.MILLISECONDS.toNanos(ACK_TIMEOUT_MILLIS) - (System.nanoTime() - drainStarted);
            uploads.get(Math.max(0L, remaining), TimeUnit.NANOSECONDS);
            if (!channel.isOpen()) throw new IOException("上传排空期间预同步连接已关闭");
            timing.mark("uploads_drained");
            sendPlayerData(out, checkpoint);
            // B 能看到 TAIL_DONE 时，中心已收齐全部最终快照，A 的普通上行仍保持暂停。
            int checkpointChunks = checkpoint.finish();
            if (early) LOGGER.info("[P2P-DIAG] event=checkpoint_reuse tx={} chunks={} reused={}",
                    label, checkpointChunks, checkpoint.reused());
            timing.mark("checkpoint_staged");
            PresyncProtocol.writeMarker(out, PresyncProtocol.TYPE_TAIL_DONE);
            Proof proof = new Proof(Sha256.toHex(digest.digest()), checkpointChunks);
            awaitAck(in, PresyncProtocol.TYPE_ACK_TAIL);
            timing.finish("tail_ack");
            LOGGER.info("预同步 {} 切换完成: 历史增量 {} / 完整区块 {} / 复用已有内容 {}，冻结窗口 {} ms",
                    label, tail.size(), tailTiming.chunks, tailTiming.reused,
                    (System.nanoTime() - freezeStart) / 1_000_000);
            // 成功路径不解冻：A 即将关停集成服务端，冻结状态随 detach 一起清除
            return proof;
        } catch (Exception e) {
            timing.finish("failed");
            if (frozen) {
                source.resume(); // 同时撤销未到达边界的请求，不留下迟到冻结。
            }
            throw e;
        } finally {
            if (!boundary) PresyncTaps.remove(tap);
        }
    }

    // ------------------------------------------------------------ 内部

    /** 只在批次主线程任务中读取区块；NBT 交给后台工作线程压缩和发送。 */
    private CompoundTag captureChunkOnMainThread(ChunkKey key) {
        if (!channel.isOpen()) {
            throw new IllegalStateException("预同步通道已关闭，取消迟到的采集任务");
        }
        // 已加载区块的序列化失败必须传播；只有确实未加载时才能返回 null。
        return source.captureChunk(key);
    }

    /** 冻结后重新取占用集合，覆盖初始快照期间新加载的区块；仍按批次限制内存。 */
    private void sendFinalChunks(DataOutputStream out, SnapshotTiming timing, PresyncCheckpoint checkpoint,
                                 CompletableFuture<Void> uploads)
            throws Exception {
        var collector = new SnapshotBatchCollector<>(source.claimedChunks().iterator(),
                source.executor(), this::captureChunkOnMainThread,
                SNAPSHOT_BATCH_CHUNKS, FROZEN_BATCH_NANOS, System::nanoTime,
                CompoundTag::sizeInBytes, FROZEN_BATCH_BYTES);
        collector.pipeline(ACK_TIMEOUT_MILLIS, batch -> {
            // 可以提前察觉失败，不为已经取消的交接继续压缩整片区域。
            if (uploads.isCompletedExceptionally()) uploads.join();
            timing.batches++;
            timing.queueNanos += batch.queueNanos();
            timing.captureNanos += batch.captureNanos();
            writeBatch(out, batch.values(), timing, checkpoint, false);
        });
    }

    /**
     * 玩家对象只能在主线程读取；压缩与网络写入回到当前后台线程，避免原实现把 gzip
     * 一并放在主线程，在多人或玩家 NBT 较大时增加游戏暂停。
     */
    private void sendPlayerData(DataOutputStream out, PresyncCheckpoint checkpoint) throws Exception {
        CompletableFuture<Map<String, CompoundTag>> future = new CompletableFuture<>();
        source.executor().execute(() -> {
            if (future.isCancelled()) {
                return;
            }
            try {
                if (!channel.isOpen()) throw new IOException("预同步通道已关闭");
                future.complete(source.capturePlayers());
            } catch (Exception error) {
                future.completeExceptionally(error);
            }
        });
        Map<String, CompoundTag> players;
        try {
            players = future.get(ACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (Exception error) {
            future.cancel(false);
            throw error;
        }
        for (Map.Entry<String, CompoundTag> entry : players.entrySet()) {
            byte[] gzip = checkpoint.stagePlayer(entry.getKey(), entry.getValue());
            PresyncProtocol.writeRecord(out, PresyncProtocol.TYPE_PLAYER, entry.getKey(), gzip);
        }
    }

    private record EncodedChunk(ChunkKey key, byte[] checkpoint, byte[] content, SentChunk identity) {}

    /**
     * 在已有计算池并行处理已脱离世界的 NBT。中心要求含原始时钟的完整包，
     * P2P 端按内容与时间拆开发送。只在发送线程按抓取顺序登记摘要、暂存并写流。
     */
    private void writeBatch(DataOutputStream out, java.util.List<Map.Entry<ChunkKey, CompoundTag>> values,
                            SnapshotTiming timing, PresyncCheckpoint checkpoint, boolean initial) throws Exception {
        // 同一批最多保留十六份双路压缩结果，失败后未派发的区块不继续占用计算池。
        for (int i = 0; i < values.size(); i += COMPRESSION_BATCH_CHUNKS) {
            var tasks = new java.util.ArrayList<CompletableFuture<EncodedChunk>>();
            for (int j = i; j < Math.min(i + COMPRESSION_BATCH_CHUNKS, values.size()); j++) {
                var entry = values.get(j);
                tasks.add(CompletableFuture.supplyAsync(() -> encode(entry.getKey(), entry.getValue(),
                        !initial), imsng.player_to_player.util.ThreadPools.compute()));
            }
            for (var task : tasks) {
                long started = System.nanoTime();
                EncodedChunk chunk = task.get(ACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                timing.compressNanos += System.nanoTime() - started;
                if (!initial) checkpoint.stageChunk(chunk.key(), chunk.checkpoint(),
                        chunk.identity().digest(), chunk.identity().lastUpdate(), chunk.identity().inhabitedTime());
                else if (checkpoint != null) checkpoint.preview(chunk.key(), chunk.content(), chunk.identity().digest());
                writeEncoded(out, chunk, timing);
            }
        }
    }

    private EncodedChunk encode(ChunkKey key, CompoundTag tag, boolean checkpoint) {
        Long stamp = tag.contains("LastUpdate", net.minecraft.nbt.Tag.TAG_LONG) ? tag.getLong("LastUpdate") : null;
        Long inhabited = early && stamp != null && tag.contains("InhabitedTime", net.minecraft.nbt.Tag.TAG_LONG)
                ? tag.getLong("InhabitedTime") : null;
        byte[] gzip;
        byte[] full;
        if (early) {
            // 预存和最终检查点按完全相同的字段顺序写出。直接遍历独立快照，避免在冻结窗口
            // 为每列构造另一棵 TreeMap/ListTag，也不对源 NBT 做临时删除再还原。
            try {
                gzip = CheckpointNbt.compressContent(tag);
                full = !checkpoint ? null : stamp == null ? gzip : CheckpointNbt.compress(tag);
            } catch (IOException invalid) {
                throw new IllegalStateException("有序预同步 NBT 编码失败: " + key, invalid);
            }
        } else {
            // 普通预同步沿用原字节顺序，只拆 LastUpdate，中心无需识别提前暂存的时间帧。
            CompoundTag content = tag;
            if (stamp != null) {
                content = new CompoundTag();
                for (String field : tag.getAllKeys()) {
                    if (!field.equals("LastUpdate")) content.put(field, tag.get(field));
                }
            }
            gzip = ChunkUploadService.compress(content);
            if (gzip == null) throw new IllegalStateException("预同步 NBT 压缩失败: " + key);
            full = !checkpoint ? null : stamp == null ? gzip : ChunkUploadService.compress(tag);
        }
        return new EncodedChunk(key, full, gzip, new SentChunk(Sha256.hex(gzip), stamp, inhabited));
    }

    private void writeEncoded(DataOutputStream out, EncodedChunk encoded, SnapshotTiming timing) throws IOException {
        String key = encoded.key().asString();
        SentChunk current = encoded.identity();
        Long stamp = current.lastUpdate();
        byte[] gzip = encoded.content();
        SentChunk previous = sent.get(key);
        // 时间从有变无时必须用完整列覆盖，增量只能新增或修正字段，不能让旧值残留。
        if (previous != null && previous.digest.equals(current.digest)
                && (stamp != null || previous.lastUpdate == null)
                && (current.inhabitedTime != null || previous.inhabitedTime == null)) {
            if (!current.equals(previous)) {
                if (current.inhabitedTime != null)
                    PresyncProtocol.writeChunkClocks(out, key, stamp, current.inhabitedTime, null);
                else PresyncProtocol.writeStampedChunk(out, key, stamp, null);
                sent.put(key, current);
            }
            if (timing != null) timing.reused++;
            return;
        }
        long started = System.nanoTime();
        if (current.inhabitedTime != null)
            PresyncProtocol.writeChunkClocks(out, key, stamp, current.inhabitedTime, gzip);
        else if (stamp != null) PresyncProtocol.writeStampedChunk(out, key, stamp, gzip);
        else PresyncProtocol.writeRecord(out, PresyncProtocol.TYPE_CHUNK, key, gzip);
        sent.put(key, current);
        if (timing != null) {
            timing.writeNanos += System.nanoTime() - started;
            timing.compressedBytes += gzip.length;
            timing.chunks++;
        }
    }

    /** 全部由单条预同步后台线程汇总，不需额外原子字段，也不产出逐区块噪声日志。 */
    private static final class SnapshotTiming {
        private int batches;
        private int chunks;
        private int reused;
        private int players;
        private long queueNanos;
        private long captureNanos;
        private long compressNanos;
        private long writeNanos;
        private long compressedBytes;
    }

    /** 摘取当前全部增量（锁内换出，锁外使用）。 */
    private Map<ChunkKey, CompoundTag> drainDeltas() {
        synchronized (deltas) {
            if (deltas.isEmpty()) {
                return Map.of();
            }
            Map<ChunkKey, CompoundTag> batch = new LinkedHashMap<>(deltas);
            deltas.clear();
            // 卸载后也必须发送最终存盘态：接收端可能已有该块的旧快照，单独按当前
            // claims 过滤增量会让旧快照残留。是否允许加载仍由接收端的 claim 门控决定。
            return batch;
        }
    }

    /** 阻塞等待对端的指定 ACK 标记（其他类型即协议错误）。 */
    private void awaitAck(DataInputStream in, byte expected) throws IOException {
        // 总超时覆盖实际阻塞读取，不依赖对端主动关闭。
        var timeout = imsng.player_to_player.util.ThreadPools.scheduler().schedule(
                channel::abort, ACK_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        try {
            byte type = in.readByte();
            if (type != expected)
                throw new IOException("预同步协议错误: 期望 ACK " + expected + " 收到 " + type);
        } finally {
            timeout.cancel(false);
        }
    }

    /** 仅 executor/claimedChunks 与冻结标志可跨线程，捕获方法只在所属主线程调用。 */
    interface SnapshotSource {
        default boolean boundarySync() { return false; }
        default boolean earlyCheckpoints() { return false; }
        Executor executor();
        Set<ChunkKey> claimedChunks();
        CompoundTag captureChunk(ChunkKey key);
        Map<String, CompoundTag> capturePlayers();
        CompletableFuture<Void> freeze();
        void resume();
        default void validateFrozen() { }
        /** 同步阻止新上行，返回值只等待已在途的普通区块、玩家和逐刻提交完成。 */
        CompletableFuture<Void> pauseUploads();
        CompletableFuture<ControlMessage> requestCheckpoint(ControlMessage frame);
    }

    private record MinecraftSnapshotSource(MinecraftServer server, ChunkClaimClient claims,
                                           String transferId, boolean boundarySync)
            implements SnapshotSource {
        public boolean earlyCheckpoints() {
            return imsng.player_to_player.core.NodeContext.get().config().prestageMergeCheckpoints;
        }
        public Executor executor() { return GroupControlTasks.executor(server); }
        public CompletableFuture<Void> pauseUploads() {
            return GroupRuntime.pauseUploadsForTransfer(server, claims, transferId);
        }
        public CompletableFuture<ControlMessage> requestCheckpoint(ControlMessage frame) {
            var conn = GroupRuntime.conn();
            boolean draft = "draft".equals(imsng.player_to_player.util.JsonUtil.getString(frame.json(), "kind", ""));
            if (conn == null || !conn.isOpen() || (!GroupRuntime.ownsTransferFreeze(server, transferId) && !(earlyCheckpoints() && draft))
                    || GroupRuntime.server() != server || GroupRuntime.claims() != claims)
                return CompletableFuture.failedFuture(new IOException("合并检查点已失去原计算实例"));
            return conn.request(frame);
        }
        public Set<ChunkKey> claimedChunks() {
            return claims.claimedSnapshot();
        }

        private void requireCurrent() {
            if (!server.isSameThread() || GroupRuntime.server() != server
                    || GroupRuntime.claims() != claims) {
                throw new IllegalStateException("预同步所属组实例已失效或线程不正确");
            }
        }

        public CompoundTag captureChunk(ChunkKey key) {
            requireCurrent();
            if (!claims.isClaimed(key)) return null;
            var releases = GroupRuntime.preUnloads();
            if (releases != null) {
                CompoundTag unloading = releases.snapshotForTransfer(key);
                if (unloading != null) return unloading;
            }
            for (ServerLevel level : server.getAllLevels()) {
                if (!level.dimension().location().toString().equals(key.dimension())) continue;
                LevelChunk chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
                if (chunk == null) {
                    // 可见表之外仍可能有等待释放 ACK 的完整区块，不能遗漏其最后修改。
                    var access = (ChunkMapSplitAccess) level.getChunkSource().chunkMap;
                    long pos = ChunkPos.asLong(key.x(), key.z());
                    ChunkHolder holder = access.player_to_player$updatingChunks().get(pos);
                    if (holder == null) holder = access.player_to_player$pendingUnloads().get(pos);
                    if (holder != null) {
                        var full = holder.getFutureIfPresentUnchecked(
                                net.minecraft.world.level.chunk.ChunkStatus.FULL).getNow(null);
                        var ready = full == null ? null : full.left().orElse(null);
                        if (ready instanceof LevelChunk complete) chunk = complete;
                        else if (ready instanceof net.minecraft.world.level.chunk.ImposterProtoChunk imposter)
                            chunk = imposter.getWrapped();
                    }
                }
                // 不读取正在 worldgen 线程修改的 ProtoChunk，也不请求加载任何新块。
                if (chunk != null) return ChunkState.snapshot(level, chunk);
                // 刚交给升级/加载链的继承区块尚无可访问的 FULL holder，此处只取未确认版本。
                ChunkUploadService uploads = GroupRuntime.uploads();
                return uploads == null ? null : uploads.latestUnacknowledged(key);
            }
            throw new IllegalStateException("预同步区块维度不存在: " + key.dimension());
        }

        public void validateFrozen() {
            requireCurrent();
            if (!GroupRuntime.ownsTransferFreeze(server, transferId)) throw new IllegalStateException("预同步冻结已解除");
            for (var player : server.getPlayerList().getPlayers()) {
                // 任意模组菜单的临时槽语义未知。直接强制关闭可能让满背包中的物品落地，
                // 因此保留菜单，等玩家完成交互再重新发起合并。
                if (hasOpenItems(player)) {
                    throw new IllegalStateException("玩家仍有未结算的容器或合成操作: " + player.getUUID());
                }
            }
        }

        public Map<String, CompoundTag> capturePlayers() {
            validateFrozen();
            Map<String, CompoundTag> players = new LinkedHashMap<>();
            for (var player : server.getPlayerList().getPlayers()) {
                players.put(player.getUUID().toString(), player.saveWithoutId(new CompoundTag()));
            }
            return players;
        }

        public CompletableFuture<Void> freeze() {
            if (GroupRuntime.server() != server || GroupRuntime.claims() != claims)
                throw new IllegalStateException("组实例已更换，不能冻结");
            return GroupRuntime.requestTransferFreeze(server, transferId);
        }

        public void resume() {
            if (GroupRuntime.server() == server && GroupRuntime.claims() == claims) GroupRuntime.resumeTransfer(transferId);
        }
    }
}
