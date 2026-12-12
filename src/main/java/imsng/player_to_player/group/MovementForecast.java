package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 只给已经发生的区块申请标记方向。没有世界、连接、票据或申请客户端的引用，因此即使
 * 判断错误，最多影响同一连接的排队次序，不能扩大玩家视距、触发探测或取得占用。
 * 每个组运行实例各自持有一份，服务器线程每 tick 采样，异步重试只读上轮完整的快照。
 */
final class MovementForecast {
    private static final Route[] NONE = new Route[0];
    private final Map<UUID, Track> tracks = new HashMap<>();
    private final ArrayList<Route> moving = new ArrayList<>();
    private volatile Route[] routes = NONE;
    private long tick;
    private int sampled;

    private static final class Track {
        long seen;
        int entity;
        String dimension;
        double x, z, dx, dz;
    }

    /** 同一玩家一个 tick 只取一次最终位置，避免把网络包间隔或头部朝向误当作行进方向。 */
    void sample(UUID player, int entity, String dimension, double x, double z, int demandRadius) {
        Track last = tracks.computeIfAbsent(player, ignored -> new Track());
        sampled++;
        double dx = x - last.x, dz = z - last.z;
        double speedSquared = dx * dx + dz * dz;
        // 过滤站立抖动、换维度、重生、异常坐标和大幅跳变。重新积累两段一致的位移后才生效。
        boolean continuous = last.entity == entity && dimension.equals(last.dimension)
                && speedSquared >= 0.05 * 0.05 && speedSquared <= 12 * 12;
        if (continuous) {
            double dot = dx * last.dx + dz * last.dz;
            double previousSquared = last.dx * last.dx + last.dz * last.dz;
            // 两段方向差不超过 45°。急转弯的当 tick 直接去掉旧预测，下一段可建立新方向。
            if (dot > 0 && dot * dot * 2 >= speedSquared * previousSquared) {
                double speed = Math.sqrt(speedSquared);
                // 按实际水平速度向前看 20 tick，鞘翅等高速移动最多多看三列。
                // 基础半径含区块中心偏移和视野边缘；范围只用于筛选已有申请。
                double reach = (demandRadius + 1) * 16.0 + Math.min(48, speed * 20);
                moving.add(new Route(dimension, x, z, dx / speed, dz / speed, reach));
            }
        }
        last.seen = tick;
        last.entity = entity;
        last.dimension = dimension;
        last.x = x;
        last.z = z;
        last.dx = continuous ? dx : 0;
        last.dz = continuous ? dz : 0;
    }

    /** 玩家离线、世界冻结均以本轮缺席处理，不能在恢复后用旧坐标跨 tick 推算速度。 */
    void publish() {
        if (tracks.size() > sampled) tracks.values().removeIf(track -> track.seen != tick);
        sampled = 0;
        tick++;
        routes = moving.isEmpty() ? NONE : moving.toArray(Route[]::new);
        moving.clear();
    }

    boolean active() {
        return routes != NONE;
    }

    /**
     * true 是前方，false 是同一片视野内的其他方向，null 走默认的直接调度。
     * 只有附近有玩家持续移动时才传这个可选布尔值。传送门远端、远处常加载区和其他维度
     * 不卷入本处排序。多人同组时，只要有一人正朝该区块移动就算命中。
     */
    Boolean priority(ChunkKey key) {
        Route[] snapshot = routes;
        if (snapshot == NONE) return null;
        Boolean result = null;
        for (Route route : snapshot) {
            if (!route.dimension.equals(key.dimension())) continue;
            double x = key.x() * 16.0 + 8 - route.x;
            double z = key.z() * 16.0 + 8 - route.z;
            if (Math.max(Math.abs(x), Math.abs(z)) > route.reach) continue;
            // 脚下区块保持原次序。点积取前向距离，叉积绝对值为距运动直线的横向偏移；
            // 使用方块坐标，负坐标和斜向飞行也无需四舍五入到某一条区块轴上。
            if (x > -8 && x <= 8 && z > -8 && z <= 8) continue;
            double along = x * route.dx + z * route.dz;
            // 传播按方形半径计算；若再按欧氏距离截断，会漏掉 45° 飞行时的对角依赖。
            if (along >= 8 && Math.abs(x * route.dz - z * route.dx) <= 24) {
                return true;
            }
            result = false;
        }
        return result;
    }

    private record Route(String dimension, double x, double z, double dx, double dz, double reach) { }
}
