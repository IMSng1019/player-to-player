package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * 源端冻结后，把最终完整 NBT 同时交给中心。接管者只持有本次连接的快速读取缓存，
 * 重启后使用中心已提交的版本，绝不从本机旧事务目录重放未经授权的区块或玩家文件。
 * 每个键的分片逐片确认，不同键共用有界窗口。等待网络发生在预同步线程，不占用游戏主线程。
 */
final class PresyncCheckpoint {
    // 小区块允许连续提交五批，避免每 16 格串行等待一个公网往返。
    // 大记录仍受下方 8 MiB 字节窗口约束，每个键的分片必须逐一确认。
    private static final int MAX_IN_FLIGHT = 160;
    private static final int MAX_BUFFERED_BYTES = 8 * 1024 * 1024;

    private record Pending(int bytes, CompletableFuture<Void> accepted) { }
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private final Set<String> chunks = new HashSet<>();
    private final String mergeId;
    private final Function<ControlMessage, CompletableFuture<ControlMessage>> request;
    private int bufferedBytes;

    PresyncCheckpoint(String mergeId, Function<ControlMessage, CompletableFuture<ControlMessage>> request) {
        this.mergeId = mergeId;
        this.request = request;
    }

    void stageChunk(ChunkKey key, byte[] gzip) throws Exception {
        stage(key.asString(), false, gzip);
    }

    /** B 的初始快照里可能有已卸载的旧区块。A 必须在报 switched 前确认玩家落点随最终态提交。 */
    byte[] stagePlayer(String key, CompoundTag tag) throws Exception {
        PlayerStateNbt.verifyIdentity(tag, UUID.fromString(key));
        ChunkKey anchor = PlayerStateNbt.anchor(tag);
        if (!chunks.contains(anchor.asString()))
            throw new IOException("迁移玩家所在区块不在最终检查点中: " + anchor);
        byte[] gzip = PlayerStateNbt.encode(tag);
        stage(key, true, gzip);
        return gzip;
    }

    private void stage(String key, boolean player, byte[] gzip) throws Exception {
        if (gzip == null || gzip.length == 0 || gzip.length > PresyncProtocol.MAX_RECORD_BYTES)
            throw new IOException("合并检查点压缩数据无效: " + key);
        if (!player && !chunks.add(key)) throw new IOException("重复的合并检查点区块: " + key);
        while (!pending.isEmpty() && (pending.size() >= MAX_IN_FLIGHT
                || bufferedBytes + gzip.length > MAX_BUFFERED_BYTES))
            awaitOne();

        JsonObject header = new JsonObject();
        header.addProperty("mergeId", mergeId);
        header.addProperty("kind", player ? "player" : "chunk");
        header.addProperty("key", key);
        header.addProperty("totalBytes", gzip.length);
        header.addProperty("sha256", Sha256.hex(gzip));
        CompletableFuture<Void> accepted = CompletableFuture.completedFuture(null);
        int count = ExitPayloadProtocol.fragmentCount(gzip.length);
        for (int part = 0; part < count; part++) {
            int index = part;
            accepted = accepted.thenCompose(ignored -> {
                JsonObject json = header.deepCopy();
                json.addProperty("part", index);
                return request.apply(ControlMessage.of(MessageType.MERGE_CHECKPOINT, json,
                        ExitPayloadProtocol.fragment(gzip, index)));
            }).thenAccept(reply -> {
                if (reply.type() != MessageType.MERGE_CHECKPOINT
                        || !JsonUtil.getBoolean(reply.json(), "accepted", false))
                    throw new IllegalStateException("中心拒绝合并检查点: " + key + " 分片 " + index);
            });
        }
        pending.addLast(new Pending(gzip.length, accepted));
        bufferedBytes += gzip.length;
    }

    private void awaitOne() throws Exception {
        Pending first = pending.removeFirst();
        first.accepted.get(60, TimeUnit.SECONDS);
        bufferedBytes -= first.bytes;
    }

    /** 暂存确认只允许向 B 发送 TAIL_DONE，最终决定仍须等待中心 MERGE_COMMIT。 */
    int finish() throws Exception {
        while (!pending.isEmpty()) awaitOne();
        return chunks.size();
    }
}
