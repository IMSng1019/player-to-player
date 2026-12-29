package imsng.player_to_player.server;

import com.google.gson.JsonArray;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import imsng.player_to_player.netproto.PlayerProfileWire;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 物理服移除原版玩家连接以后，权限下发仍必须携带该次认证的纹理及签名。 */
class PermissionRelayProfilesTest {
    @Test void joinAndDisconnectBurstSchedulesOnlyOnePendingDirectorySweep() {
        var main = new java.util.ArrayDeque<Runnable>();
        var relay = new PermissionRelay(null, new GroupTable(), main::add);
        for (int i = 0; i < 256; i++) relay.pushAll();
        assertEquals(1, main.size());
        main.remove().run();
        relay.pushAll();
        assertEquals(1, main.size(), "上轮已取快照，下一轮变化必须重新调度");
    }

    @Test void continuityMarkerFollowsTheLoginAcrossHostsButNotANewSession() throws Exception {
        UUID player = UUID.randomUUID();
        var build = PermissionRelay.class.getDeclaredMethod("buildMemberArray", List.class);
        build.setAccessible(true);
        var members = List.of(new PermissionRelay.MemberPermission(player, "Alice", 2));
        try {
            ConnectionIdentity.declare(player, "Alice", true);
            var first = ((JsonArray) build.invoke(null, members)).get(0).getAsJsonObject();
            assertTrue(first.has("playSession"), "本次控制登录必须有独立的游戏会话编号");
            var again = ((JsonArray) build.invoke(null, members)).get(0).getAsJsonObject();
            UUID marker = UUID.fromString(first.get("playSession").getAsString());
            assertNotEquals(player, marker);
            assertEquals(first, again);
            ConnectionIdentity.forget(player);
            assertFalse(((JsonArray) build.invoke(null, members)).get(0).getAsJsonObject().has("playSession"));
            ConnectionIdentity.declare(player, "Alice", true);
            var next = ((JsonArray) build.invoke(null, members)).get(0).getAsJsonObject();
            assertNotEquals(first.get("playSession"), next.get("playSession"));
        } finally {
            ConnectionIdentity.forget(player);
        }
    }

    @Test void permissionFramePreservesAuthenticatedPropertiesUntilControlSessionEnds() throws Exception {
        UUID playerId = UUID.randomUUID();
        GameProfile authenticated = new GameProfile(playerId, "Alice");
        authenticated.getProperties().put("textures", new Property("textures", "skin-value", "skin-signature"));
        PermissionRelay.rememberProfile(authenticated);
        authenticated.getProperties().clear();
        var build = PermissionRelay.class.getDeclaredMethod("buildMemberArray", List.class);
        build.setAccessible(true);
        try {
            var frame = (JsonArray) build.invoke(null, List.of(new PermissionRelay.MemberPermission(playerId, "Alice", 2)));
            GameProfile received = PlayerProfileWire.read(playerId, "Alice", frame.get(0).getAsJsonObject().get("properties"));
            Property texture = received.getProperties().get("textures").iterator().next();
            assertEquals("skin-value", texture.value());
            assertEquals("skin-signature", texture.signature());
            // UUID相同但名字不同不能借用旧认证资料。
            var renamed = (JsonArray) build.invoke(null, List.of(new PermissionRelay.MemberPermission(playerId, "Bob", 2)));
            assertTrue(renamed.get(0).getAsJsonObject().getAsJsonArray("properties").isEmpty());
        } finally {
            PermissionRelay.forgetProfile(playerId);
        }
        var forgotten = (JsonArray) build.invoke(null, List.of(new PermissionRelay.MemberPermission(playerId, "Alice", 2)));
        assertTrue(forgotten.get(0).getAsJsonObject().getAsJsonArray("properties").isEmpty());
    }
}
