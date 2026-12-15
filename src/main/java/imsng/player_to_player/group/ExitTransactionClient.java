package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.DiagnosticThrottle;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 客户端退出事务重放器。临时故障时重连并重放；凭证失效或重试耗尽时明确抛出
 * 未提交异常，交由退出协调器保存隔离副本。只有明确收到耐久回执才允许清理。
 */
public final class ExitTransactionClient {

    private static final Logger LOGGER =
            LoggerFactory.getLogger("player_to_player/exit-client");

    /** 小批次沿用单区块消息形态以减少封装开销；大退出一律走 v5 批次。 */
    private static final int BATCH_MIN_CHUNKS = 3;
    private static final int MAX_ATTEMPTS = 4;

    /** 退出未获授权或确认。不能据此删除尾部，也不能把本地副本当作中心已提交数据。 */
    public static final class UnconfirmedExit extends IllegalStateException {
        private UnconfirmedExit(String reason, Throwable cause) {
            super(reason, cause);
        }
    }
    /** 单批记录预算，留出批次头、JSON 与控制帧余量。 */
    private static final int BATCH_RECORD_BYTES = 4 * 1024 * 1024;

    public interface ConnectionFactory {
        ControlConnection connect() throws Exception;

        void invalidate(ControlConnection connection);
    }

    @FunctionalInterface
    public interface RetryWaiter {
        void await(int attempt);
    }

    public record BeginOutcome(ExitManifest manifest, boolean committed, boolean canDiscard) {
    }

    private final ConnectionFactory connections;
    private final RetryWaiter waiter;

    public ExitTransactionClient(ConnectionFactory connections, RetryWaiter waiter) {
        this.connections = connections;
        this.waiter = waiter;
    }

    /** 仅在中心接受退出后返回权威清单。 */
    public BeginOutcome beginUntilAccepted(ExitManifest requested) {
        int attempt = 0;
        DiagnosticThrottle failures = new DiagnosticThrottle(30);
        while (true) {
            attempt++;
            ControlConnection connection = null;
            try {
                connection = connections.connect();
                return beginOnce(connection, requested);
            } catch (Exception e) {
                logRetry(failures, requested.shutdownId(), attempt, connection == null ? "connect" : "begin", e);
                if (connection != null) {
                    connections.invalidate(connection);
                }
                retryOrStop(attempt, e);
            }
        }
    }

    /**
     * 重放完整事务。每次连接都从 EXIT_BEGIN 开始，故服务端重启清空运行期
     * received 集合后也能恢复；begin 已返回 committed 时立即成功。
     */
    public void commitUntilAccepted(ExitBundle bundle) {
        commitAndCheckDiscard(bundle);
    }

    /**
     * 返回值仅表示可否丢弃本地耐久包。旧中心与放弃的退出事务同样能回复 committed，
     * 此时仍可按原流程离开世界，但不能据此删除最后一份本地数据。
     */
    public boolean commitAndCheckDiscard(ExitBundle bundle) {
        int attempt = 0;
        DiagnosticThrottle failures = new DiagnosticThrottle(30);
        while (true) {
            attempt++;
            ControlConnection connection = null;
            String phase = "connect";
            try {
                connection = connections.connect();
                phase = "begin_replay";
                BeginOutcome begin = beginOnce(connection, bundle.manifest());
                if (!begin.manifest().equals(bundle.manifest())) {
                    throw new IOException("服务端退出清单与本地最终数据包不一致");
                }
                if (begin.committed()) return begin.canDiscard();
                phase = "players";
                for (UUID playerId : bundle.playerIds().stream().sorted().toList()) {
                    JsonObject json = idJson(bundle.manifest().shutdownId());
                    json.addProperty("playerUuid", playerId.toString());
                    sendPayload(connection, MessageType.EXIT_PLAYER_DATA, json,
                            bundle.playerData(playerId));
                }
                phase = "chunks";
                Comparator<ChunkKey> byKey = Comparator.comparing(ChunkKey::asString);
                var writtenChunks = bundle.writtenChunks().stream().sorted(byKey).toList();
                if (writtenChunks.size() >= BATCH_MIN_CHUNKS) {
                    sendChunkBatches(connection, bundle, writtenChunks);
                } else {
                    for (ChunkKey key : writtenChunks) {
                        sendChunk(connection, bundle, key, bundle.chunkData(key));
                    }
                }
                phase = "commit";
                JsonObject commitJson = idJson(bundle.manifest().shutdownId());
                JsonArray writtenChunkKeys = new JsonArray(writtenChunks.size());
                for (ChunkKey key : writtenChunks) {
                    writtenChunkKeys.add(key.asString());
                }
                commitJson.add("writtenChunks", writtenChunkKeys);
                ControlMessage commit = request(connection, ControlMessage.of(
                        MessageType.EXIT_COMMIT, commitJson));
                requireBoolean(commit, MessageType.EXIT_COMMIT, "committed");
                return confirmsPayload(commit.json());
            } catch (Exception e) {
                logRetry(failures, bundle.manifest().shutdownId(), attempt, phase, e);
                if (connection != null) {
                    connections.invalidate(connection);
                }
                retryOrStop(attempt, e);
            }
        }
    }

    private void retryOrStop(int attempt, Exception failure) {
        if (failure instanceof UnconfirmedExit terminal) throw terminal;
        if (attempt >= MAX_ATTEMPTS)
            throw new UnconfirmedExit("中心未确认退出，必须保留本地数据", failure);
        waiter.await(attempt);
    }

    /** 重放会从头执行，故障阶段比单独的总次数更能说明数据卡在哪一步。 */
    private static void logRetry(DiagnosticThrottle failures, UUID tx, int attempt, String phase, Exception failure) {
        long skipped = failures.sample();
        if (skipped < 0) return;
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        LOGGER.warn("[P2P-DIAG] event=exit_retry tx={} phase={} attempt={} cause={} suppressed={}",
                tx, phase, attempt, cause.getClass().getSimpleName(), skipped);
        LOGGER.debug("退出事务重试详情 tx={}", tx, failure);
    }

    private BeginOutcome beginOnce(ControlConnection connection,
                                   ExitManifest requested) throws Exception {
        ControlMessage response = request(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, requested.toJson()));
        if (response.type() == MessageType.EXIT_BEGIN
                && "exit_recovery_expired".equals(JsonUtil.getString(response.json(), "code", ""))) {
            throw new UnconfirmedExit("断连退出清单已失效，禁止旧主重新提交", null);
        }
        if (response.type() != MessageType.EXIT_BEGIN
                || !JsonUtil.getBoolean(response.json(), "accepted", false)
                || !response.json().has("manifest")
                || !response.json().get("manifest").isJsonObject()) {
            throw new IOException("物理服务端未接受退出保护意图");
        }
        ExitManifest canonical = ExitManifest.fromJson(
                response.json().getAsJsonObject("manifest"));
        return new BeginOutcome(canonical, JsonUtil.getBoolean(response.json(), "committed", false),
                confirmsPayload(response.json()));
    }

    /** 可选字段缺失、字符串伪造的布尔值等一律保留本地退出包。 */
    public static boolean confirmsPayload(JsonObject reply) {
        return new com.google.gson.JsonPrimitive(true).equals(reply.get("committed"))
                && new com.google.gson.JsonPrimitive(false).equals(reply.get("abandoned"));
    }

    private void sendChunk(ControlConnection connection, ExitBundle bundle,
                           ChunkKey key, byte[] data) throws Exception {
        JsonObject json = idJson(bundle.manifest().shutdownId());
        json.addProperty("dimension", key.dimension());
        json.addProperty("x", key.x());
        json.addProperty("z", key.z());
        sendPayload(connection, MessageType.EXIT_CHUNK_DATA, json, data);
    }

    /**
     * 将退出尾部区块合并为少量批次。每个批次只有一次 request/ACK，服务端在 WAL
     * 暂存完成后应答；最终耐久性由 EXIT_COMMIT 的复合 WAL 提供。断线时外层会从
     * EXIT_BEGIN 重连并按 batchId 幂等重放。
     */
    private void sendChunkBatches(ControlConnection connection, ExitBundle bundle,
                                  List<ChunkKey> writtenChunks) throws Exception {
        List<ChunkDelta> deltas = new ArrayList<>(writtenChunks.size());
        for (ChunkKey key : writtenChunks) {
            byte[] payload = bundle.chunkData(key);
            if (payload == null || payload.length == 0) {
                throw new IOException("退出区块载荷缺失: " + key.asString());
            }
            // 退出清单中的每个坐标只保留最终快照；服务端用批次 epoch 保证顺序，
            // version=0 仅用于批内重复检测，不依赖客户端重启后的计数器。
            deltas.add(ChunkDelta.of(key, 0, payload));
        }
        List<ChunkDeltaBatch> batches = ChunkDeltaBatch.split(
                bundle.manifest().shutdownId(), 0, deltas, BATCH_RECORD_BYTES);
        long started = System.nanoTime();
        long bytes = 0;
        for (ChunkDeltaBatch batch : batches) {
            byte[] encoded = batch.encode();
            if (encoded.length >= Protocol.MAX_FRAME_BYTES) {
                throw new IOException("退出区块批次超过控制帧上限: " + encoded.length);
            }
            JsonObject json = idJson(bundle.manifest().shutdownId());
            json.addProperty("batchId", batch.batchId().toString());
            json.addProperty("sequence", batch.sequence());
            json.addProperty("epoch", batch.epoch());
            json.addProperty("deltaCount", batch.deltas().size());
            json.addProperty("sha256", Sha256.hex(encoded));
            ControlMessage response = request(connection, ControlMessage.of(
                    MessageType.EXIT_CHUNK_BATCH, json, encoded));
            if (response.type() != MessageType.EXIT_CHUNK_BATCH
                    || !JsonUtil.getBoolean(response.json(), "accepted", false)
                    || !JsonUtil.getBoolean(response.json(), "written", false)) {
                throw new IOException("退出区块批次应答失败 sequence=" + batch.sequence());
            }
            bytes += encoded.length;
        }
        LOGGER.info("[P2P-DIAG] event=exit_batches tx={} batches={} bytes={} upload_ms={}",
                bundle.manifest().shutdownId(), batches.size(), bytes,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    private void sendPayload(ControlConnection connection, MessageType type,
                             JsonObject baseJson, byte[] payload) throws Exception {
        int count = ExitPayloadProtocol.fragmentCount(payload.length);
        String sha256 = Sha256.hex(payload);
        for (int index = 0; index < count; index++) {
            JsonObject json = baseJson.deepCopy();
            json.addProperty("fragmentIndex", index);
            json.addProperty("fragmentCount", count);
            json.addProperty("totalBytes", payload.length);
            json.addProperty("sha256", sha256);
            ControlMessage response = request(connection, ControlMessage.of(
                    type, json, ExitPayloadProtocol.fragment(payload, index)));
            boolean written = JsonUtil.getBoolean(response.json(), "written", false);
            boolean accepted = JsonUtil.getBoolean(
                    response.json(), "accepted", written);
            if (response.type() != type || !accepted
                    || (index == count - 1 && !written)) {
                throw new IOException("退出事务分片应答失败: " + type
                        + " index=" + index);
            }
        }
    }

    private static ControlMessage request(ControlConnection connection,
                                          ControlMessage message) throws Exception {
        return connection.request(message).get(
                Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    }

    private static void requireBoolean(ControlMessage response, MessageType type,
                                       String field) throws IOException {
        if (response.type() != type
                || !JsonUtil.getBoolean(response.json(), field, false)) {
            throw new IOException("退出事务应答失败: " + type + "/" + field);
        }
    }

    private static JsonObject idJson(UUID shutdownId) {
        JsonObject json = new JsonObject();
        json.addProperty("shutdownId", shutdownId.toString());
        return json;
    }
}
