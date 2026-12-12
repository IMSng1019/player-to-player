package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.projectile.ThrownEnderpearl;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.phys.BlockHitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * 仅在受管服跨组交接。原版先完成该 tick 的碰撞与位移，再按真实位置选组。
 * 两侧均等服务端裁决后才继续 tick，不强加载途经区块，也不重复飞行或碰撞。
 * 实体与状态表只在所属 MC 主线程访问，压缩、解压与网络应答均不阻塞主线程。
 */
public final class PearlHandoff {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/pearl");
    private static final int MAX_NBT = 64 * 1024;
    private static final long RETRY_NANOS = 1_000_000_000L;

    // 原版命令标签随 NBT 保存。交接中若恰逢区块卸载，重载后必须先查原事务的结果。
    private static final String OUT = "p2p_pearl_out:";
    private static final String IN = "p2p_pearl_in:";
    private static final String HOP = "p2p_pearl_hop:";
    private static final String LIFE = "p2p_pearl_life:";

    private static final class State {
        boolean busy;
        boolean verified;
        long retryAt;
        ChunkKey checked;
    }

    // 用实体实例作弱键。卸载重建的同 UUID 实体不会继承旧实例的异步回调。
    private static final Map<ThrownEnderpearl, State> STATES = new WeakHashMap<>();

    private PearlHandoff() {}

    public static void reset() {
        STATES.clear();
    }

    /** tick HEAD。返回 true 时 Mixin 取消本次 tick，避免网络往返期间产生第二个落点。 */
    public static boolean paused(ThrownEnderpearl pearl, ServerLevel level) {
        State state = STATES.get(pearl);
        if (state != null && state.busy) {
            return true;
        }
        UUID outgoing = marker(pearl, OUT);
        // 原版保存/重载后 IN 可能已经清除，但 HOP 仍在。重载实例首次 tick 必须复核
        // 路由，避免已消费或已跨入下一组的旧副本再次触发方块碰撞和传送。
        UUID hop = outgoing != null ? outgoing
                : state == null || !state.verified ? marker(pearl, HOP) : null;
        if (hop == null) {
            return false;
        }
        ControlConnection conn = GroupRuntime.conn();
        if (conn != null && conn.isOpen() && (state == null || System.nanoTime() - state.retryAt >= 0)) {
            State pending = STATES.computeIfAbsent(pearl, ignored -> new State());
            JsonObject status = envelope("status", pearl.getUUID(), hop);
            if (outgoing == null) {
                ChunkKey key = keyOf(pearl, level);
                status.addProperty("incoming", true);
                status.addProperty("dimension", key.dimension());
                status.addProperty("x", key.x());
                status.addProperty("z", key.z());
            }
            requestDecision(pearl, level, conn, pending, hop, outgoing == null,
                    ControlMessage.of(MessageType.PEARL_HANDOFF, status));
        }
        return true;
    }

    /** tick RETURN。命中、死亡、过门移除等原版行为都先发生，已消失的珍珠不会发起交接。 */
    public static void afterTick(ThrownEnderpearl pearl, ServerLevel level) {
        if (pearl.isRemoved() || pearl.level() != level || GroupRuntime.isTickFrozen() || GroupRuntime.isExitDraining()) {
            return;
        }
        ChunkClaimClient claims = GroupRuntime.claims();
        ControlConnection conn = GroupRuntime.conn();
        UUID group = GroupRuntime.activeGroupId();
        if (claims == null || conn == null || !conn.isOpen() || group == null) {
            return;
        }
        ChunkKey key = keyOf(pearl, level);
        if (claims.isClaimed(key)) {
            return;
        }
        UUID previous = marker(pearl, HOP);
        if (previous == null && !(pearl.getOwner() instanceof ServerPlayer)) {
            return; // 无玩家归属的原版或模组珍珠由原服按原规则处理
        }
        State state = STATES.computeIfAbsent(pearl, ignored -> new State());
        if (state.busy || (key.equals(state.checked) && System.nanoTime() - state.retryAt < 0)) {
            return;
        }
        state.checked = key;
        state.busy = true;
        JsonObject probe = new JsonObject();
        probe.addProperty("dimension", key.dimension());
        probe.addProperty("x", key.x());
        probe.addProperty("z", key.z());
        probe.addProperty("groupId", group.toString());
        conn.request(ControlMessage.of(MessageType.CHUNK_PROBE_REQUEST, probe))
                .whenComplete((reply, error) -> level.getServer().execute(() -> {
                    if (!current(pearl, level, state)) {
                        return;
                    }
                    state.busy = false;
                    state.retryAt = System.nanoTime() + RETRY_NANOS;
                    if (error != null || reply == null || reply.type() != MessageType.CHUNK_PROBE_RESPONSE
                            || !JsonUtil.getBoolean(reply.json(), "blocked", false)
                            || !group.equals(GroupRuntime.activeGroupId()) || !key.equals(keyOf(pearl, level))
                            || GroupRuntime.isTickFrozen() || GroupRuntime.isExitDraining()) {
                        return;
                    }
                    UUID target = uuid(JsonUtil.getString(reply.json(), "blockingGroup", ""));
                    if (target != null && !target.equals(group)) {
                        begin(pearl, level, conn, state, key, target, previous);
                    }
                }));
    }

    private static void begin(ThrownEnderpearl pearl, ServerLevel level, ControlConnection conn,
                              State state, ChunkKey key, UUID target, UUID previous) {
        UUID hop = UUID.randomUUID();
        JsonObject j = envelope("begin", pearl.getUUID(), hop);
        j.addProperty("targetGroupId", target.toString());
        j.addProperty("dimension", key.dimension());
        j.addProperty("x", key.x());
        j.addProperty("z", key.z());
        if (previous != null) {
            // 下一跳没有本地抛出者实体，由中心根据上一跳沿用原始身份。
            j.addProperty("previousHop", previous.toString());
        } else if (pearl.getOwner() instanceof ServerPlayer player && player.isAlive()) {
            UUID member = canonical(player);
            if (member == null) {
                return;
            }
            j.addProperty("throwerUuid", member.toString());
            // 飞行期间管理员可能修改死亡消失规则。按死亡时的规则决定是否清除编号。
            UUID life = marker(player, LIFE);
            if (life == null) {
                life = UUID.randomUUID();
                if (!player.addTag(LIFE + life)) {
                    return;
                }
            }
            j.addProperty("life", life.toString());
        } else {
            return;
        }
        CompoundTag tag = new CompoundTag();
        if (!pearl.save(tag) || !pearl.addTag(OUT + hop)) {
            return;
        }
        state.busy = true;
        ThreadPools.io().execute(() -> {
            byte[] gzip = ChunkUploadService.compress(tag);
            level.getServer().execute(() -> {
                if (!current(pearl, level, state)) {
                    return;
                }
                if (gzip == null || gzip.length > MAX_NBT || !conn.isOpen()
                        || GroupRuntime.isTickFrozen() || GroupRuntime.isExitDraining()) {
                    pearl.removeTag(OUT + hop);
                    state.busy = false;
                    return;
                }
                requestDecision(pearl, level, conn, state, hop, false,
                        ControlMessage.of(MessageType.PEARL_HANDOFF, j, gzip));
            });
        });
    }

    /** 两端对同一结果取互补动作。网络异常时保留冻结标记，下一次可用 tick 仅查状态。 */
    private static void requestDecision(ThrownEnderpearl pearl, ServerLevel level, ControlConnection conn,
                                        State state, UUID hop, boolean incoming, ControlMessage request) {
        state.busy = true;
        conn.request(request).whenComplete((reply, error) -> level.getServer().execute(() -> {
            if (!current(pearl, level, state)) {
                return;
            }
            state.busy = false;
            state.retryAt = System.nanoTime() + RETRY_NANOS;
            if (error != null || reply == null || reply.type() != MessageType.PEARL_HANDOFF
                    || !"result".equals(JsonUtil.getString(reply.json(), "phase", ""))
                    || !hop.toString().equals(JsonUtil.getString(reply.json(), "transferId", ""))
                    || !reply.json().has("handedOff") || !reply.json().get("handedOff").isJsonPrimitive()
                    || !reply.json().getAsJsonPrimitive("handedOff").isBoolean()) {
                return;
            }
            if (JsonUtil.getBoolean(reply.json(), "retired", false)
                    || incoming != reply.json().get("handedOff").getAsBoolean()) {
                pearl.discard();
            } else {
                pearl.removeTag((incoming ? IN : OUT) + hop);
                state.verified = incoming;
                state.checked = keyOf(pearl, level);
            }
        }));
    }

    private static boolean current(ThrownEnderpearl pearl, ServerLevel level, State state) {
        return GroupRuntime.isManagedLevel(level) && !pearl.isRemoved()
                && pearl.level() == level && STATES.get(pearl) == state;
    }

    /** 真实落点的方块、实体碰撞已经由 Projectile.onHit 处理完，玩家部分回原组执行。 */
    public static boolean onRemoteHit(ThrownEnderpearl pearl, ServerLevel level) {
        UUID hop = marker(pearl, HOP);
        if (hop == null) {
            return false;
        }
        ControlConnection conn = GroupRuntime.conn();
        if (!pearl.isRemoved() && conn != null && conn.isOpen()) {
            JsonObject hit = envelope("hit", pearl.getUUID(), hop);
            hit.addProperty("dimension", level.dimension().location().toString());
            hit.addProperty("x", pearl.getX());
            hit.addProperty("y", pearl.getY());
            hit.addProperty("z", pearl.getZ());
            conn.send(ControlMessage.of(MessageType.PEARL_LANDED, hit));
        }
        pearl.discard();
        return true;
    }

    /** 由 WorkerBootstrap 在组服启动时注册，每个 Worker JVM 一次。 */
    public static void register(HandlerRegistry reg) {
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            // 重生会复制命令标签。真正在死亡时清除编号，覆盖死亡画面直接退出再登录。
            // 允许死亡后保留珍珠时沿用原编号，普通下线及末地返回不改变本次生命。
            if (entity instanceof ServerPlayer player && GroupRuntime.isManagedLevel(player.serverLevel())
                    && player.level().getGameRules().getBoolean(GameRules.RULE_ENDER_PEARLS_VANISH_ON_DEATH)) {
                UUID life = marker(player, LIFE);
                if (life != null) {
                    player.removeTag(LIFE + life);
                }
            }
        });
        reg.on(MessageType.PEARL_HANDOFF, (conn, msg) -> {
            if (!"offer".equals(JsonUtil.getString(msg.json(), "phase", ""))) {
                return;
            }
            UUID id = uuid(JsonUtil.getString(msg.json(), "pearlId", ""));
            UUID hop = uuid(JsonUtil.getString(msg.json(), "transferId", ""));
            MinecraftServer server = GroupRuntime.server();
            if (id == null || hop == null) {
                return;
            }
            if (server == null || msg.binary().length == 0 || msg.binary().length > MAX_NBT) {
                reject(conn, id, hop);
                return;
            }
            ThreadPools.io().execute(() -> {
                try {
                    CompoundTag tag = NbtIo.readCompressed(new ByteArrayInputStream(msg.binary()),
                            NbtAccounter.create(MAX_NBT));
                    server.execute(() -> prepare(server, conn, msg.json(), tag, id, hop));
                } catch (Exception failure) {
                    LOGGER.warn("珍珠交接载荷无效，拒绝接收 {}", id, failure);
                    reject(conn, id, hop);
                }
            });
        });
        reg.on(MessageType.PEARL_LANDED, (conn, msg) -> {
            MinecraftServer server = GroupRuntime.server();
            if (server != null) {
                server.execute(() -> land(server, msg.json()));
            }
        });
    }

    private static void prepare(MinecraftServer server, ControlConnection conn, JsonObject j,
                                CompoundTag tag, UUID id, UUID hop) {
        ThrownEnderpearl pearl = null;
        try {
            UUID target = uuid(JsonUtil.getString(j, "targetGroupId", ""));
            ServerLevel level = resolveLevel(server, j);
            if (!GroupRuntime.isManagedServer(server) || !conn.isOpen() || GroupRuntime.isTickFrozen()
                    || GroupRuntime.isExitDraining() || target == null || !target.equals(GroupRuntime.activeGroupId())
                    || level == null || !"minecraft:ender_pearl".equals(tag.getString("id"))
                    || tag.contains("Passengers") || !id.equals(tag.getUUID("UUID"))) {
                reject(conn, id, hop);
                return;
            }
            // 只构造珍珠，拒绝通过通用实体树装载其他实体。保留原 UUID，由原版拦截冲突。
            pearl = new ThrownEnderpearl(EntityType.ENDER_PEARL, level);
            pearl.load(tag);
            UUID previous = marker(pearl, HOP);
            if (previous != null) {
                pearl.removeTag(HOP + previous);
            }
            ChunkKey key = keyOf(pearl, level);
            if (key.x() != JsonUtil.getInt(j, "x", Integer.MIN_VALUE)
                    || key.z() != JsonUtil.getInt(j, "z", Integer.MIN_VALUE)
                    || marker(pearl, IN) != null || marker(pearl, OUT) != null || marker(pearl, HOP) != null
                    || !pearl.addTag(IN + hop) || !pearl.addTag(HOP + hop) || !level.addFreshEntity(pearl)) {
                reject(conn, id, hop);
                return;
            }
            JsonObject prepared = envelope("prepared", id, hop);
            prepared.addProperty("accepted", true);
            requestDecision(pearl, level, conn, STATES.computeIfAbsent(pearl, ignored -> new State()),
                    hop, true, ControlMessage.of(MessageType.PEARL_HANDOFF, prepared));
        } catch (RuntimeException failure) {
            LOGGER.warn("珍珠注入失败 {}", id, failure);
            if (pearl != null) {
                pearl.discard();
            }
            reject(conn, id, hop);
        }
    }

    private static void reject(ControlConnection conn, UUID id, UUID hop) {
        JsonObject rejected = envelope("prepared", id, hop);
        rejected.addProperty("accepted", false);
        conn.request(ControlMessage.of(MessageType.PEARL_HANDOFF, rejected));
    }

    private static void land(MinecraftServer server, JsonObject j) {
        UUID thrower = uuid(JsonUtil.getString(j, "throwerUuid", ""));
        ServerLevel level = resolveLevel(server, j);
        double x = JsonUtil.getDouble(j, "x", Double.NaN);
        double y = JsonUtil.getDouble(j, "y", Double.NaN);
        double z = JsonUtil.getDouble(j, "z", Double.NaN);
        if (!GroupRuntime.isManagedServer(server) || GroupRuntime.isTickFrozen() || GroupRuntime.isExitDraining()
                || level == null || thrower == null || !(Math.abs(x) <= 30_000_000
                && Math.abs(z) <= 30_000_000 && Math.abs(y) <= 20_000_000)) {
            return;
        }
        for (ServerPlayer player : level.players()) {
            if (thrower.equals(canonical(player)) && player.isAlive() && !player.isRemoved()
                    && (!j.has("life") || player.getTags().contains(LIFE + JsonUtil.getString(j, "life", "")))) {
                new LandingPearl(level).apply(player, x, y, z);
                return;
            }
        }
    }

    /**
     * 不加入世界的临时实体。MISS 让 Projectile.onHit 跳过真实碰撞与游戏事件，
     * ThrownEnderpearl.onHit 仍按 1.20.4 检查连接、同维度、睡眠，并执行末影螨、
     * 下坐骑、重置摔落距离、传送和伤害等逻辑，避免自行复制原版规则。
     */
    private static final class LandingPearl extends ThrownEnderpearl {
        LandingPearl(ServerLevel level) {
            super(EntityType.ENDER_PEARL, level);
        }

        void apply(ServerPlayer player, double x, double y, double z) {
            setOwner(player);
            setPos(x, y, z);
            super.onHit(BlockHitResult.miss(position(), Direction.UP, blockPosition()));
        }
    }

    private static ServerLevel resolveLevel(MinecraftServer server, JsonObject j) {
        ResourceLocation dimension = ResourceLocation.tryParse(JsonUtil.getString(j, "dimension", ""));
        return dimension == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
    }

    private static UUID canonical(ServerPlayer p) {
        return LocalPermissions.canonicalMemberId(p.getUUID(), p.getGameProfile().getName());
    }

    private static JsonObject envelope(String phase, UUID id, UUID hop) {
        JsonObject j = new JsonObject();
        j.addProperty("phase", phase);
        j.addProperty("pearlId", id.toString());
        j.addProperty("transferId", hop.toString());
        return j;
    }

    private static ChunkKey keyOf(ThrownEnderpearl pearl, ServerLevel level) {
        return new ChunkKey(level.dimension().location().toString(), pearl.chunkPosition().x, pearl.chunkPosition().z);
    }

    private static UUID marker(Entity entity, String prefix) {
        for (String tag : entity.getTags()) {
            if (tag.startsWith(prefix)) {
                return uuid(tag.substring(prefix.length()));
            }
        }
        return null;
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
