package imsng.player_to_player.registry;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 计算端最近实际观察到的跨列访问。它只表达同组演算的需要，不持有区块票、不申请地形，
 * 也不携带可写数据。每次发送完整有界快照，丢包或断线后不会有丢失删除事件的问题。
 */
public record SimulationLinks(List<Edge> edges, boolean saturated, List<Endpoint> networks) {
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public SimulationLinks(List<Edge> edges, boolean saturated) {
        this(edges, saturated, List.of());
    }

    /** 设备只声明自己所在列和网络键摘要，不向对端泄露原始标识、完整 NBT 或其他成员。 */
    public record Endpoint(ChunkKey source, String network) {
        public Endpoint {
            Objects.requireNonNull(source);
            if (network == null || !DIGEST.matcher(network).matches())
                throw new IllegalArgumentException("设备网络摘要无效");
        }
    }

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
        if (networks.size() > LIMIT || new HashSet<>(networks).size() != networks.size())
            throw new IllegalArgumentException("设备网络成员超限或重复");
        edges = List.copyOf(edges);
        networks = List.copyOf(networks);
    }

    /**
     * 只在本组构造连通分量。每个网络选一个当前端点连接其余成员，k 个端点只需 k-1 条边。
     * 每次使用当前成员重建，原先作为中心的端点卸载后，其余成员仍然保持连通。
     */
    public List<Edge> connections() {
        if (networks.isEmpty()) return edges;
        var result = new ArrayList<>(edges);
        var first = new HashMap<String, ChunkKey>();
        for (var endpoint : networks) {
            var previous = first.putIfAbsent(endpoint.network(), endpoint.source());
            if (previous != null) result.add(new Edge(previous, endpoint.source()));
        }
        return result;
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
        if (!networks.isEmpty()) {
            var members = new JsonArray();
            for (Endpoint endpoint : networks) {
                var item = new JsonArray();
                item.add(endpoint.source().asString());
                item.add(endpoint.network());
                members.add(item);
            }
            body.add("networks", members);
        }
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
        var networks = new ArrayList<Endpoint>();
        if (body.has("networks")) {
            if (!(body.get("networks") instanceof JsonArray members) || members.size() > LIMIT)
                throw new IllegalArgumentException("设备网络成员清单无效");
            for (var value : members) {
                if (!(value instanceof JsonArray row) || row.size() != 2 || !row.get(1).isJsonPrimitive()
                        || !row.get(1).getAsJsonPrimitive().isString())
                    throw new IllegalArgumentException("设备网络成员格式错误");
                networks.add(new Endpoint(key(row.get(0)), row.get(1).getAsString()));
            }
        }
        return new SimulationLinks(edges, body.get("saturated").getAsBoolean(), networks);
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
