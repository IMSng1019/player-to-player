package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 当前物理服的在线目录，供命令补全、Tab 双栏和会话进退提示使用。
 * 不向本组注入虚假的 ServerPlayer/PlayerInfo，也不扩大选择器实际执行的世界范围；
 * 跨组命令仍交由权威服务端按玩家表路由。控制连接换代/断开时必须清空。
 */
public final class PlayerDirectory {
    public record Entry(UUID playerId, String name, UUID groupId, boolean primary) { }

    /** 同一帧同时决定左右栏；组内主客户端排在首位，名称排序不受服务端集合遍历顺序影响。 */
    public record Snapshot(UUID groupId, List<Entry> players) {
        public Snapshot {
            players = players.stream().sorted(Comparator.comparing(Entry::groupId)
                    .thenComparing(Entry::primary, Comparator.reverseOrder())
                    .thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Entry::playerId)).toList();
        }

        public List<Entry> groupPlayers() {
            return players.stream().filter(entry -> groupId.equals(entry.groupId())).toList();
        }
    }

    private record State(List<String> names, Snapshot snapshot) { }
    private static final State EMPTY = new State(List.of(), null);
    public static final PlayerDirectory SESSION = new PlayerDirectory();
    private volatile State state = EMPTY;
    private volatile Consumer<Snapshot> listener = ignored -> { };

    /** 旧中心不带分组字段时返回 null，原版列表仍可照常显示。 */
    public Snapshot snapshot() { return state.snapshot(); }

    /** 由游戏客户端注册，回调在控制连接的接收线程执行，不能阻塞或直接调用游戏界面。 */
    public void setListener(Consumer<Snapshot> listener) { this.listener = listener; }

    /** 缺省字段表示旧版发送方；空数组则明确表示全局名单已空。 */
    public void update(JsonObject json) {
        if (!json.has("onlinePlayers") || !json.get("onlinePlayers").isJsonArray()) return;
        TreeSet<String> next = new TreeSet<>();
        var rows = json.getAsJsonArray("onlinePlayers");
        UUID groupId = uuid(json, "groupId");
        List<Entry> players = new ArrayList<>();
        var seen = new HashSet<UUID>();
        for (var value : rows) {
            if (!value.isJsonObject()) continue;
            JsonObject row = value.getAsJsonObject();
            String name = JsonUtil.getString(row, "name", "");
            if (!name.matches("[A-Za-z0-9_]{1,16}")) continue;
            next.add(name);
            UUID player = uuid(row, "uuid");
            UUID group = uuid(row, "groupId");
            var primary = row.get("primary");
            if (player != null && group != null && seen.add(player) && primary != null
                    && primary.isJsonPrimitive() && primary.getAsJsonPrimitive().isBoolean()) {
                players.add(new Entry(player, name, group, primary.getAsBoolean()));
            }
        }
        // 不能用残缺的分组信息比较上下线，否则旧格式或损坏的行会被误报为退服。
        Snapshot snapshot = groupId != null && !players.isEmpty() && players.size() == rows.size()
                ? new Snapshot(groupId, players) : null;
        state = new State(List.copyOf(next), snapshot);
        listener.accept(snapshot);
    }

    private static UUID uuid(JsonObject row, String key) {
        String value = JsonUtil.getString(row, key, "");
        if (value.length() != 36) return null;
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** 保留原版/其他模组提供的本地候选，新增远端名字后稳定排序并去重。 */
    public List<String> namesIncluding(Collection<String> vanilla) {
        TreeSet<String> combined = new TreeSet<>(vanilla);
        combined.addAll(state.names());
        return List.copyOf(combined);
    }

    public void reset() {
        state = EMPTY;
        listener.accept(null);
    }
}
