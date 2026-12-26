package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;

import java.util.LinkedHashMap;

/**
 * 一条正式中心连接私有的只读压缩副本。P2P 数据未获权威确认前绝不交给 Minecraft。
 * 申请区块必须照常经过中心；只有中心逐坐标核对当前 WAL 摘要并同意复用才节省下载。
 * 副本不落盘，不保存玩家文件，整个世界切换时释放。
 */
final class ReplicaCache {
    static final int MAX_ENTRY = 1024 * 1024;
    private static final int MAX_KEYS = 4096;
    private final LinkedHashMap<ChunkKey, Offer> data = new LinkedHashMap<>(32, 0.75f, true);
    private final long capacity;
    private long bytes;

    ReplicaCache(long capacity) { this.capacity = capacity; }

    record Reuse(long replies, long hits, long bytes) { }

    /**
     * 每个计算进程单独统计收到响应的缓存提议。只在比对成功、确实恢复出载荷之后累计字节，
     * 拒绝和新版数据回退只进入分母，异常的摘要或坐标不计入有效响应。不会持有区块引用。
     */
    static final class Usage {
        private long replies, hits, bytes;

        ControlMessage restore(Offer offered, ControlMessage reply) {
            var restored = offered.restore(reply);
            synchronized (this) {
                ++replies;
                if (restored != reply) {
                    ++hits;
                    bytes += restored.binary().length;
                }
            }
            return restored;
        }

        synchronized Reuse snapshot() { return new Reuse(replies, hits, bytes); }
    }

    static final class Offer {
        private final ChunkKey key;
        private final String digest;
        private final byte[] payload;

        Offer(ChunkKey key, byte[] bytes) {
            this.key = key;
            payload = bytes.clone();
            digest = Sha256.hex(payload);
        }

        /** 请求对内容持有强引用，等待中心响应期间发生 LRU 淘汰也不能偷换为新快照。 */
        ControlMessage restore(ControlMessage reply) {
            JsonObject json = reply.json();
            if (reply.type() != MessageType.CHUNK_DATA || !json.has("reuseSha256")) return reply;
            if (reply.binary().length != 0 || !JsonUtil.getBoolean(json, "exists", false)
                    || !key.equals(keyOf(json)) || !digest.equals(JsonUtil.getString(json, "reuseSha256", "")))
                throw new IllegalArgumentException("中心确认的区块或摘要与本次请求不符");
            return ControlMessage.of(reply.type(), json, payload.clone());
        }
    }

    static ChunkKey keyOf(JsonObject json) {
        if (!json.has("x") || !json.has("z") || !json.has("dimension"))
            throw new IllegalArgumentException("缺少副本坐标");
        return new ChunkKey(json.get("dimension").getAsString(), json.get("x").getAsInt(), json.get("z").getAsInt());
    }

    void put(ChunkKey key, byte[] value) {
        if (value.length == 0 || value.length > MAX_ENTRY || value.length > capacity) return;
        Offer item = new Offer(key, value);
        synchronized (data) {
            Offer old = data.put(key, item);
            if (old != null) bytes -= old.payload.length;
            bytes += value.length;
            var entries = data.values().iterator();
            while (bytes > capacity || data.size() > MAX_KEYS) {
                bytes -= entries.next().payload.length;
                entries.remove();
            }
        }
    }

    Offer offer(ControlMessage request) {
        if (request.type() != MessageType.CHUNK_DATA_REQUEST) return null;
        synchronized (data) {
            Offer hit = data.get(keyOf(request.json()));
            if (hit != null) request.json().addProperty("cachedSha256", hit.digest);
            return hit;
        }
    }

    StandbyMirror.ReplicaStats stats() {
        synchronized (data) { return new StandbyMirror.ReplicaStats(data.size(), bytes); }
    }

    int size() { synchronized (data) { return data.size(); } }
    long bytes() { synchronized (data) { return bytes; } }
    void clear() { synchronized (data) { data.clear(); bytes = 0; } }
}
