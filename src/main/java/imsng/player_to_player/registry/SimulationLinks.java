package imsng.player_to_player.registry;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * 计算端最近实际观察到的跨列访问。它只表达同组演算的需要，不持有区块票、不申请地形，
 * 也不携带可写数据。每次发送完整有界快照，丢包或断线后不会有丢失删除事件的问题。
 */
public record SimulationLinks(List<Edge> edges, boolean saturated) {
    public static final int LIMIT = 512;
    public static final SimulationLinks EMPTY = new SimulationLinks(List.of(), false);

    public record Edge(ChunkKey source, ChunkKey target) {
        public Edge {
            if (source == null || target == null || source.equals(target))
                throw new IllegalArgumentException("依赖需要两个不同的区块");
        }

        public MergeContact contact() {
            return new MergeContact(target, target, source);
        }

        /** 分离排空覆盖预约四邻，任意一端被带走时都必须核对另一端。 */
        public boolean crosses(List<SplitRegion> regions) {
            return regions.stream().anyMatch(region -> region.protects(source))
                    != regions.stream().anyMatch(region -> region.protects(target));
        }
    }

    public SimulationLinks {
        if (edges.size() > LIMIT || new HashSet<>(edges).size() != edges.size())
            throw new IllegalArgumentException("计算依赖数量超限或重复");
        edges = List.copyOf(edges);
    }

    public JsonObject encode() {
        var body = new JsonObject();
        body.addProperty("saturated", saturated);
        var rows = new JsonArray();
        for (Edge edge : edges) {
            JsonArray row = new JsonArray();
            row.add(edge.source().asString());
            row.add(edge.target().asString());
            rows.add(row);
        }
        body.add("links", rows);
        return body;
    }

    public static SimulationLinks decode(JsonObject body) {
        if (!(body.get("links") instanceof JsonArray rows) || rows.size() > LIMIT
                || !body.has("saturated") || !body.get("saturated").isJsonPrimitive()
                || !body.getAsJsonPrimitive("saturated").isBoolean())
            throw new IllegalArgumentException("计算依赖清单无效");
        var edges = new ArrayList<Edge>(rows.size());
        for (var value : rows) {
            if (!(value instanceof JsonArray row) || row.size() != 2)
                throw new IllegalArgumentException("计算依赖端点缺失");
            edges.add(new Edge(key(row.get(0)), key(row.get(1))));
        }
        return new SimulationLinks(edges, body.get("saturated").getAsBoolean());
    }

    /** 日志等旧接口接受非标准写法。网络上的新字段只允许规范维度和精确整数，防止同列多名。 */
    static ChunkKey key(JsonElement item) {
        if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()
                || item.getAsString().length() > ChunkKey.MAX_DIMENSION_BYTES + 24)
            throw new IllegalArgumentException("无效的依赖坐标");
        String text = item.getAsString();
        ChunkKey key = ChunkKey.parse(text);
        JsonObject check = new JsonObject();
        check.addProperty("dimension", key.dimension());
        ChunkKey.readDimension(check);
        if (!text.equals(key.asString())) throw new IllegalArgumentException("计算依赖坐标必须采用规范格式");
        return key;
    }
}
