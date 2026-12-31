package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.PlayerDirectory.Entry;
import imsng.player_to_player.group.PlayerDirectory.Snapshot;
import imsng.player_to_player.util.JsonUtil;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 按控制会话保存进退提示和跨组公聊。切换计算服时游戏连接会重建，期间的消息等新组登录后再展示。
 * 目录与聊天都从控制连接按序入队，客户端线程取出后再调用游戏界面，锁内不访问 Minecraft。
 */
public final class SessionMessages {
    public static final SessionMessages SESSION = new SessionMessages();
    /** sender 只在公聊中出现，供客户端执行原版屏蔽与聊天可见性检查。 */
    public record Line(UUID sender, String text) { }

    private final ArrayDeque<Line> pending = new ArrayDeque<>();
    private Map<UUID, Entry> previous = Map.of();
    private UUID group;

    /** 用中心的完整 UUID 名单判定上下线，只为持续在线且换组的玩家生成组内通知。 */
    public synchronized void update(Snapshot snapshot, UUID viewer) {
        if (snapshot == null) {
            previous = Map.of();
            group = null;
            pending.clear();
            return;
        }
        Map<UUID, Entry> next = new LinkedHashMap<>();
        for (Entry row : snapshot.players()) next.put(row.playerId(), row);
        Entry self = next.get(viewer);
        if (self == null || !self.groupId().equals(snapshot.groupId())) return;
        if (group == null) {
            // 初次收到基线时仅自己刚登录，其他玩家可能已经在线很久。
            notice(self, "加入了服务器");
        } else {
            for (Entry old : previous.values()) {
                if (!next.containsKey(old.playerId())) notice(old, "退出了服务器");
            }
            for (Entry row : next.values()) {
                Entry old = previous.get(row.playerId());
                if (old == null) {
                    notice(row, "加入了服务器");
                } else if (!old.groupId().equals(row.groupId())) {
                    // 自己转组时不要把留守原组的人报成退出，也不要把新组原有的人报成加入。
                    if (row.groupId().equals(snapshot.groupId())) notice(row, "加入了当前组");
                    else if (group.equals(snapshot.groupId()) && old.groupId().equals(group)) {
                        notice(row, "退出了当前组");
                    }
                }
            }
        }
        previous = next;
        group = snapshot.groupId();
    }

    private void notice(Entry entry, String action) {
        enqueue(new Line(null, entry.name() + " " + action));
    }

    /** 与组切换提示一起等到游戏连接就绪。只显示纯文本，不解析点击事件或执行任何指令。 */
    public synchronized void commandFeedback(JsonObject json, UUID viewer) {
        if (viewer == null || !viewer.toString().equals(JsonUtil.getString(json, "feedbackTo", ""))) return;
        String text = JsonUtil.getString(json, "message", "");
        if (!text.isBlank() && text.length() <= CommandFeedback.MAX_CHARS) enqueue(new Line(null, text));
    }

    public synchronized void chat(JsonObject json) {
        String text = JsonUtil.getString(json, "text", "");
        String name = JsonUtil.getString(json, "playerName", "");
        if (text.isBlank() || text.length() > 1024 || !name.matches("[A-Za-z0-9_]{1,16}")) return;
        try {
            UUID sender = UUID.fromString(JsonUtil.getString(json, "playerUuid", ""));
            enqueue(new Line(sender, "<" + name + "> " + text));
        } catch (IllegalArgumentException ignored) {
            // 缺失真实档案标识时不能可靠应用玩家的屏蔽设置。
        }
    }

    private void enqueue(Line line) {
        // 与原版聊天记录的容量相同，限制长时间重载期间的积压。
        if (pending.size() == 100) pending.removeFirst();
        pending.addLast(line);
    }

    public synchronized List<Line> drain(UUID joinedGroup) {
        if (pending.isEmpty() || group == null || !group.equals(joinedGroup)) return List.of();
        List<Line> result = List.copyOf(pending);
        pending.clear();
        return result;
    }
}
