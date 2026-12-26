package imsng.player_to_player.server;

import com.mojang.authlib.GameProfile;
import imsng.player_to_player.netproto.ControlConnection;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.ToIntFunction;

/**
 * 将物理服原版 PLAY 连接与本次 HELLO 配对。单靠控制帧中的名字和 UUID 不能读取全服状态。
 * 两种连接都可以先到，配对只使用一次，控制连接被替换后不得继承。实际权限每次由
 * Minecraft 服务器主线程从物理服登录档案重新计算，不信任客户端的权限或组内转发。
 */
final class MonitorAccess<C> {
    static final MonitorAccess<ControlConnection> SERVER = new MonitorAccess<>(System::nanoTime);
    private static final long TTL = TimeUnit.SECONDS.toNanos(90);
    private static final int MAX_PENDING = 2048;
    private final LongSupplier clock;
    private final Map<UUID, Pair<C>> pending = new LinkedHashMap<>();
    private final Map<C, GameProfile> verified = new IdentityHashMap<>();

    private static final class Pair<C> {
        final long started;
        GameProfile profile;
        boolean onlineMode;
        UUID declaredId;
        String name;
        C channel;
        Pair(long started) { this.started = started; }
    }

    MonitorAccess(LongSupplier clock) { this.clock = clock; }

    synchronized void play(GameProfile actual, UUID key, boolean onlineMode) {
        if (actual == null || key == null) return;
        Pair<C> pair = lookup(key);
        if (pair.profile != null) return;
        pair.profile = new GameProfile(actual.getId(), actual.getName());
        pair.onlineMode = onlineMode;
        bind(key, pair);
    }

    synchronized void control(C channel, UUID id, String name, UUID key) {
        if (key == null || channel == null || id == null || name == null) return;
        Pair<C> pair = lookup(key);
        if (pair.channel != null) return;
        pair.channel = channel;
        pair.declaredId = id;
        pair.name = name;
        bind(key, pair);
    }

    private Pair<C> lookup(UUID key) {
        long now = clock.getAsLong();
        pending.values().removeIf(item -> now - item.started >= TTL);
        if (pending.size() >= MAX_PENDING && !pending.containsKey(key)) pending.remove(pending.keySet().iterator().next());
        return pending.computeIfAbsent(key, ignored -> new Pair<>(now));
    }

    private void bind(UUID key, Pair<C> pair) {
        if (pair.profile == null || pair.channel == null) return;
        pending.remove(key);
        if (!pair.profile.getName().equals(pair.name)) return;
        UUID actual = pair.profile.getId();
        if (actual.equals(pair.declaredId)
                || !pair.onlineMode && actual.equals(ConnectionIdentity.offlineUuid(pair.name))) {
            verified.put(pair.channel, pair.profile);
        }
    }

    synchronized GameProfile profile(C connection) { return verified.get(connection); }

    boolean allowed(C connection, ToIntFunction<GameProfile> permission) {
        GameProfile profile = profile(connection);
        return profile != null && permission.applyAsInt(profile) >= 2;
    }

    synchronized void forget(C channel) {
        verified.remove(channel);
        pending.values().removeIf(pair -> pair.channel == channel);
    }

    synchronized void clear() {
        verified.clear();
        pending.clear();
    }
}
