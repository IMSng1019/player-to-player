package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.PlayerDirectory.Entry;
import imsng.player_to_player.group.PlayerDirectory.Snapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SessionMessagesTest {
    private final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
    private final Entry alice = new Entry(a, "Alice", a, true);
    private final Entry bob = new Entry(b, "Bob", b, true);
    private final Entry guest = new Entry(c, "Guest", a, false);
    private final SessionMessages messages = new SessionMessages();

    @Test void joiningAndLeavingServerAreAnnouncedOnceAcrossGroups() {
        Snapshot first = new Snapshot(a, List.of(alice, bob));
        messages.update(first, a);
        messages.update(first, a);
        assertEquals(List.of("Alice 加入了服务器"), texts(a), "初始名单只提示自己，不重播历史上线");
        messages.update(new Snapshot(a, List.of(alice, bob, guest)), a);
        assertEquals(List.of("Guest 加入了服务器"), texts(a));
        messages.update(new Snapshot(a, List.of(alice, guest)), a);
        assertEquals(List.of("Bob 退出了服务器"), texts(a));
        messages.update(new Snapshot(a, List.of(alice, bob, guest)), a);
        assertEquals(List.of("Bob 加入了服务器"), texts(a));
    }

    @Test void transfersOnlyNotifyAffectedGroupsAndDoNotAnnounceServerLogout() {
        var split = new Snapshot(a, List.of(alice, guest, bob));
        var merged = new Snapshot(a, List.of(alice, guest, new Entry(b, "Bob", a, false)));
        messages.update(split, a);
        texts(a);
        messages.update(merged, a);
        assertEquals(List.of("Bob 加入了当前组"), texts(a));
        messages.update(split, a);
        assertEquals(List.of("Bob 退出了当前组"), texts(a));
        messages.update(new Snapshot(a, List.of(alice, bob, new Entry(c, "Guest", b, false))), a);
        texts(a);
        messages.update(new Snapshot(a, List.of(alice, bob, new Entry(c, "Guest", c, true))), a);
        assertTrue(texts(a).isEmpty(), "不播报其他组内部的换组");
    }

    @Test void reloadDefersChatAndMovingObserverDoesNotReportStationaryPlayersAsMoving() {
        messages.update(new Snapshot(a, List.of(alice, guest, bob)), c);
        texts(a);
        messages.update(new Snapshot(b, List.of(alice, new Entry(c, "Guest", b, false), bob)), c);
        var chat = new JsonObject();
        chat.addProperty("playerUuid", a.toString());
        chat.addProperty("playerName", "Alice");
        chat.addProperty("text", "你好");
        messages.chat(chat);
        assertTrue(texts(a).isEmpty(), "旧组服尚未退出，不能提前消费新组消息");
        assertEquals(List.of("Guest 加入了当前组", "<Alice> 你好"), texts(b));
        assertTrue(texts(b).isEmpty());
        messages.chat(chat);
        messages.update(null, c);
        assertTrue(texts(b).isEmpty(), "真正退出控制会话时清空旧世界的消息");
    }

    private List<String> texts(UUID group) {
        return messages.drain(group).stream().map(SessionMessages.Line::text).toList();
    }
}
