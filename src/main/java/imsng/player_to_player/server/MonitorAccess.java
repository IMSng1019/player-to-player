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
    private final Map<UUID, Lease<C>> leases = new LinkedHashMap<>();

    enum Admission { WAITING, ACCEPTED, REJECTED }

    /** 每位已配对玩家只保存本次登录的退出重连凭据。断开后短期有效，换服和重启时清空。 */
    private static final class Lease<C> {
        final String name;
        final UUID key;
        C live;
        long detached;

        Lease(C channel, String name, UUID key) {
            this.live = channel;
            this.name = name;
            this.key = key;
        }
    }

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
        expire(now);
        if (pending.size() >= MAX_PENDING && !pending.containsKey(key)) pending.remove(pending.keySet().iterator().next());
        return pending.computeIfAbsent(key, ignored -> new Pair<>(now));
    }

    /**
     * 严格入口在 HELLO 发布玩家、替换旧连接之前调用。必须先有物理服 PLAY 收到的同一
     * 随机数和完全匹配的档案。先到的控制连接只收到待重试结果，不占用任何玩家身份。
     * 调用方持有该 UUID 的会话锁；这里不回调网络、游戏或其他带锁的组件。
     */
    synchronized Admission admit(C channel, UUID id, String name, UUID key, boolean exiting) {
        if (channel == null || id == null || name == null || key == null) return Admission.REJECTED;
        long now = clock.getAsLong();
        expire(now);
        Lease<C> old = leases.get(id);
        if (exiting) {
            if (old == null || !old.key.equals(key) || !old.name.equals(name)) return Admission.REJECTED;
            if (old.live != null) return Admission.WAITING;
            old.live = channel;
            // 退出专用连接不进 verified，不继承监控权限。
            return Admission.ACCEPTED;
        }
        if (old != null && old.key.equals(key)) return Admission.REJECTED;
        Pair<C> proof = pending.get(key);
        if (proof == null || proof.profile == null) return Admission.WAITING;
        if (proof.channel != null || !name.equals(proof.profile.getName()) || !id.equals(proof.profile.getId())) {
            return Admission.REJECTED;
        }
        pending.remove(key);
        // 同一个玩家已经完成了新一轮 PLAY 验证，不再接受其较早但尚未消费的配对。
        pending.values().removeIf(pair -> pair.profile != null && id.equals(pair.profile.getId()));
        leases.put(id, new Lease<>(channel, name, key));
        verified.put(channel, proof.profile);
        return Admission.ACCEPTED;
    }

    private void expire(long now) {
        pending.values().removeIf(item -> now - item.started >= TTL);
        leases.values().removeIf(item -> item.live == null && now - item.detached >= TTL);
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
        if (channel == null) return;
        for (var lease : leases.values()) {
            if (lease.live == channel) {
                lease.live = null;
                lease.detached = clock.getAsLong();
            }
        }
        verified.remove(channel);
        pending.values().removeIf(pair -> pair.channel == channel);
    }

    synchronized void clear() {
        verified.clear();
        leases.clear();
        pending.clear();
    }
}
