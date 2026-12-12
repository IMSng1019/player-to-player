package imsng.player_to_player.group;

import net.minecraft.world.level.chunk.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;

/**
 * 每个维度随 ChunkMap 创建一份。所有入口均位于服务器主线程，不存坐标或 NBT。
 * 区分实际读取次数和阶段决策次数，一个区块可以复用多个阶段。只在调试日志中周期汇总。
 */
public final class ChunkLoadMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/chunk-load");
    private final Map<ChunkStatus, Long> generated = new HashMap<>();
    private long existing;
    private long missing;
    private long reused;

    public void recordRead(boolean stored, String dimension) {
        if (stored) existing++;
        else missing++;
        if ((existing + missing) % 512 == 0 && LOGGER.isDebugEnabled()) {
            var claims = GroupRuntime.claims();
            LOGGER.debug("区块加载累计 维度={} 存档={} 新块={} 复用阶段={} 等待后生成={} 组申请={}",
                    dimension, existing, missing, reused, generated, claims == null ? null : claims.loadStatistics());
        }
    }

    public void recordGeneration(ChunkStatus status) {
        generated.merge(status, 1L, Long::sum);
    }

    public void recordReuse() {
        reused++;
    }
}
