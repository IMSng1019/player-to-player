package imsng.player_to_player.registry;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 世界 region 文件探测器：判断某区块在服务端存档中是否已有数据
 * （CHUNK_CLAIM_RESPONSE 的 {@code hasServerData} 字段 —— 规范：有服务端数据的
 * 区块客户端向服务端请求区块数据，没有的由客户端按种子自行生成）。
 * <p>
 * 单点读取对应的四字节槽位，同一区域多点共读位置表，不解压区块。非零条目、损坏或不确定的结果
 * 都必须走中心的权威读取；只有明确不存在才允许按种子生成。WAL 优先于物化中的文件。
 * <p>
 * 维度 → region 目录的映射按原版存档布局：
 * <pre>
 *   minecraft:overworld   →  &lt;world&gt;/region
 *   minecraft:the_nether  →  &lt;world&gt;/DIM-1/region
 *   minecraft:the_end     →  &lt;world&gt;/DIM1/region
 *   其他（数据包维度）     →  &lt;world&gt;/dimensions/&lt;命名空间&gt;/&lt;路径&gt;/region
 * </pre>
 * 线程安全：无状态（worldRoot 不可变），任意线程可调。
 */
public final class RegionFileProbe {

    /** 世界存档根目录（{@code MinecraftServer.getWorldPath(LevelResource.ROOT)}）。 */
    private final Path worldRoot;
    /** WAL 中尚未物化到 region 的区块也应被视为已有服务端数据。 */
    private final Predicate<ChunkKey> durableDataProbe;

    public RegionFileProbe(Path worldRoot) {
        this(worldRoot, key -> false);
    }

    public RegionFileProbe(Path worldRoot, Predicate<ChunkKey> durableDataProbe) {
        this.worldRoot = worldRoot;
        this.durableDataProbe = Objects.requireNonNull(durableDataProbe,
                "durableDataProbe");
    }

    /** true 表示需要请求服务端读取，可能还需等待原版存储确认。 */
    public boolean hasServerData(ChunkKey key) {
        return withServerData(List.of(key)).contains(key);
    }

    /**
     * 位置表仅在本批内共享，不跨申请缓存文件句柄或判空结果。所有坐标先查询尚未物化的
     * WAL，明确为空时再复核一次，读头期间写入的权威基线不可被误当成待生成的区块。
     */
    Set<ChunkKey> withServerData(Collection<ChunkKey> keys) {
        Set<ChunkKey> existing = new HashSet<>();
        Map<Path, List<ChunkKey>> regions = new HashMap<>();
        for (ChunkKey key : keys) {
            if (durableDataProbe.test(key)) {
                existing.add(key);
                continue;
            }
            Path dir = regionDirOf(key.dimension());
            if (dir == null) {
                existing.add(key);
                continue;
            }
            Path file = dir.resolve("r." + (key.x() >> 5) + "." + (key.z() >> 5) + ".mca");
            regions.computeIfAbsent(file, ignored -> new ArrayList<>()).add(key);
        }
        regions.forEach((file, group) -> {
            ByteBuffer positions = readPositions(file, group);
            for (ChunkKey key : group) {
                int offset = group.size() == 1 ? 0 : slotOffset(key);
                if (positions == null || (positions.capacity() != 0 && positions.getInt(offset) != 0)
                        || durableDataProbe.test(key)) existing.add(key);
            }
        });
        return existing;
    }

    private static final ByteBuffer EMPTY_REGION = ByteBuffer.allocate(0).asReadOnlyBuffer();

    /** null 表示无法判断，保守走权威读取。原版 IOWorker 的新空文件表示无槽位。 */
    private static ByteBuffer readPositions(Path file, List<ChunkKey> group) {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size == 0) return EMPTY_REGION;
            if (size < 8192) return null;
            boolean single = group.size() == 1;
            ByteBuffer positions = ByteBuffer.allocate(single ? 4 : 4096);
            int offset = single ? slotOffset(group.get(0)) : 0;
            return channel.read(positions, offset) == positions.capacity() ? positions : null;
        } catch (NoSuchFileException missing) {
            return EMPTY_REGION;
        } catch (IOException | SecurityException uncertain) {
            return null;
        }
    }

    /** 原版位置表以 X 为低五位，按位与同样适用于负坐标。 */
    private static int slotOffset(ChunkKey key) {
        return ((key.x() & 31) + (key.z() & 31) * 32) * 4;
    }

    /** 按维度标识解析 region 目录；标识畸形（缺冒号等）返回 null。 */
    private Path regionDirOf(String dimension) {
        String dim = dimension == null ? "" : dimension.trim().toLowerCase(Locale.ROOT);
        switch (dim) {
            case "minecraft:overworld":
                return worldRoot.resolve("region");
            case "minecraft:the_nether":
                return worldRoot.resolve("DIM-1").resolve("region");
            case "minecraft:the_end":
                return worldRoot.resolve("DIM1").resolve("region");
            default: {
                int colon = dim.indexOf(':');
                if (colon <= 0 || colon >= dim.length() - 1
                        || !dim.matches("[a-z0-9_.-]+:[a-z0-9_.-]+(/[a-z0-9_.-]+)*")
                        || dim.contains("..") || dim.startsWith(".:")) {
                    return null; // 畸形维度标识（入站数据不可信）
                }
                // 数据包自定义维度：<world>/dimensions/<namespace>/<path>/region
                return worldRoot.resolve("dimensions")
                        .resolve(dim.substring(0, colon))
                        .resolve(dim.substring(colon + 1))
                        .resolve("region");
            }
        }
    }
}
