package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 给多人组补充近期落点存档，缩短崩溃后只能退到原版自动保存的窗口。轮转只看在线玩家
 * 脚下的 FULL 列。有预备复制通道且负载低时补充四邻；不发票、不触发生成、不清除原版脏位。
 */
final class RecoveryAnchorSampler {
    private final Map<ChunkKey, Long> captured = new HashMap<>();
    private int cursor;
    private long nextTick;
    private final Map<ChunkKey, Long> neighbours = new HashMap<>();
    private int neighbourCursor;
    private long nextNeighbour;

    ChunkKey next(long tick, List<ChunkKey> anchors, Predicate<ChunkKey> ready) {
        return next(tick, anchors, ready, false);
    }

    ChunkKey next(long tick, List<ChunkKey> anchors, Predicate<ChunkKey> ready, boolean standby) {
        if (tick < nextTick) return null;
        nextTick = tick + 4;
        captured.entrySet().removeIf(item -> tick - item.getValue() >= 80);
        if (anchors.size() < 2) return null;
        for (int i = 0; i < anchors.size(); ++i) {
            if (cursor >= anchors.size()) cursor = 0;
            ChunkKey key = anchors.get(cursor++);
            if (!captured.containsKey(key) && ready.test(key)) {
                captured.put(key, tick);
                return key;
            }
        }
        // 只有本轮没有需要优先写入的落点才补充相邻列。每秒至多一列，同一列至少间隔
        // 30 秒，并在玩家之间轮换，避免多人聚在同一台机器附近造成大量重复序列化。
        if (!standby || tick < nextNeighbour) return null;
        neighbours.entrySet().removeIf(item -> tick - item.getValue() >= 600);
        for (int i = 0; i < anchors.size(); ++i) {
            if (neighbourCursor >= anchors.size()) neighbourCursor = 0;
            for (var key : anchors.get(neighbourCursor++).neighbors4()) {
                if (captured.containsKey(key) || neighbours.containsKey(key) || !ready.test(key)) continue;
                neighbours.put(key, tick);
                nextNeighbour = tick + 20;
                return key;
            }
        }
        return null;
    }

    void tick(MinecraftServer server, long tick) {
        if (tick < nextTick || !GroupRuntime.canSimulate() || GroupRuntime.isExitDraining()
                || SplitMonitor.draining() || server.getPlayerList().getPlayerCount() < 2) return;
        var claims = GroupRuntime.claims();
        var uploads = GroupRuntime.uploads();
        var unloading = GroupRuntime.preUnloads();
        // 上行拥塞时留出带宽给已有变更，等待下一轮，不堆积额外快照。
        if (claims == null || uploads == null || unloading == null || uploads.unacknowledgedCount() >= 128) return;
        var players = server.getPlayerList().getPlayers();
        List<ChunkKey> keys = players.stream().map(player -> new ChunkKey(
                player.serverLevel().dimension().location().toString(),
                player.chunkPosition().x, player.chunkPosition().z)).toList();
        boolean standby = imsng.player_to_player.runtime.WorkerBootstrap.hasStandby()
                && server.getAverageTickTimeNanos() < 40_000_000 && uploads.unacknowledgedCount() < 16;
        var key = next(tick, keys, k -> claims.isClaimed(k) && !unloading.isReleasing(k)
                && !uploads.hasUnacknowledged(k), standby);
        if (key == null) return;
        var level = players.stream().map(net.minecraft.server.level.ServerPlayer::serverLevel)
                .filter(world -> world.dimension().location().toString().equals(key.dimension())).findFirst().orElseThrow();
        LevelChunk chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
        if (chunk == null) return;
        try {
            uploads.enqueue(key, ChunkState.snapshot(level, chunk));
        } catch (RuntimeException error) {
            // 自定义序列化可能失败。不能在辅助存盘失败时中断主线程或制造空列。
            LoggerFactory.getLogger("player_to_player/anchor").warn("无法记录本轮恢复落点 {}", key, error);
        }
    }
}
