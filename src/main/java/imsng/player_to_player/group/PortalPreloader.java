package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.SplitRegion;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 传送门预检器（主客户端侧，Phase 4；规范"玩家进入传送门：当玩家进入传送门时
 * 传送门对应的区块开始提前加载另外一个维度的未知区块检查是否被其他组加载……
 * 如果被其他组加载则进行合并"）。
 * <p>
 * <b>与加载门控的分工</b>：跨维度加载的<b>正确性</b>由既有门控保证 ——
 * {@code ChunkMapMixin.readChunk} 对被接管集成服务端的<b>所有维度</b>生效
 * （ChunkKey 含维度），换维度时目的地区块照常走"申请-授予"，被拒则悬置并触发
 * 合并。本类做的是规范要求的"提前"半拍：玩家<b>站进下界传送门</b>（4 秒等待窗口
 * 开始，Entity.handleInsidePortal 驱动）时就用只读探测查询目的维度落点归属，
 * 预检命中只唤醒已经在等该组的真实申请，不创建申请，也不直接启动预同步。
 * 玩家中途离开或出口位置变化时，无需回滚任何预测造成的组迁移。
 * <p>
 * <b>为何用探测而非预申请</b>：claimWithRetry 会真的占下区块 —— 玩家若中途退出
 * 传送门，那个永远不会被加载的占用也永远不会随卸载释放（泄漏）。只读探测
 * （CHUNK_PROBE_REQUEST）无副作用。末地门没有站立倒计时，在原版确认目的地后
 * 直接探测。物品和方块跨维度成功后再记录真实两端，用于判断分离是否会切断机器。
 * <p>
 * 线程模型：{@link #onEntityInPortal} 在服务器主线程（Entity tick 内），只做
 * 限速查表 + 坐标换算；探测请求异步，回调在 Netty 线程，不能等待区块加载。
 */
public final class PortalPreloader {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/portal");

    /** 同一落点两次预检的最小间隔（毫秒）：站在门里每 tick 都会触发事件，须限速。 */
    private static final long PROBE_INTERVAL_MILLIS = 5_000;

    /** 只读预检落点及周边一圈，原版实际搜索范围更大时由确认落点的回调补查。 */
    private static final int PROBE_RADIUS_CHUNKS = 1;

    /** 限速表：目的区块 → 上次预检时刻。 */
    private static final Map<ChunkKey, Long> lastProbe = new ConcurrentHashMap<>();
    private record Crossing(ChunkKey from, ChunkKey to) {}
    /** 主线程访问。按区块对合并事件，长期运转的机器不会按物品数积累记录。 */
    private static final Map<Crossing, Long> crossings = new HashMap<>();

    private PortalPreloader() {
    }

    /** 世界会话拆除时清理状态（幂等）。 */
    public static void reset() {
        lastProbe.clear();
        crossings.clear();
    }

    /**
     * 实体站进下界传送门（EntityPortalMixin 驱动，服务器主线程；
     * 调用方已确认是被接管集成服务端上的实体）。
     */
    public static void onEntityInPortal(Entity entity, ServerLevel from) {
        ControlConnection conn = GroupRuntime.conn();
        UUID groupId = GroupRuntime.activeGroupId();
        if (conn == null || !conn.isOpen() || groupId == null) {
            return;
        }
        // 目的维度与坐标换算（原版规则：主世界↔下界按 coordinateScale 比值缩放，
        // 主世界 1.0 / 下界 8.0 —— 已用 javap 核实 DimensionType.coordinateScale()）
        ResourceKey<Level> targetKey = from.dimension() == Level.NETHER
                ? Level.OVERWORLD : Level.NETHER;
        ServerLevel target = from.getServer().getLevel(targetKey);
        if (target == null) {
            return;
        }
        double scale = from.dimensionType().coordinateScale()
                / target.dimensionType().coordinateScale();
        // 与原版传送门相同，先缩放实体的浮点坐标，再按目标世界边界截断并取整。
        var pos = target.getWorldBorder().clampToBounds(entity.getX() * scale,
                entity.getY(), entity.getZ() * scale);
        probeArea(conn, groupId, targetKey.location().toString(), pos.getX() >> 4, pos.getZ() >> 4);
    }

    /**
     * 在任何移除实体、发送换维包、写平台的动作之前决定能否放行。末地门仍由原版碰撞判定；
     * 快速穿过门面的物品和落沙只由 EndPortalTransit 在原实体上暂存已确认的接触。
     * 下界门在到达等待时长后由 NetherPortalGate 异步准备搜索区域，首次接触只做只读探测。
     * 末地平台横跨 Z=0，不能仅检查出生点所在的一列。出末地时玩家走通关重生分支，
     * 非玩家直接用主世界出生点查高度图。下界门和模组维度仍由原版选择实际出口。
     */
    public static boolean readyToChange(Entity entity, ServerLevel target) {
        if (!(entity.level() instanceof ServerLevel source) || !GroupRuntime.isManagedLevel(source)) return true;
        if (!GroupRuntime.canSimulate() || GroupRuntime.isExitDraining()) return false;
        if (target.dimension() == Level.END) {
            return RespawnGate.prepare(target, ServerLevel.END_SPAWN_POINT);
        }
        if (source.dimension() == Level.END && target.dimension() == Level.OVERWORLD) {
            return entity instanceof ServerPlayer player ? RespawnGate.ready(player)
                    : RespawnGate.prepare(target, target.getSharedSpawnPos());
        }
        return true;
    }

    /**
     * 原版在此时已经执行实际穿门。暂留的源实体只保管这一次未获授权的传送，
     * 不应在额外等待的几刻中又被漏斗、玩家或另一叠物品消费。
     */
    public static boolean inTransit(ItemEntity item) {
        return ((EndPortalTransit.Pending) item).player_to_player$contact() != null
                || ((NetherPortalGate.WaitingItem) item).player_to_player$waitingForExit();
    }

    /** 使用原版求得的目标位置，保留下界门和模组提供的实际出口探测。 */
    public static void onResolvedExit(ServerLevel target, Vec3 position) {
        ControlConnection conn = GroupRuntime.conn();
        UUID group = GroupRuntime.activeGroupId();
        if (conn != null && conn.isOpen() && group != null) {
            probeArea(conn, group, target.dimension().location().toString(),
                    (int) Math.floor(position.x) >> 4, (int) Math.floor(position.z) >> 4);
        }
    }

    private static void probeArea(ControlConnection conn, UUID groupId, String dimension,
                                  int destChunkX, int destChunkZ) {
        if (!shouldProbe(new ChunkKey(dimension, destChunkX, destChunkZ), net.minecraft.Util.getMillis())) {
            return;
        }

        // 同一次探测的九个回复可能都指向同一组，只唤醒一次现有的真实申请。
        Set<UUID> seen = ConcurrentHashMap.newKeySet();
        for (int dx = -PROBE_RADIUS_CHUNKS; dx <= PROBE_RADIUS_CHUNKS; dx++) {
            for (int dz = -PROBE_RADIUS_CHUNKS; dz <= PROBE_RADIUS_CHUNKS; dz++) {
                probe(conn, groupId, new ChunkKey(dimension, destChunkX + dx, destChunkZ + dz), seen);
            }
        }
        LOGGER.debug("传送门预检: {} 区块({},{})", dimension, destChunkX, destChunkZ);
    }

    public static void onMachineTransfer(Entity original, Entity moved) {
        recordCrossing(location(original), location(moved), net.minecraft.Util.getMillis());
    }

    private static ChunkKey location(Entity entity) {
        return new ChunkKey(entity.level().dimension().location().toString(),
                entity.chunkPosition().x, entity.chunkPosition().z);
    }

    static void recordCrossing(ChunkKey from, ChunkKey to, long now) {
        crossings.put(new Crossing(from, to), now);
    }

    /** 即使长期只有单人运行也清除两端已卸载的路径，避免探索世界后保留无效记录。 */
    static void pruneCrossings(ChunkClaimClient claims, long now) {
        crossings.entrySet().removeIf(e -> now - e.getValue() >= SplitMonitor.SPLIT_HOLD_MILLIS
                && (!claims.isClaimed(e.getKey().from) || !claims.isClaimed(e.getKey().to)));
    }

    /**
     * 下界门出口会有真实 PORTAL 票据。末地门没有这种票据，只在两端都跟踪加载、
     * 且物料传送尚未停止满分离观察期时保护路径。两种情况都只影响分离规划，不创建
     * 任何票据。真实票据若仍在则不按墙钟超时，低 TPS 时仍保留原版的有效时长。
     */
    static List<SplitRegion> machineRegions(Set<ChunkKey> tracked, Set<ChunkKey> portals, long now) {
        Set<ChunkKey> endpoints = new HashSet<>();
        crossings.entrySet().removeIf(e -> {
            Crossing path = e.getKey();
            boolean recent = now - e.getValue() < SplitMonitor.SPLIT_HOLD_MILLIS;
            if (!tracked.contains(path.from) || !tracked.contains(path.to)) return !recent;
            if (!recent && !hasPortalTicket(path.to, portals)) return true;
            endpoints.add(path.from);
            endpoints.add(path.to);
            return false;
        });
        return endpoints.stream().map(key -> new SplitRegion(key.dimension(),
                key.x(), key.x(), key.z(), key.z())).toList();
    }

    private static boolean hasPortalTicket(ChunkKey exit, Set<ChunkKey> portals) {
        // 原版票据以门块为中心，最大 21 格宽的门可能让实体落在相邻区块。
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (portals.contains(new ChunkKey(exit.dimension(), exit.x() + dx, exit.z() + dz))) return true;
            }
        }
        return false;
    }

    /** 物品流、矿车和玩家共用目的区块限速。硬上限避免大量一次性实体造成会话内泄漏。 */
    static boolean shouldProbe(ChunkKey destination, long now) {
        Long last = lastProbe.get(destination);
        if (last != null && now - last < PROBE_INTERVAL_MILLIS) return false;
        if (lastProbe.size() >= 1024) {
            lastProbe.entrySet().removeIf(e -> now - e.getValue() >= PROBE_INTERVAL_MILLIS);
            if (lastProbe.size() >= 1024) return false;
        }
        lastProbe.put(destination, now);
        return true;
    }

    /** 只读预检结果也可能过期，永远不能充当授权或合并证明。 */
    private static void probe(ControlConnection conn, UUID groupId, ChunkKey key, Set<UUID> seen) {
        JsonObject json = new JsonObject();
        json.addProperty("dimension", key.dimension());
        json.addProperty("x", key.x());
        json.addProperty("z", key.z());
        json.addProperty("groupId", groupId.toString());
        conn.request(ControlMessage.of(MessageType.CHUNK_PROBE_REQUEST, json))
                .whenComplete((resp, err) -> {
                    if (err != null || resp == null || conn != GroupRuntime.conn()
                            || !groupId.equals(GroupRuntime.activeGroupId())
                            || resp.type() != MessageType.CHUNK_PROBE_RESPONSE
                            || !JsonUtil.getBoolean(resp.json(), "blocked", false)) {
                        return; // 空闲/探测失败：等玩家真正穿门时由门控兜底
                    }
                    try {
                        UUID blockingGroup = UUID.fromString(
                                JsonUtil.getString(resp.json(), "blockingGroup", ""));
                        if (!blockingGroup.equals(groupId) && seen.add(blockingGroup)) {
                            ChunkClaimClient claims = GroupRuntime.claims();
                            if (claims != null) claims.wakeBlockedClaims(blockingGroup);
                            LOGGER.debug("传送门预检命中 {} 组={}，仅唤醒已有请求", key.asString(), blockingGroup);
                        }
                    } catch (IllegalArgumentException ignored) {
                        // blockingGroup 非法（入站不可信）：忽略
                    }
                });
    }
}
