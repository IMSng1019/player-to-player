package imsng.player_to_player.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 用真实 MCA 文件头检查负坐标、稀疏槽位及读失败时的保守行为。 */
class RegionFileProbeTest {
    @TempDir Path world;

    @Test
    void onlyPopulatedSlotsAndJournalEntriesAreReported() throws Exception {
        var target = new ChunkKey("minecraft:overworld", -1, -1);
        var neighbor = new ChunkKey(target.dimension(), -2, -1);
        var probe = new RegionFileProbe(world);
        Path file = Files.createDirectories(world.resolve("region")).resolve("r.-1.-1.mca");
        assertFalse(probe.hasServerData(target));
        Files.createFile(file); // 原版 IOWorker 首读打开、尚未写过任何区块的区域。
        assertFalse(probe.hasServerData(target));
        assertTrue(new RegionFileProbe(world, target::equals).hasServerData(target));
        byte[] bytes = new byte[12288];
        Files.write(file, bytes);
        assertFalse(probe.hasServerData(target));
        ByteBuffer.wrap(bytes).putInt(1023 * 4, (2 << 8) | 1);
        Files.write(file, bytes);
        assertTrue(probe.hasServerData(target));
        assertFalse(probe.hasServerData(neighbor));
        assertTrue(new RegionFileProbe(world, neighbor::equals).hasServerData(neighbor));
    }

    @Test
    void truncatedHeaderAndInvalidDimensionNeverAuthorizeFreshGeneration() throws Exception {
        Files.write(Files.createDirectories(world.resolve("region")).resolve("r.0.0.mca"), new byte[32]);
        var probe = new RegionFileProbe(world);
        assertTrue(probe.hasServerData(new ChunkKey("minecraft:overworld", 0, 0)));
        assertTrue(probe.hasServerData(new ChunkKey("invalid", 0, 0)));
    }
}
