package imsng.player_to_player.registry;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 一次真实加载冲突涉及两格。requested 是原版正在等的区块，blocker 是其本身或四邻。
 * 网络字段只作候选索引，中心还须在注册表内检查本次申请被拒的证据和当前持有者。
 */
public record MergeContact(ChunkKey requested, ChunkKey blocker) {
    public static final int MAX_CONTACTS = 64;
    static final int MAX_KEY_LENGTH = 1024;

    public JsonObject toJson() {
        JsonObject result = new JsonObject();
        result.addProperty("requestedChunk", requested.asString());
        result.addProperty("blockingChunk", blocker.asString());
        return result;
    }

    /** 早期 v11 客户端把申请格写在 blockingChunk 中，真正的阻塞格由中心拒绝记录补齐。 */
    public static MergeContact fromRequest(JsonObject request) {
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
