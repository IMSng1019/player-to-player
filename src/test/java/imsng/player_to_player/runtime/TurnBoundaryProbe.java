package imsng.player_to_player.runtime;

import imsng.player_to_player.group.GroupControlTasks;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.metadata.MetadataClient;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 独立 Fabric 测试方块。在原版邻居链、计划刻和方块事件的调用栈里请求冻结，
 * 用两个维度中同一时刻启动的活塞检测快照是否可能停在半个逻辑刻。
 */
@SuppressWarnings("deprecation")
public final class TurnBoundaryProbe extends Block implements ModInitializer {
    private static final BlockPos FIRST = new BlockPos(3, 176, 4);
    private static final BlockPos SECOND = FIRST.south(2);
    private static final BlockPos PISTON = FIRST.east(5);
    private final List<String> errors = new ArrayList<>();
    private final List<String> trace = new ArrayList<>();
    private int phase;
    private int neighbors;
    private int controls;
    private int tasks;
    private int events;
    private int exitSteps;
    private java.util.concurrent.CompletableFuture<Void> requested;
    private long stoppedAt;

    public TurnBoundaryProbe() {
        super(Properties.of());
    }

    @Override public void onInitialize() {
        Registry.register(BuiltInRegistries.BLOCK, "p2p_turn:probe", this);
        ServerTickEvents.END_SERVER_TICK.register(this::advance);
    }

    private void advance(MinecraftServer server) {
        if (phase < 0 || !MetadataClient.isSimulationReady()) return;
        ServerLevel home = server.overworld();
        ServerLevel nether = server.getLevel(Level.NETHER);
        try {
            switch (phase) {
                case 0 -> {
                    home.setChunkForced(0, 0, true);
                    nether.setChunkForced(0, 0, true);
                    phase++;
                }
                case 1 -> {
                    long key = ChunkPos.asLong(FIRST);
                    for (var level : List.of(home, nether)) {
                        if (!level.getChunkSource().isPositionTicking(key) || !level.areEntitiesLoaded(key)) return;
                    }
                    for (var level : List.of(home, nether)) {
                        level.setBlockAndUpdate(FIRST, defaultBlockState());
                        level.setBlockAndUpdate(SECOND, defaultBlockState());
                        level.setBlockAndUpdate(PISTON, Blocks.STICKY_PISTON.defaultBlockState()
                                .setValue(BlockStateProperties.FACING, Direction.EAST));
                        level.setBlockAndUpdate(PISTON.east(), Blocks.STONE.defaultBlockState());
                    }
                    phase = 2;
                    // 此时已不在 ServerLevel.tick 中，仍可能有来自指令或玩家操作的邻居更新。
                    home.setBlockAndUpdate(FIRST.west(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                    if (neighbors != 1 || GroupRuntime.isTickFrozen() || requested == null || !requested.isCancelled())
                        errors.add("取消的邻居交接仍在冻结");
                    phase = 3;
                    for (var level : List.of(home, nether)) {
                        level.scheduleTick(FIRST, this, 1);
                        level.scheduleTick(SECOND, this, 1);
                        level.setBlockAndUpdate(PISTON.west(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                    }
                }
                case 3 -> {
                    if (tasks != 4 || controls != 2) errors.add("两维度的计划刻或已排队控制任务未完成");
                    if (!GroupRuntime.isTickFrozen() || !requested.isDone() || requested.isCompletedExceptionally())
                        errors.add("世界演算结束后没有完成冻结");
                    stoppedAt = home.getGameTime();
                    checkPistons(home, nether, 0.5F);
                    GroupRuntime.resumeTransfer("other");
                    if (!GroupRuntime.isTickFrozen()) errors.add("错误事务解冻了当前交接");
                    phase = 4;
                }
                case 4 -> {
                    if (home.getGameTime() != stoppedAt) errors.add("冻结后仍在推进世界");
                    GroupRuntime.resumeTransfer("ticks");
                    phase = 5;
                    home.blockEvent(FIRST, this, 1, 0);
                    home.blockEvent(SECOND, this, 2, 0);
                }
                case 5 -> {
                    if (events != 2 || !GroupRuntime.isTickFrozen()) errors.add("方块事件未完整结算");
                    checkPistons(home, nether, 1);
                    GroupRuntime.resumeTransfer("events");
                    phase = 6;
                }
                case 6 -> {
                    for (var level : List.of(home, nether))
                        if (!level.getBlockState(PISTON.east(2)).is(Blocks.STONE)) errors.add("活塞未按时到位");
                    phase = 7;
                    home.scheduleTick(FIRST, this, 1);
                    nether.scheduleTick(FIRST, this, 1);
                }
                case 7 -> {
                    trace.add("exitSteps=" + exitSteps);
                    if (exitSteps != 2 || !GroupRuntime.isTickFrozen() || !requested.isDone()) errors.add("正常退出只完成了半轮维度演算");
                    finish();
                }
            }
        } catch (Throwable failure) {
            failure.printStackTrace();
            errors.add(failure.toString());
            finish();
        }
    }

    private void checkPistons(ServerLevel home, ServerLevel nether, float progress) {
        for (var level : List.of(home, nether)) {
            var entity = level.getBlockEntity(PISTON.east(2));
            float value = entity instanceof PistonMovingBlockEntity piston ? piston.getProgress(1) : -1;
            trace.add(level.dimension().location() + "=" + value);
            if (value != progress) errors.add("两维度的运动进度不一致");
        }
    }

    private void request(ServerLevel level, String id) {
        // 旧实现会在同步 getChunk 的控制轮询中立即冻结。仍需允许普通控制消息通过。
        var server = level.getServer();
        var executor = GroupControlTasks.executor(server);
        executor.execute(() -> requested = GroupRuntime.requestTransferFreeze(server, id));
        executor.execute(() -> ++controls);
        for (int i = 0; i < 16 && GroupControlTasks.poll(server); ++i) { }
        trace.add(id + " inside=" + GroupRuntime.isTickFrozen());
        if (GroupRuntime.isTickFrozen() || requested == null || requested.isDone())
            errors.add(id + " 在原版回调中途完成了交权冻结");
    }

    @Override public void neighborChanged(BlockState state, Level level, BlockPos pos, Block block, BlockPos from, boolean moving) {
        if (phase != 2 || !pos.equals(FIRST) || !(level instanceof ServerLevel source) || neighbors++ != 0) return;
        request(source, "cancel");
        GroupRuntime.resumeTransfer("cancel");
    }

    @Override public void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        if (phase == 7) {
            if (++exitSteps == 1) {
                requested = GroupRuntime.requestStopFreeze(level.getServer());
                if (requested.isDone()) errors.add("退出确认早于本轮结束");
            }
            return;
        }
        if (phase != 3) return;
        trace.add("task=" + level.dimension().location() + "/" + pos.getZ());
        if (tasks++ == 0) request(level, "ticks");
    }

    @Override public boolean triggerEvent(BlockState state, Level level, BlockPos pos, int a, int b) {
        if (phase == 5 && level instanceof ServerLevel source && ++events == 1) request(source, "events");
        return true;
    }

    private void finish() {
        phase = -1;
        GroupRuntime.setTickFrozen(false);
        try {
            var root = FabricLoader.getInstance().getGameDir();
            var temp = Files.writeString(root.resolve("redstone-result.tmp"),
                    (errors.isEmpty() ? "OK " : "FAIL " + errors) + "\n" + String.join("\n", trace));
            Files.move(temp, root.resolve("redstone-result.txt"), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
