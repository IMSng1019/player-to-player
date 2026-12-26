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
    private static final int MAX_DRAFT_BYTES = 32 * 1024 * 1024;
    private static final int MAX_DRAFT_CHUNKS = 8192;

    private record Pending(int bytes, CompletableFuture<Void> accepted) { }
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private final Set<String> chunks = new HashSet<>();
    private final String mergeId;
    private final Function<ControlMessage, CompletableFuture<ControlMessage>> request;
    private int bufferedBytes;
    // 只记已收到中心确认的内容摘要，不在发送端长时间保留两份压缩快照。
    private final java.util.Map<String, String> drafts = new java.util.concurrent.ConcurrentHashMap<>();
    private int draftBytes;
    private int draftCount;
    private final java.util.concurrent.atomic.AtomicInteger reused = new java.util.concurrent.atomic.AtomicInteger();

    PresyncCheckpoint(String mergeId, Function<ControlMessage, CompletableFuture<ControlMessage>> request) {
        this.mergeId = mergeId;
        this.request = request;
    }

    void stageChunk(ChunkKey key, byte[] gzip) throws Exception {
        stageChunk(key, gzip, null, null, null);
    }

    /** 初始快照只发送一次，不对大列分片。预存失败不会使正常的全量交接失败。 */
    void preview(ChunkKey key, byte[] content, String digest) throws Exception {
        if (content.length > ExitPayloadProtocol.FRAGMENT_BYTES || draftCount >= MAX_DRAFT_CHUNKS
                || draftBytes + content.length > MAX_DRAFT_BYTES) return;
        reserve(content.length);
        String name = key.asString();
        JsonObject header = header("draft", name, content.length, digest);
        header.addProperty("part", 0);
        draftBytes += content.length;
        ++draftCount;
        var accepted = request.apply(ControlMessage.of(MessageType.MERGE_CHECKPOINT, header, content))
                .handle((reply, error) -> {
                    if (error == null && accepted(reply)) drafts.put(name, digest);
                    return (Void) null;
                });
        pending.addLast(new Pending(content.length, accepted));
        bufferedBytes += content.length;
    }

    void stageChunk(ChunkKey key, byte[] gzip, String contentDigest, Long stamp, Long inhabited) throws Exception {
        String name = key.asString();
        boolean known = contentDigest != null && contentDigest.equals(drafts.remove(name));
        stage(name, false, gzip, known ? contentDigest : null, stamp, inhabited);
    }

    int reused() { return reused.get(); }

    /** B 的初始快照里可能有已卸载的旧区块。A 必须在报 switched 前确认玩家落点随最终态提交。 */
    byte[] stagePlayer(String key, CompoundTag tag) throws Exception {
        var anchor = PlayerStateNbt.requiredAnchor(tag, UUID.fromString(key));
        if (anchor.isPresent() && !chunks.contains(anchor.get().asString()))
            throw new IOException("迁移玩家所在区块不在最终检查点中: " + anchor.get());
        byte[] gzip = PlayerStateNbt.encode(tag);
        stage(key, true, gzip, null, null, null);
        return gzip;
    }

    private void reserve(int size) throws Exception {
        while (!pending.isEmpty() && (pending.size() >= MAX_IN_FLIGHT
                || bufferedBytes + size > MAX_BUFFERED_BYTES)) awaitOne();
    }

    private JsonObject header(String kind, String key, int size, String digest) {
        JsonObject header = new JsonObject();
        header.addProperty("mergeId", mergeId);
        header.addProperty("kind", kind);
        header.addProperty("key", key);
        header.addProperty("totalBytes", size);
        header.addProperty("sha256", digest);
        return header;
    }

    private static boolean accepted(ControlMessage reply) {
        return reply != null && reply.type() == MessageType.MERGE_CHECKPOINT
                && JsonUtil.getBoolean(reply.json(), "accepted", false);
    }

    private void stage(String key, boolean player, byte[] gzip, String basis, Long stamp, Long inhabited)
            throws Exception {
        if (gzip == null || gzip.length == 0 || gzip.length > PresyncProtocol.MAX_RECORD_BYTES)
            throw new IOException("合并检查点压缩数据无效: " + key);
        if (!player && !chunks.add(key)) throw new IOException("重复的合并检查点区块: " + key);
        // 以回退所需的全量字节计费，不能因引用报文很小就在等待期间无限持有内存。
        reserve(gzip.length);
        JsonObject header = header(player ? "player" : "chunk", key, gzip.length, Sha256.hex(gzip));
        CompletableFuture<Void> submitted;
        if (basis == null) submitted = full(header, key, gzip);
        else {
            JsonObject reference = header.deepCopy();
            reference.addProperty("kind", "reference");
            reference.addProperty("basis", basis);
            if (stamp != null) reference.addProperty("lastUpdate", stamp);
            if (inhabited != null) reference.addProperty("inhabitedTime", inhabited);
            submitted = request.apply(ControlMessage.of(MessageType.MERGE_CHECKPOINT, reference))
                    .thenCompose(reply -> {
                        if (!accepted(reply)) return full(header, key, gzip);
                        reused.incrementAndGet();
                        return CompletableFuture.completedFuture(null);
                    });
        }
        pending.addLast(new Pending(gzip.length, submitted));
        bufferedBytes += gzip.length;
    }

    private CompletableFuture<Void> full(JsonObject header, String key, byte[] gzip) {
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
                if (!accepted(reply))
                    throw new IllegalStateException("中心拒绝合并检查点: " + key + " 分片 " + index);
            });
        }
        return accepted;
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
