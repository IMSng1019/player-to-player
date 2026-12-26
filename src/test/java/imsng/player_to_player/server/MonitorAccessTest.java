package imsng.player_to_player.server;

import com.mojang.authlib.GameProfile;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MonitorAccessTest {
    private final AtomicLong now = new AtomicLong();
    private final MonitorAccess<Object> access = new MonitorAccess<>(now::get);
    private final UUID id = UUID.randomUUID(), nonce = UUID.randomUUID();
    private final GameProfile profile = new GameProfile(id, "Operator");
    private final Object control = new Object();

    @Test
    void eitherArrivalOrderBindsOnlyOneLiveConnectionAndRequiresTheActualOp() {
        access.control(control, id, "Operator", nonce);
        assertNull(access.profile(control));
        access.play(profile, nonce, true);
        assertEquals(id, access.profile(control).getId());
        assertFalse(access.allowed(control, player -> 1));
        assertTrue(access.allowed(control, player -> 2));
        assertFalse(access.allowed(control, player -> 0), "撤销管理员权限后下一次刷新立即拒绝");
        var other = new Object();
        access.control(other, id, "Operator", nonce);
        assertNull(access.profile(other));
        access.forget(control);
        assertNull(access.profile(control));
        var fresh = UUID.randomUUID();
        access.play(profile, fresh, true);
        access.control(other, id, "Operator", fresh);
        assertNotNull(access.profile(other));
        access.clear();
        assertNull(access.profile(other));
    }

    @Test
    void ttlIdentityAndDisconnectFenceProtectTheLoginBinding() {
        access.play(profile, nonce, true);
        now.addAndGet(TimeUnit.SECONDS.toNanos(91));
        access.control(control, id, "Operator", nonce);
        assertNull(access.profile(control));
        var second = UUID.randomUUID();
        access.control(control, id, "Operator", second);
        access.forget(control);
        access.play(profile, second, true);
        assertNull(access.profile(control));
        var wrong = UUID.randomUUID();
        access.play(profile, wrong, true);
        access.control(control, UUID.randomUUID(), "Operator", wrong);
        assertNull(access.profile(control));
        var missing = UUID.randomUUID();
        access.play(profile, missing, true);
        access.control(control, id, "Different", missing);
        assertNull(access.profile(control));
    }

    @Test
    void offlineUsesThePhysicalServerProfileForPermissions() {
        var local = new GameProfile(ConnectionIdentity.offlineUuid("Operator"), "Operator");
        access.play(local, nonce, false);
        access.control(control, id, "Operator", nonce);
        assertEquals(local.getId(), access.profile(control).getId());
        assertFalse(access.allowed(control, player -> player.getId().equals(id) ? 4 : 0));
    }
}
