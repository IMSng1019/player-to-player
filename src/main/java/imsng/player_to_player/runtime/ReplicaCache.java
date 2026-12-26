package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.CheckpointNbt;
import imsng.player_to_player.group.ChunkUploadService;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;

/**
 * 一条正式中心连接私有的只读压缩副本。P2P 数据未获权威确认前绝不交给计算服加载。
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

    record Reuse(long replies, long hits, long bytes, long clockHits) { }

    /**
     * 每个计算进程单独统计收到响应的缓存提议。只在比对成功、确实恢复出载荷之后累计字节，
     * 拒绝和新版数据回退只进入分母，异常的摘要或坐标不计入有效响应。不会持有区块引用。
     */
    static final class Usage {
        private long replies, hits, bytes, clockHits;

        ControlMessage restore(Offer offered, ControlMessage reply) {
            var restored = offered.restore(reply);
            synchronized (this) {
                ++replies;
                if (restored != reply) {
                    ++hits;
                    if (reply.json().has("reuseClockBaseSha256")) {
                        ++clockHits;
                        // 重编码的压缩率可能不同。按中心实际省去的载荷长度计量。
                        bytes += reply.json().get("payloadBytes").getAsInt();
                    } else bytes += restored.binary().length;
                }
            }
            return restored;
        }

        synchronized Reuse snapshot() { return new Reuse(replies, hits, bytes, clockHits); }
    }

    static final class Offer {
        private final ChunkKey key;
        private final String digest;
        private final byte[] payload;
        private final String clockBase;
        private volatile boolean allowClock = true;

        Offer(ChunkKey key, byte[] bytes) {
            this.key = key;
            payload = bytes.clone();
            digest = Sha256.hex(payload);
            // 在备用流接收线程有界解码一次。只保留不可变压缩字节和摘要；无效、过大或
            // 缺失时间的列只提议原字节匹配，不让一次诊断解码中断整条备用链路。
            String comparable;
            try {
                comparable = CheckpointNbt.replicaBase(key, decode());
            } catch (IOException | RuntimeException unsupported) {
                comparable = null;
            }
            clockBase = comparable;
        }

        private CompoundTag decode() throws IOException {
            return NbtIo.readCompressed(new ByteArrayInputStream(payload),
                    NbtAccounter.create(CheckpointNbt.REPLICA_NBT_LIMIT));
        }

        void propose(JsonObject request) {
            request.addProperty("cachedSha256", digest);
            if (allowClock && clockBase != null) request.addProperty("cachedClockBaseSha256", clockBase);
        }

        private static long requiredLong(JsonObject json, String field) {
            var value = json.get(field);
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
                throw new IllegalArgumentException("区块时间应答缺少整数 " + field);
            return Long.parseLong(value.getAsString());
        }

        /** 请求对内容持有强引用，等待中心响应期间发生 LRU 淘汰也不能偷换为新快照。 */
        ControlMessage restore(ControlMessage reply) {
            JsonObject json = reply.json();
            boolean exact = json.has("reuseSha256"), clocks = json.has("reuseClockBaseSha256");
            if (reply.type() != MessageType.CHUNK_DATA || !exact && !clocks) return reply;
            if (exact == clocks || reply.binary().length != 0 || !JsonUtil.getBoolean(json, "exists", false)
                    || !key.equals(keyOf(json))) throw new IllegalArgumentException("中心确认的区块与本次请求不符");
            if (exact) {
                if (!digest.equals(JsonUtil.getString(json, "reuseSha256", "")))
                    throw new IllegalArgumentException("中心确认的压缩摘要不匹配");
                return ControlMessage.of(reply.type(), json, payload.clone());
            }
            if (clockBase == null || !clockBase.equals(JsonUtil.getString(json, "reuseClockBaseSha256", "")))
                throw new IllegalArgumentException("中心确认的区块内容摘要不匹配");
            try {
                long size = requiredLong(json, "payloadBytes");
                if (size <= 0 || size > Integer.MAX_VALUE) throw new IllegalArgumentException("无效的原载荷大小");
                // 按请求重新解码，不能原地改动还可被其他请求复用的副本。让计算进程读到完整
                // 的新 NBT，后续向下一名备用成员发送的也是修正后的完整列。
                CompoundTag tag = decode();
                tag.putLong("LastUpdate", requiredLong(json, "lastUpdate"));
                tag.putLong("InhabitedTime", requiredLong(json, "inhabitedTime"));
                byte[] restored = ChunkUploadService.compress(tag);
                if (restored == null) throw new IOException("修正时间后重新压缩失败");
                return ControlMessage.of(reply.type(), json, restored);
            } catch (IOException | RuntimeException failure) {
                // 让原有区块重试走完整回源，避免同一份本地数据反复触发重编码失败。
                allowClock = false;
                throw new IllegalArgumentException("无法复用区块时间应答", failure);
            }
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
            if (hit != null) hit.propose(request.json());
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
