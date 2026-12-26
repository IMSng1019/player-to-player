package imsng.player_to_player.compute;

import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.registry.ChunkKey;

import java.util.List;
import java.util.UUID;

/**
 * 组端每隔数秒发送的诊断样本。延迟指到中心控制服的往返时间，不能当作对端游戏延迟。
 * 样本只能影响候选次序，不能授予权限或证明区块已写入。未知的耗时用 -1 表示。
 */
public record RuntimeLoad(int tickMicros, int pendingChunks, int rttMillis, int direct, int relayed,
                          boolean prewarmed, UUID groupId, boolean recoveryReady, boolean frozen,
                          int replicaChunks, long replicaBytes, boolean replication, List<ChunkKey> writes,
                          ReplicaPoint replicaPoint) {
    /** 只在本组诊断链路比对租约和进程，不用于选主、授予区块或确认落盘。 */
    public record ReplicaPoint(UUID lease, UUID instance, long sequence, boolean worker) {
        public ReplicaPoint {
            if (lease == null || instance == null || sequence <= 0) throw new IllegalArgumentException("无效的副本采样");
        }

        static ReplicaPoint parse(JsonObject json) {
            if (!(json.get("replicaPoint") instanceof JsonObject point)) return null;
            try {
                return new ReplicaPoint(UUID.fromString(JsonUtil.getString(point, "lease", "")),
                        UUID.fromString(JsonUtil.getString(point, "instance", "")),
                        JsonUtil.getLong(point, "sequence", 0), JsonUtil.getBoolean(point, "worker", false));
            } catch (IllegalArgumentException invalid) { return null; }
        }
    }

    public RuntimeLoad withPoint(ReplicaPoint point) {
        return new RuntimeLoad(tickMicros, pendingChunks, rttMillis, direct, relayed, prewarmed, groupId,
                recoveryReady, frozen, replicaChunks, replicaBytes, replication, writes, point);
    }

    public RuntimeLoad(int tickMicros, int pendingChunks, int rttMillis, int direct, int relayed,
                       boolean prewarmed, UUID groupId, boolean recoveryReady, boolean frozen,
                       int replicaChunks, long replicaBytes, boolean replication, List<ChunkKey> writes) {
        this(tickMicros, pendingChunks, rttMillis, direct, relayed, prewarmed, groupId,
                recoveryReady, frozen, replicaChunks, replicaBytes, replication, writes, null);
    }

    public RuntimeLoad(int tickMicros, int pendingChunks, int rttMillis, int direct, int relayed,
                       boolean prewarmed, UUID groupId, boolean recoveryReady, boolean frozen,
                       int replicaChunks, long replicaBytes, boolean replication) {
        this(tickMicros, pendingChunks, rttMillis, direct, relayed, prewarmed, groupId,
                recoveryReady, frozen, replicaChunks, replicaBytes, replication, List.of());
    }
    public RuntimeLoad(int tickMicros, int pendingChunks, int rttMillis, int direct, int relayed,
                       boolean prewarmed, UUID groupId, boolean recoveryReady, boolean frozen,
                       int replicaChunks, long replicaBytes) {
        this(tickMicros, pendingChunks, rttMillis, direct, relayed, prewarmed, groupId,
                recoveryReady, frozen, replicaChunks, replicaBytes, false);
    }
    public RuntimeLoad {
        tickMicros = Math.max(-1, Math.min(10_000_000, tickMicros));
        pendingChunks = Math.max(0, Math.min(1_000_000, pendingChunks));
        rttMillis = Math.max(-1, Math.min(60_000, rttMillis));
        direct = Math.max(0, Math.min(4096, direct));
        relayed = Math.max(0, Math.min(4096, relayed));
        if (groupId == null) recoveryReady = false;
        replicaChunks = Math.max(0, Math.min(1_000_000, replicaChunks));
        replicaBytes = Math.max(0, Math.min(1L << 32, replicaBytes));
        writes = writes == null ? List.of() : List.copyOf(writes.subList(0, Math.min(writes.size(), 24)));
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("tickMicros", tickMicros);
        json.addProperty("pendingChunks", pendingChunks);
        json.addProperty("rttMillis", rttMillis);
        json.addProperty("direct", direct);
        json.addProperty("relayed", relayed);
        json.addProperty("prewarmed", prewarmed);
        if (groupId != null) json.addProperty("groupId", groupId.toString());
        json.addProperty("recoveryReady", recoveryReady);
        json.addProperty("frozen", frozen);
        json.addProperty("replicaChunks", replicaChunks);
        json.addProperty("replicaBytes", replicaBytes);
        json.addProperty("replication", replication);
        if (replicaPoint != null) json.add("replicaPoint", JsonUtil.GSON.toJsonTree(replicaPoint));
        if (!writes.isEmpty()) {
            var keys = new com.google.gson.JsonArray();
            writes.forEach(key -> keys.add(key.asString()));
            json.add("writes", keys);
        }
        return json;
    }

    public static RuntimeLoad parse(JsonObject json) {
        UUID group = null;
        try {
            group = UUID.fromString(JsonUtil.getString(json, "groupId", ""));
        } catch (IllegalArgumentException ignored) { }
        return new RuntimeLoad(JsonUtil.getInt(json, "tickMicros", -1),
                JsonUtil.getInt(json, "pendingChunks", 0), JsonUtil.getInt(json, "rttMillis", -1),
                JsonUtil.getInt(json, "direct", 0), JsonUtil.getInt(json, "relayed", 0),
                JsonUtil.getBoolean(json, "prewarmed", false), group,
                JsonUtil.getBoolean(json, "recoveryReady", false), JsonUtil.getBoolean(json, "frozen", false),
                JsonUtil.getInt(json, "replicaChunks", 0), JsonUtil.getLong(json, "replicaBytes", 0),
                JsonUtil.getBoolean(json, "replication", false), readWrites(json), ReplicaPoint.parse(json));
    }

    /** 只传有限个坐标样本，不带 NBT。入站附加诊断非法时忽略，不能打断其余状态更新。 */
    public static List<ChunkKey> readWrites(JsonObject json) {
        if (!(json.get("writes") instanceof com.google.gson.JsonArray keys) || keys.size() > 24) return List.of();
        var result = new java.util.ArrayList<ChunkKey>(keys.size());
        for (var item : keys) {
            if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString() && item.getAsString().length() <= 320) {
                try { result.add(ChunkKey.parse(item.getAsString())); }
                catch (IllegalArgumentException ignored) { }
            }
        }
        return List.copyOf(result);
    }

    /**
     * 以单核分为基础，只对超出预算的实测负担扣分。低于 40 ms/tick、60 ms 控制 RTT、
     * 16 个待确认区块时保持原排序。封顶分别为 30%、15%、10%，无请求时不假定带宽。
     */
    long adjusted(long rank) {
        int tickCost = Math.min(30, Math.max(0, tickMicros - 40_000) / 1500);
        int linkCost = Math.min(15, Math.max(0, rttMillis - 60) / 10);
        int queueCost = Math.min(10, Math.max(0, pendingChunks - 16) / 16);
        int percent = 100 - tickCost - linkCost - queueCost;
        // 先除后乘，极端自报值也不允许令有符号排序反转。
        return rank / 100 * percent + rank % 100 * percent / 100;
    }
}
