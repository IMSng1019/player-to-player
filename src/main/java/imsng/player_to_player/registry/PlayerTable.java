package imsng.player_to_player.registry;

import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 玩家表（服务端，DESIGN.md 第 5 节）：玩家 UUID → 名字/维度/坐标/组/端级别。
 * <p>
 * 规范出处："玩家表：玩家的坐标信息 玩家所在的组客户端 主客户端和副客户端的等级情况"。
 * Phase 1 只做登记与查询（HELLO 登记、PLAYER_POS_UPDATE 刷新、断连移除）；
 * 跨组 tp 指令与消息路由（Phase 4）将基于本表寻址。
 * <p>
 * 线程模型：全部操作基于 ConcurrentHashMap 单键原子读写，任意线程可调，无外部锁。
 */
public final class PlayerTable {

    /** 玩家表中的一行（不可变；字段更新以整行替换实现）。 */
    public record PlayerEntry(
            UUID playerId,
            String playerName,
            String dimension,
            double x, double y, double z,
            UUID groupId,
            String role,
            boolean positionKnown) {

        /** 直接提供坐标的调用方已持有真实位置。只有握手占位行尚不能用于跨组传送。 */
        public PlayerEntry(UUID playerId, String playerName, String dimension,
                           double x, double y, double z, UUID groupId, String role) {
            this(playerId, playerName, dimension, x, y, z, groupId, role, true);
        }

        /** 序列化为 JSON（状态查询/调试指令用）。 */
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("playerId", playerId.toString());
            obj.addProperty("playerName", playerName);
            obj.addProperty("dimension", dimension);
            obj.addProperty("x", x);
            obj.addProperty("y", y);
            obj.addProperty("z", z);
            obj.addProperty("groupId", groupId != null ? groupId.toString() : "");
            obj.addProperty("role", role);
            obj.addProperty("positionKnown", positionKnown);
            return obj;
        }

        /** 从 JSON 反序列化（入站数据不可信：缺失字段取安全默认值）。 */
        public static PlayerEntry fromJson(UUID playerId, JsonObject obj) {
            UUID groupId = null;
            String rawGroup = JsonUtil.getString(obj, "groupId", "");
            if (!rawGroup.isEmpty()) {
                try {
                    groupId = UUID.fromString(rawGroup);
                } catch (IllegalArgumentException ignored) {
                    // 非法 groupId 按无组处理
                }
            }
            return new PlayerEntry(
                    playerId,
                    JsonUtil.getString(obj, "playerName", "?"),
                    JsonUtil.getString(obj, "dimension", "minecraft:overworld"),
                    getDouble(obj, "x"),
                    getDouble(obj, "y"),
                    getDouble(obj, "z"),
                    groupId,
                    JsonUtil.getString(obj, "role", "unassigned"),
                    JsonUtil.getBoolean(obj, "positionKnown", true)
                            && obj.has("x") && obj.has("y") && obj.has("z"));
        }

        private static double getDouble(JsonObject obj, String key) {
            var el = obj.get(key);
            return el != null && el.isJsonPrimitive() ? el.getAsDouble() : 0.0;
        }
    }

    /** 玩家 UUID → 表项。 */
    private final Map<UUID, PlayerEntry> players = new ConcurrentHashMap<>();

    /** 登记（或整行覆盖）玩家；参数为 null 时忽略（防御性）。 */
    public void put(PlayerEntry entry) {
        if (entry != null && entry.playerId() != null) {
            players.put(entry.playerId(), entry);
        }
    }

    /**
     * 声明一名玩家（HELLO 握手时调用）：新建行，或只刷新名字、保留既有位置/组/角色。
     * <p>
     * 这是本表<b>唯一的建行入口</b> —— {@link #updatePosition} 与
     * {@link #updateGroupRole} 都是 {@code computeIfPresent}，没有本方法表恒空
     * （2026-10-15 复查 G-09：玩家表从未被写入，三个特例全成死代码）。
     * 建行时的维度取主世界：真实维度由 1Hz 的 PLAYER_POS_UPDATE 在 1 秒内覆盖，
     * 首帧前显式标记位置未知，不能用坐标值判断，玩家确实可能在原点。
     */
    public void declare(UUID playerId, String playerName) {
        if (playerId == null) {
            return;
        }
        players.compute(playerId, (id, old) -> old == null
                ? new PlayerEntry(id, playerName != null ? playerName : "?",
                        "minecraft:overworld", 0.0, 0.0, 0.0, null, "unassigned", false)
                : new PlayerEntry(id, playerName != null ? playerName : old.playerName(),
                        old.dimension(), old.x(), old.y(), old.z(),
                        old.groupId(), old.role(), old.positionKnown()));
    }

    /** 查询玩家；不在表中返回 null。 */
    public PlayerEntry get(UUID playerId) {
        return playerId == null ? null : players.get(playerId);
    }

    /**
     * 按玩家名查询（Phase 4 指令路由：/tp、/msg 的目标解析"如同原版一样"基于
     * 玩家表）。大小写不敏感；在线玩家量级为几十到几百，线性扫描足够。
     */
    public PlayerEntry byName(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return null;
        }
        for (PlayerEntry entry : players.values()) {
            if (playerName.equalsIgnoreCase(entry.playerName())) {
                return entry;
            }
        }
        return null;
    }

    /** 移除玩家（断连清理）。 */
    public void remove(UUID playerId) {
        if (playerId != null) {
            players.remove(playerId);
        }
    }

    /** 更新玩家位置（PLAYER_POS_UPDATE；未登记的玩家忽略 —— 必须先经 HELLO 登记）。 */
    public void updatePosition(UUID playerId, String dimension, double x, double y, double z) {
        updatePosition(playerId, null, dimension, x, y, z);
    }

    /**
     * 网络上报须传入当前组。副端断开后组表要等耐久清理才摘成员，期间可能已完成下一次
     * HELLO，但新行还没有组。必须在同一次单键更新内校验，不能先查行再覆盖新登录。
     */
    public void updatePosition(UUID playerId, UUID expectedGroup, String dimension, double x, double y, double z) {
        if (playerId == null || dimension == null || dimension.isBlank()
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return;
        }
        players.computeIfPresent(playerId, (id, old) ->
                expectedGroup != null && !expectedGroup.equals(old.groupId()) ? old :
                        new PlayerEntry(id, old.playerName(), dimension, x, y, z, old.groupId(), old.role()));
    }

    /** 更新玩家的组与端级别（角色指派/合并/分离时）。 */
    public void updateGroupRole(UUID playerId, UUID groupId, String role) {
        if (playerId == null) {
            return;
        }
        players.computeIfPresent(playerId, (id, old) -> new PlayerEntry(
                id, old.playerName(), old.dimension(), old.x(), old.y(), old.z(), groupId, role, old.positionKnown()));
    }

    /** 当前表快照（防御性拷贝，状态展示/调试用）。 */
    public Map<UUID, PlayerEntry> snapshot() {
        return Map.copyOf(players);
    }

    /** 在线玩家数。 */
    public int size() {
        return players.size();
    }
}
