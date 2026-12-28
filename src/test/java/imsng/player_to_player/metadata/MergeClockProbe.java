package imsng.player_to_player.metadata;

import imsng.player_to_player.group.GroupRuntime;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** 仅打入真实中心合并测试的观测模组。两台计算服先独立排入相同的三个子序号。 */
@SuppressWarnings("deprecation")
public final class MergeClockProbe extends Block implements ModInitializer {
    private static final BlockPos HOST = new BlockPos(-48 * 16 + 15, 202, 8);
    private static final BlockPos SOURCE = new BlockPos(48 * 16 + 15, 202, 8);
    private int stage;
    private BlockPos home;
    private long start;
    private final List<String> samples = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private final List<String> execution = new ArrayList<>();
    private final List<String> events = new ArrayList<>();

    public MergeClockProbe() {
        super(Properties.of());
    }

    @Override public void onInitialize() {
        Registry.register(BuiltInRegistries.BLOCK, "metadata_smoke_observer:clock", this);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (stage < 0 || !GroupRuntime.isManagedServer(server) || !MetadataClient.isSimulationReady()) return;
            Path root = FabricLoader.getInstance().getGameDir();
            try {
                step(server.overworld(), root);
            } catch (Throwable error) {
                error.printStackTrace();
                errors.add(error.toString());
                report(root);
            }
        });
    }

    private void step(ServerLevel level, Path root) throws Exception {
        // 探针没有图形端实体，模拟有玩家在线时原版不会停止方块实体的条件。
        level.resetEmptyTime();
        switch (stage) {
            case 0 -> {
                if (!Files.exists(root.resolve("machine-arm"))) return;
                home = Files.readString(root.resolve("machine-arm")).equals("source") ? SOURCE : HOST;
                load(level, home);
                stage++;
            }
            case 1 -> {
                if (!ready(level, home)) return;
                level.setBlockAndUpdate(home, Blocks.STICKY_PISTON.defaultBlockState()
                        .setValue(BlockStateProperties.FACING, Direction.EAST));
                level.setBlockAndUpdate(home.east(), Blocks.STONE.defaultBlockState());
                level.setBlockAndUpdate(home.west(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                stage++;
            }
            case 2 -> {
                checkPiston(level, home, 0.5F);
                // 人为构造确定可复现的重号，两个世界独立保留原版下一序号大于 83 的约束。
                while (level.nextSubTickCount() < 84) { }
                for (int i = 0; i < 3; ++i) {
                    level.setBlockAndUpdate(mark(home, i), defaultBlockState());
                    level.blockEvent(mark(home, i), this, i, 3);
                    level.getBlockTicks().schedule(new ScheduledTick<>(this, mark(home, i),
                            level.getGameTime() + 30, TickPriority.HIGH, 81L + i));
                }
                if (home == SOURCE) {
                    // 额外任务的源序号较大，原版优先级更高，仍然必须先于本地已排队的普通任务。
                    level.setBlockAndUpdate(mark(home, 3), defaultBlockState());
                    level.getBlockTicks().schedule(new ScheduledTick<>(this, mark(home, 3),
                            level.getGameTime() + 30, TickPriority.VERY_HIGH, 84L));
                }
                // 用原版 /tick freeze 控制取样点，不参与 P2P 冻结或中心的交权裁决。
                level.getServer().tickRateManager().setFrozen(true);
                Files.createFile(root.resolve("machine-ready"));
                stage++;
            }
            case 3 -> {
                if (home != HOST || !Files.exists(root.resolve("machine-adopt"))) return;
                load(level, SOURCE);
                stage++;
            }
            case 4 -> {
                if (!ready(level, SOURCE)) return;
                checkPiston(level, HOST, 0.5F);
                checkPiston(level, SOURCE, 0.5F);
                start = level.getGameTime();
                level.getServer().tickRateManager().setFrozen(false);
                stage++;
            }
            case 5 -> {
                checkPiston(level, HOST, 1);
                checkPiston(level, SOURCE, 1);
                List<Long> ranks = new ArrayList<>();
                for (var base : List.of(HOST, SOURCE)) {
                    for (int i = 0; i < 3; ++i) {
                        var at = mark(base, i);
                        var chunk = level.getChunkSource().getChunkNow(at.getX() >> 4, at.getZ() >> 4);
                        var ticks = (LevelChunkTicks<Block>) chunk.getBlockTicks();
                        var task = ticks.getAll().filter(row -> row.pos().equals(at)).findFirst().orElseThrow();
                        if (task.triggerTick() != start + 30 || task.priority() != TickPriority.HIGH)
                            errors.add("延迟或优先级改变 " + task);
                        ranks.add(task.subTickOrder());
                    }
                }
                samples.add("orders=" + ranks);
                if (!ranks.subList(0, 3).equals(List.of(81L, 82L, 83L))) errors.add("已有主端顺序被改写");
                for (int i = 1; i < ranks.size(); ++i)
                    if (ranks.get(i) <= ranks.get(i - 1)) errors.add("两条独立时间线的子序号发生碰撞");
                if (level.nextSubTickCount() <= ranks.get(5)) errors.add("新任务插到移交任务之前");
                stage++;
            }
            case 6 -> {
                for (var base : List.of(HOST, SOURCE))
                    if (!level.getBlockState(base.east(2)).is(Blocks.STONE)) errors.add("第二刻未到位 " + base);
                stage++;
            }
            case 7 -> {
                if (level.getGameTime() - start < 31) return;
                samples.add("events=" + events);
                samples.add("ticks=" + execution);
                if (!events.equals(List.of("H0", "H1", "H2", "S0", "S1", "S2")))
                    errors.add("两组方块事件未按接管顺序一次执行");
                if (!execution.equals(List.of("S3", "H0", "H1", "H2", "S0", "S1", "S2")))
                    errors.add("高优先级或同优先级任务的真实执行顺序不符");
                report(root);
            }
        }
    }

    @Override public void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        if (level.getGameTime() != start + 30) errors.add("实际执行时刻偏移");
        execution.add(name(pos));
    }

    @Override public boolean triggerEvent(BlockState state, Level level, BlockPos pos, int event, int arg) {
        if (level.getGameTime() != start + 1) errors.add("方块事件提前或延迟");
        events.add(name(pos));
        return true;
    }

    private static String name(BlockPos pos) {
        return (pos.getX() < 0 ? "H" : "S") + (pos.getZ() - HOST.getZ() - 2);
    }

    private static void load(ServerLevel level, BlockPos base) {
        var pos = new ChunkPos(base);
        level.getChunkSource().addRegionTicket(TicketType.FORCED, pos, 2, pos);
    }

    private static boolean ready(ServerLevel level, BlockPos base) {
        for (var pos : List.of(base, base.east())) {
            if (!level.getChunkSource().isPositionTicking(ChunkPos.asLong(pos)) ||
                    !level.areEntitiesLoaded(ChunkPos.asLong(pos))) return false;
        }
        return true;
    }

    private static BlockPos mark(BlockPos base, int i) {
        return base.south(2 + i).east(i % 2);
    }

    private void checkPiston(ServerLevel level, BlockPos base, float expected) {
        var entity = level.getBlockEntity(base.east(2));
        float actual = entity instanceof PistonMovingBlockEntity piston ? piston.getProgress(1) : -1;
        samples.add((base == HOST ? "host=" : "source=") + actual);
        if (actual != expected) errors.add("活塞进度不一致 " + expected + "/" + actual);
    }

    private void report(Path root) {
        stage = -1;
        try {
            Path tmp = Files.writeString(root.resolve("machine-result.tmp"),
                    (errors.isEmpty() ? "OK " : "FAIL " + errors) + "\n" + String.join("\n", samples));
            Files.move(tmp, root.resolve("machine-result"), StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception failure) { throw new IllegalStateException(failure); }
    }
}
