package imsng.player_to_player.group;

import imsng.player_to_player.metadata.MetadataClient;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;

import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;

/**
 * 用真实的主世界和下界检查原版照明任务进行中的快照。发光方块在列边缘，下一列没有方块变化
 * 却同样需要重算。等原版 POST_UPDATE 后再逐项比较区段、光照及附加字段，不忽略光照数组。
 */
public final class SectionEncodingProbe implements ModInitializer {
    private static final BlockPos LAMP = new BlockPos(15, 288, 5);
    private int step;
    private int checked;
    private int settling;
    private CompletableFuture<?> ready;
    private CompoundTag source, neighbor;

    @Override public void onInitialize() {
        ServerTickEvents.END_SERVER_TICK.register(this::advance);
    }

    private void advance(MinecraftServer server) {
        if (step < 0 || !MetadataClient.isSimulationReady()) return;
        var home = server.overworld();
        var nether = server.getLevel(Level.NETHER);
        try {
            if (step == 0) {
                home.setChunkForced(0, 0, true);
                home.setChunkForced(1, 0, true);
                nether.setChunkForced(0, 0, true);
                step++;
                return;
            }
            var a = home.getChunkSource().getChunkNow(0, 0);
            var b = home.getChunkSource().getChunkNow(1, 0);
            var other = nether.getChunkSource().getChunkNow(0, 0);
            if (a == null || b == null || other == null || !a.isLightCorrect() || !b.isLightCorrect()
                    || !other.isLightCorrect()) return;
            if (step == 1) {
                home.setBlockAndUpdate(new BlockPos(2, 187, 2), Blocks.CHEST.defaultBlockState());
                home.setBlockAndUpdate(new BlockPos(3, 187, 2), Blocks.REDSTONE_BLOCK.defaultBlockState());
                ready = CompletableFuture.allOf(light(home), light(nether));
                ++step;
                return;
            }
            if (!ready.isDone()) return;
            ready.join();
            if (step == 2) {
                if (blockLight(ChunkState.snapshot(home, a), LAMP) != 0)
                    throw new AssertionError("放置前的空中位置已有方块光");
                home.setBlockAndUpdate(LAMP, Blocks.GLOWSTONE.defaultBlockState());
                source = ChunkState.snapshot(home, a);
                neighbor = ChunkState.snapshot(home, b);
                if (!ChunkState.snapshot(nether, other).getBoolean("isLightOn"))
                    throw new AssertionError("主世界的变化不应撤销下界光照");
                ready = light(home);
                ++step;
                return;
            }
            if (step == 3) {
                var after = ChunkState.snapshot(home, a);
                var next = ChunkState.snapshot(home, b);
                int here = blockLight(after, LAMP), there = blockLight(next, LAMP.east());
                if (here != 15 || there != 14) throw new AssertionError("未真正传播到邻列 " + here + "/" + there);
                int oldHere = blockLight(source, LAMP), oldThere = blockLight(neighbor, LAMP.east());
                if (source.getBoolean("isLightOn") || neighbor.getBoolean("isLightOn"))
                    throw new AssertionError("光照未确认就声明有效 old=" + oldHere + "/" + oldThere
                            + " actual=" + here + "/" + there);
                step++;
                return;
            }
            // 刚生成的邻列还会发生流体、区段变化，不能仅按放置光源后的固定刻数判断稳定。
            // 要求实际恢复可复用光照，最多等 300 刻，不能以一直撤销标志的方式通过。
            if (!ChunkState.snapshot(home, a).getBoolean("isLightOn") || !ChunkState.snapshot(home, b).getBoolean("isLightOn")) {
                if (++settling >= 300) throw new AssertionError("光照长期未恢复 step=" + step);
                return;
            }
            home.setBlockAndUpdate(new BlockPos(3, 187, 2), (step % 2 == 0 ? Blocks.STONE : Blocks.GOLD_BLOCK).defaultBlockState());
            compare(home, a);
            compare(home, b);
            compare(nether, other);
            if (++step >= 20) finish("OK checked=" + checked + " blockLight=15/14 settling=" + settling);
        } catch (Throwable failure) {
            failure.printStackTrace();
            finish("FAIL " + failure);
        }
    }

    private static CompletableFuture<?> light(ServerLevel level) {
        var engine = level.getChunkSource().getLightEngine();
        return CompletableFuture.allOf(engine.waitForPendingTasks(0, 0), engine.waitForPendingTasks(1, 0));
    }

    private static int blockLight(CompoundTag tag, BlockPos pos) {
        for (Tag value : tag.getList("sections", Tag.TAG_COMPOUND)) {
            var section = (CompoundTag) value;
            if (section.getByte("Y") != pos.getY() >> 4) continue;
            byte[] bytes = section.getByteArray("BlockLight");
            if (bytes.length == 0) return 0;
            int i = (pos.getY() & 15) << 8 | (pos.getZ() & 15) << 4 | (pos.getX() & 15);
            return bytes[i >> 1] >> ((i & 1) * 4) & 15;
        }
        return 0;
    }

    private void compare(ServerLevel level, LevelChunk chunk) {
        var reference = ChunkSerializer.write(level, chunk);
        var copy = UniformSectionPacking.capture(() -> ChunkSerializer.write(level, chunk));
        if (!reference.equals(copy)) throw new AssertionError("原版区段和计算服序列化结果不一致");
        ++checked;
    }

    private void finish(String result) {
        step = -1;
        var dir = FabricLoader.getInstance().getGameDir();
        try {
            var tmp = Files.writeString(dir.resolve("section-output.tmp"), result);
            Files.move(tmp, dir.resolve("redstone-result.txt"), StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
