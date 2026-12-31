package imsng.player_to_player.registry;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 普通加载冲突中 requested 是原版正在等的区块，blocker 是其本身或四邻。
 * 设备依赖中 dependencyFrom 是源列，另外两项都指向实际目标。两类证据独立复核，
 * 不能靠填入远端坐标跳过真实申请或同组设备观察。
 */
public record MergeContact(ChunkKey requested, ChunkKey blocker, ChunkKey dependencyFrom, String network) {
    public MergeContact(ChunkKey requested, ChunkKey blocker, ChunkKey dependencyFrom) {
        this(requested, blocker, dependencyFrom, null);
    }

    public MergeContact {
        if (network != null) {
            if (dependencyFrom == null || !requested.equals(blocker) || requested.equals(dependencyFrom))
                throw new IllegalArgumentException("网络复核必须提供两个不同的真实端点");
            new SimulationLinks.Endpoint(dependencyFrom, network);
        }
    }

    /** 同一笔网络合并必须让两端分别确认自己观察到的本地成员。 */
    public MergeContact reverseNetwork() {
        if (network == null) throw new IllegalStateException("普通加载申请没有反向网络端点");
        return new MergeContact(dependencyFrom, dependencyFrom, requested, network);
    }

    public MergeContact(ChunkKey requested, ChunkKey blocker) {
        this(requested, blocker, null);
    }

    public static final int MAX_CONTACTS = 64;
    static final int MAX_KEY_LENGTH = 1024;

    public JsonObject toJson() {
        JsonObject result = new JsonObject();
        result.addProperty("requestedChunk", requested.asString());
        result.addProperty("blockingChunk", blocker.asString());
        if (dependencyFrom != null) result.addProperty("dependencyFrom", dependencyFrom.asString());
        if (network != null) result.addProperty("network", network);
        return result;
    }

    /** 早期 v11 客户端把申请格写在 blockingChunk 中，真正的阻塞格由中心拒绝记录补齐。 */
    public static MergeContact fromRequest(JsonObject request) {
        if (request.has("network") && (!request.has("dependencyFrom")
                || !request.get("network").isJsonPrimitive() || !request.getAsJsonPrimitive("network").isString()))
            throw new IllegalArgumentException("缺少网络复核的源列或摘要");
        if (request.has("dependencyFrom")) {
            // 依赖只能指向确切的目标占用者，不能把相邻缓冲列当成远端机器。中心另查端点及组代次。
            var edge = new SimulationLinks.Edge(SimulationLinks.key(request.get("dependencyFrom")),
                    SimulationLinks.key(request.get("requestedChunk")));
            if (!edge.target().equals(SimulationLinks.key(request.get("blockingChunk"))))
                throw new IllegalArgumentException("计算依赖目标与持有列不一致");
            if (request.has("network")) return new MergeContact(edge.target(), edge.target(),
                    edge.source(), request.get("network").getAsString());
            return edge.contact();
        }
        ChunkKey blocked = key(request, "blockingChunk");
        if (!request.has("requestedChunk")) return new MergeContact(blocked, null);
        ChunkKey requested = key(request, "requestedChunk");
        if (!requested.equals(blocked) && !requested.neighbors4().contains(blocked)) {
            throw new IllegalArgumentException("阻塞格不在申请格及东西南北四邻中");
        }
        return new MergeContact(requested, blocked);
    }

    private static ChunkKey key(JsonObject json, String field) {
        String raw = JsonUtil.getString(json, field, "");
        if (raw.length() > MAX_KEY_LENGTH) throw new IllegalArgumentException("合并区块键过长");
        return ChunkKey.parse(raw);
    }

    public static JsonArray encode(Map<ChunkKey, ChunkKey> pairs) {
        JsonArray contacts = new JsonArray();
        for (var pair : pairs.entrySet()) {
            if (contacts.size() == MAX_CONTACTS) break;
            contacts.add(new MergeContact(pair.getKey(), pair.getValue()).toJson());
        }
        return contacts;
    }

    /** 复核只接受完整的两格信息，不允许将残缺的复核包当成旧版申请。 */
    public static List<MergeContact> decode(JsonObject response) {
        if (!response.has("contacts") || !response.get("contacts").isJsonArray()) {
            throw new IllegalArgumentException("缺少待复查区块");
        }
        JsonArray array = response.getAsJsonArray("contacts");
        if (array.size() > MAX_CONTACTS) throw new IllegalArgumentException("待复查区块过多");
        List<MergeContact> contacts = new ArrayList<>(array.size());
        for (var item : array) {
            if (!item.isJsonObject() || !item.getAsJsonObject().has("requestedChunk")) {
                throw new IllegalArgumentException("无效的待复查区块");
            }
            contacts.add(fromRequest(item.getAsJsonObject()));
        }
        return contacts;
    }
}
