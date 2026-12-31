package imsng.player_to_player.runtime;

import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ChunkTickets;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.RedstoneActivation;
import imsng.player_to_player.metadata.MetadataClient;
import imsng.player_to_player.mixin.LevelClockAccess;
import imsng.player_to_player.mixin.LevelStateAccess;
import imsng.player_to_player.registry.ChunkKey;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;

import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 同一受管原版世界放置两套完全相同的机器。对照组一直保有票据，实验组在第一步运动后
 * 冻结、释放、通过中心回读再继续。最后另做一次不冻结的真实卸载，检验原版解包规则。
 * 探针只打入测试专用的 Fabric 模组，不在生产路径内添加测试开关。
 */
public final class RedstoneProbe implements ModInitializer, TickingBlockEntity {
    private static final BlockPos CONTROL = new BlockPos(15, 220, 8);
    private static final BlockPos MOVING = CONTROL.west(32 * 16);
    private static final BlockPos TORCH = MOVING.north(4);
    private static final BlockPos SECOND = MOVING.above(24);
    private static final BlockPos EVENT = SECOND.north(5);
    private final List<String> failures = new ArrayList<>();
    private final StringBuilder trace = new StringBuilder();
    private int phase;
    private int resumed;
    private long frozenAt;
    private long order;
    private long torchTime;
    private boolean forwarded;
    private CompoundTag stable;
    private long firstMotion = Long.MIN_VALUE;

    // 模拟 Lithium 的休眠占位项。它继续占着队列位置，但不提供坐标，也不参与演算。
    // 仅在冻结中的同一次同步调用里插入和移除，测试服无需依赖某个版本的第三方模组。
    @Override public boolean isRemoved() { return false; }
    @Override public BlockPos getPos() { return null; }
    @Override public String getType() { return "<sleeping>"; }
    @Override public void tick() { throw new AssertionError("不应唤醒休眠占位项"); }

    private void checkSleepingTickers(ServerLevel level) {
        var queues = (LevelClockAccess) level;
        var active = queues.player_to_player$tickers();
        var pending = queues.player_to_player$pendingTickers();
        active.add(0, this);
        pending.add(this);
        try {
            // 第一次在尚未首次演算时按原版保存入口取序号，第二次实际重排，覆盖两条故障栈。
            if (!forwarded) {
                var chunk = level.getChunkSource().getChunkNow(MOVING.getX() >> 4, MOVING.getZ() >> 4);
                ChunkSerializer.write(level, chunk);
            } else {
                ((RedstoneActivation.Owner) level).player_to_player$redstone().beforeBlockEntities(level);
            }
            if (active.get(0) != this || pending.get(pending.size() - 1) != this)
                throw new IllegalStateException("休眠占位项被调换");
        } finally {
            active.remove(this);
            pending.remove(this);
        }
    }

    @Override public void onInitialize() {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (phase < 0 || !MetadataClient.isSimulationReady()) return;
            try {
                advance(server.overworld());
            } catch (Throwable error) {
                error.printStackTrace();
                failures.add(error.toString());
                finish();
            }
        });
    }

    private void advance(ServerLevel level) {
        switch (phase) {
            case 0 -> {
                if (FabricLoader.getInstance().isModLoaded("p2p_redstone_live")) {
                    ticket(level, true);
                    phase = 30;
                    return;
                }
                if (FabricLoader.getInstance().isModLoaded("p2p_redstone_receive")) {
                    // 另一台计算服不共享静态字段或区块对象，只能从中心读入最后一轮释放的数据。
                    GroupRuntime.setTickFrozen(true);
                    ticket(level, true);
                    phase = 20;
                    return;
                }
                // 保留一处真实 /forceload，避免无人维度 300 刻后按原版停掉方块实体。
                level.setChunkForced(0, 0, true);
                ticket(level, true);
                phase++;
            }
            case 1 -> {
                if (!ready(level, CONTROL) || !ready(level, MOVING)) return;
                for (BlockPos base : List.of(CONTROL, MOVING)) build(level, base);
                phase++;
            }
            case 2 -> {
                frozenAt = level.getGameTime();
                var piston = (PistonMovingBlockEntity) level.getBlockEntity(MOVING.east(2));
                if (piston == null || piston.getProgress(1) != 0.5F || piston.getProgress(0) != 0)
                    throw new IllegalStateException("未在第一步运动截取活塞");
                for (BlockPos base : List.of(CONTROL, MOVING)) armHoppers(level, base);
                compare(level);
                order = schedule(level);
                level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(CONTROL), 3, CONTROL);
                checkPortal(level, 300);
                GroupRuntime.setTickFrozen(true);
                ticket(level, false);
                phase++;
            }
            case 3, 7 -> {
                // 确认旧 holder 和中心授权已经离开，防止快速折返复用旧区块使测试假通过。
                if (!released(level)) return;
                ticket(level, true);
                phase++;
            }
            case 4 -> {
                if (!ready(level, MOVING)) return;
                checkSleepingTickers(level);
                if (level.getGameTime() != frozenAt) throw new IllegalStateException("冻结时推进了世界时钟");
                checkPortal(level, 300);
                compare(level);
                if (!level.getBlockTicks().hasScheduledTick(MOVING.above(10), Blocks.STONE))
                    failures.add("第一轮演算前丢失待解包任务的去重键");
                if (!forwarded) {
                    // 新主刚完成加载、还没执行第一个世界刻，又要继续交给下一台机器。
                    // 已安装但没有实际推进的漏斗不能退回临时的区块注册顺序。
                    forwarded = true;
                    ticket(level, false);
                    phase = 3;
                    return;
                }
                GroupRuntime.setTickFrozen(false);
                phase++;
            }
            case 5 -> {
                ++resumed;
                compare(level);
                if (resumed == 1) {
                    var task = restored(level);
                    if (task.subTickOrder() != order || task.triggerTick() != frozenAt + 6000)
                        failures.add("交接计划刻改变 " + task);
                    checkPortal(level, 299);
                    level.getChunkSource().removeRegionTicket(TicketType.PORTAL, new ChunkPos(CONTROL), 3, CONTROL);
                }
                if (resumed == 4) {
                    if (!level.getBlockState(CONTROL.east(2)).is(Blocks.STONE))
                        throw new IllegalStateException("原版对照没有推动石头");
                    for (BlockPos base : List.of(CONTROL, MOVING)) {
                        level.setBlockAndUpdate(base.west(), Blocks.AIR.defaultBlockState());
                        level.setBlockAndUpdate(base.west().south(3), Blocks.AIR.defaultBlockState());
                    }
                }
                if (resumed <= 12) {
                    // 每个采样点都再做一轮真实释放和读回，覆盖伸出末刻、刚撤电但尚未处理
                    // 方块事件、回缩中途和中继器下降沿。持续加载的对照列不撤销任何票据。
                    GroupRuntime.setTickFrozen(true);
                    ticket(level, false);
                    phase = 40;
                    return;
                }
                if (resumed >= 13) {
                    // 对照列的活塞和中继器均已停止。排除种子地形地下流体等后台计划刻，
                    // 仅操作本次独立的编码结果，不移除真实世界的任何任务。
                    var control = level.getChunkSource().getChunkNow(0, 0);
                    var saved = ChunkSerializer.write(level, control);
                    for (String key : List.of("block_ticks", "fluid_ticks")) {
                        saved.getList(key, 10).clear();
                        saved.getCompound("player_to_player:scheduled").remove(key);
                    }
                    var snapshot = ChunkState.attach(level, control.getPos(), saved);
                    var timing = snapshot.getCompound(ChunkState.KEY).getCompound("timing");
                    if (!timing.contains("tickers") || timing.contains("block_ticks") || timing.contains("fluid_ticks"))
                        throw new IllegalStateException("未能隔离空闲漏斗的调度信息 " + timing);
                    if (stable != null && !stable.equals(timing)) failures.add("空闲漏斗让严格帧每刻重新传输整列");
                    stable = timing;
                }
                if (resumed < 14) return;
                if (!level.getBlockState(CONTROL.east()).is(Blocks.STONE))
                    throw new IllegalStateException("原版对照没有拉回石头");
                if (level.getBlockState(CONTROL.south(3).east()).getValue(BlockStateProperties.POWERED))
                    throw new IllegalStateException("原版对照中继器未断电");
                level.setBlockAndUpdate(MOVING.west(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                phase++;
            }
            case 6 -> {
                // 再次在相同的 0.5 进度退出。这里使用原版 /tick freeze 精确选刻，
                // P2P 没有进入移交状态，票据消失后应完全遵循普通存档的行为。
                var piston = (PistonMovingBlockEntity) level.getBlockEntity(MOVING.east(2));
                if (piston == null || piston.getProgress(1) != 0.5F) throw new IllegalStateException("普通卸载取样点偏移");
                frozenAt = level.getGameTime();
                level.getServer().tickRateManager().setFrozen(true);
                ticket(level, false);
                phase++;
            }
            case 8 -> {
                if (!ready(level, MOVING)) return;
                var task = restored(level);
                trace.append("ordinary=").append(task.subTickOrder()).append('\n');
                if (task.subTickOrder() >= 0)
                    failures.add("普通卸载仍沿用在线交接序号 " + task.subTickOrder());
                var piston = (PistonMovingBlockEntity) level.getBlockEntity(MOVING.east(2));
                if (piston == null || piston.getProgress(1) != 0 || piston.getProgress(0) != 0)
                    failures.add("真实卸载后不应给活塞额外补一刻");
                level.getServer().tickRateManager().setFrozen(false);
                phase++;
            }
            case 9 -> {
                long step = level.getGameTime() - frozenAt;
                trace.append("reload+").append(step).append(" ").append(signal(level, MOVING)).append('\n');
                if (step < 3) {
                    var piston = (PistonMovingBlockEntity) level.getBlockEntity(MOVING.east(2));
                    if (piston == null || piston.getProgress(1) != step * 0.5F)
                        failures.add("普通重载后活塞运动偏差 " + step);
                    return;
                }
                if (step != 3 || !level.getBlockState(MOVING.east(2)).is(Blocks.STONE))
                    failures.add("普通重载后应在第三刻落下石头");
                level.setBlockAndUpdate(TORCH.below(), Blocks.STONE.defaultBlockState());
                level.setBlockAndUpdate(TORCH, Blocks.REDSTONE_TORCH.defaultBlockState());
                powerTorch(level, true);
                torchTime = level.getGameTime();
                phase++;
            }
            case 10 -> {
                long step = level.getGameTime() - torchTime;
                if (step == 27) build(level, SECOND);
                if (step % 2 != 0) return;
                boolean on = step % 4 == 0;
                if (lit(level) != on) throw new IllegalStateException("红石火把未按原版两刻翻转 " + step);
                powerTorch(level, on);
                if (step < 28) return;
                // 七次熄灭后，第八次断电计划已在队列中。新 JVM 没有本地火把历史可借用。
                armHoppers(level, SECOND);
                // 在方块事件阶段之后通电，下一刻才会推动石头。换主时应只存在一个待处理事件。
                level.setBlockAndUpdate(EVENT, Blocks.STICKY_PISTON.defaultBlockState()
                        .setValue(BlockStateProperties.FACING, Direction.EAST));
                level.setBlockAndUpdate(EVENT.east(), Blocks.STONE.defaultBlockState());
                level.setBlockAndUpdate(EVENT.west(), Blocks.REDSTONE_BLOCK.defaultBlockState());
                if (!level.getBlockState(EVENT.east()).is(Blocks.STONE))
                    throw new IllegalStateException("待交接活塞在事件阶段之前移动");
                // 交替排入带唯一编号的事件，分列卸载不应让剩余事件序号随着队列缩短而前移。
                for (int i = 0; i < 6; ++i) level.blockEvent(EVENT.east(i % 2).above(4), Blocks.STONE, i, 573);
                trace.append("source ").append(signal(level, SECOND)).append(" torch=7\n");
                GroupRuntime.setTickFrozen(true);
                ticket(level, false);
                phase++;
            }
            case 11 -> {
                if (!released(level)) return;
                if (((LevelStateAccess) level).player_to_player$blockEvents().stream()
                        .anyMatch(event -> event.pos().equals(EVENT)))
                    failures.add("已经交还的待处理活塞事件仍留在旧主队列");
                finish();
            }
            case 20 -> {
                if (!ready(level, MOVING)) return;
                trace.append("received ").append(signal(level, SECOND)).append('\n');
                var piston = (PistonMovingBlockEntity) level.getBlockEntity(SECOND.east(2));
                if (piston == null || piston.getProgress(1) != 0.5F || piston.getProgress(0) != 0
                        || piston.getLastTicked() != level.getGameTime()) failures.add("跨进程活塞进度或最近移动刻丢失");
                if (!lit(level)) failures.add("冻结交接期间火把提前熄灭");
                var events = ((LevelStateAccess) level).player_to_player$blockEvents().stream()
                        .filter(event -> event.paramB() == 573).map(event -> event.paramA()).toList();
                trace.append("events=").append(events).append('\n');
                if (!events.equals(List.of(0, 1, 2, 3, 4, 5))) failures.add("逐列移交时事件相对顺序被改写");
                verifyActivation(level);
                torchTime = level.getGameTime();
                GroupRuntime.setTickFrozen(false);
                // 只供电一游戏刻的黏性活塞会吐块。交接完成后立即撤电，检验原版短脉冲分支。
                level.setBlockAndUpdate(SECOND.west(), Blocks.AIR.defaultBlockState());
                phase++;
            }
            case 21 -> {
                long step = level.getGameTime() - torchTime;
                verifyEvent(level, step);
                if (step == 1 && !signal(level, SECOND).endsWith("diamond/emerald"))
                    failures.add("跨进程漏斗争用顺序改变");
                if ((step == 1 || step == 4) && !level.getBlockState(SECOND.east(2)).is(Blocks.STONE))
                    failures.add("跨进程短脉冲没有保留吐块结果 " + step);
                if (step == 2) {
                    if (lit(level)) failures.add("第八次翻转延时不等于两刻");
                    powerTorch(level, false);
                }
                if (step == 1 || step == 2 || step == 4 || step == 161 || step == 162)
                    trace.append("torch+").append(step).append(" lit=").append(lit(level)).append('\n');
                if (step == 4 && lit(level)) {
                    failures.add("换主清空了火把历史，第八次熄灭后没有烧毁");
                    finish();
                } else if (step == 161 && lit(level)) failures.add("火把烧毁提前结束");
                else if (step == 162) {
                    if (!lit(level)) failures.add("烧毁 160 刻后未重新点亮");
                    // 相反方向的对照。七次熄灭后普通卸载超过 60 游戏刻，旧计数应过期。
                    torchTime = level.getGameTime();
                    powerTorch(level, true);
                    phase++;
                }
            }
            case 22 -> {
                long step = level.getGameTime() - torchTime;
                if (step % 2 != 0) return;
                if (lit(level) != (step % 4 == 0)) throw new IllegalStateException("过期对照未完成七次翻转");
                if (step < 28) powerTorch(level, step % 4 == 0);
                else {
                    torchTime = level.getGameTime();
                    ticket(level, false);
                    phase++;
                }
            }
            case 23 -> {
                if (!released(level) || level.getGameTime() - torchTime < 65) return;
                ticket(level, true);
                phase++;
            }
            case 24 -> {
                if (!ready(level, MOVING)) return;
                powerTorch(level, true);
                torchTime = level.getGameTime();
                phase++;
            }
            case 25 -> {
                long step = level.getGameTime() - torchTime;
                if (step == 2) {
                    if (lit(level)) failures.add("普通重载后未熄灭");
                    powerTorch(level, false);
                }
                if (step == 4) {
                    if (!lit(level)) failures.add("普通卸载错误地暂停了火把历史");
                    trace.append("expired+4 lit=").append(lit(level)).append('\n');
                    finish();
                }
            }
            case 30 -> observeLive(level);
            case 40 -> {
                if (!released(level)) return;
                ticket(level, true);
                phase++;
            }
            case 41 -> {
                if (!ready(level, MOVING)) return;
                compare(level);
                GroupRuntime.setTickFrozen(false);
                phase = 5;
            }
        }
    }

    /** 实际接管时新主可能已在运行。只读已出现的 FULL 区块，不能为了测试同步等到整机就绪。 */
    private void observeLive(ServerLevel level) {
        var source = level.getChunkSource();
        if (firstMotion == Long.MIN_VALUE) {
            trace.append("waiting@").append(level.getGameTime());
            for (int x : new int[]{-32, -31}) {
                var full = source.getChunkNow(x, 0);
                long key = ChunkPos.asLong(x, 0);
                trace.append(" col=").append(x).append(" ticking=").append(source.isPositionTicking(key))
                        .append(" entities=").append(level.areEntitiesLoaded(key));
                if (full != null) {
                    var tasks = (LevelChunkTicks<Block>) full.getBlockTicks();
                    trace.append(" delays=").append(tasks.getAll().filter(t -> t.pos().getY() >= TORCH.getY())
                            .map(t -> t.triggerTick() - level.getGameTime()).sorted().toList());
                }
            }
            trace.append('\n');
        }
        if (source.getChunkNow(-32, 0) == null || source.getChunkNow(-31, 0) == null) return;
        String current = signal(level, SECOND);
        if (firstMotion == Long.MIN_VALUE) {
            if (current.startsWith("sticky_piston 0.0>0.5") && current.endsWith("air/air")
                    && current.contains("00 observer=false") && lit(level)) return;
            firstMotion = level.getGameTime();
        }
        int step = Math.toIntExact(level.getGameTime() - firstMotion + 1);
        verifyEvent(level, step);
        trace.append("live+").append(step).append(" ready=").append(ready(level, SECOND))
                .append(' ').append(current).append(" torch=").append(lit(level)).append('\n');
        if (!vanilla(step).equals(current) || lit(level) != (step == 1)) failures.add("未冻结接收端第 " + step + " 刻偏差");
        if (step == 2) powerTorch(level, false);
        if (step == 4) {
            level.setBlockAndUpdate(SECOND.west(), Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(SECOND.west().south(3), Blocks.AIR.defaultBlockState());
        }
        if (step == 14) {
            // 本轮让中心继续接管真实 /forceload 及其邻列，和普通的末位玩家离服区分开。
            level.setChunkForced(-32, 0, true);
            finish();
        }
    }

    private void verifyEvent(ServerLevel level, long step) {
        if (step <= 2) {
            if (!(level.getBlockEntity(EVENT.east(2)) instanceof PistonMovingBlockEntity piston)
                    || piston.getProgress(1) != step * 0.5F)
                failures.add("接管后的首个待处理方块事件错位 " + step);
        } else if (step == 3 && !level.getBlockState(EVENT.east(2)).is(Blocks.STONE))
            failures.add("待处理的跨列活塞未推到终点");
    }

    private void checkPortal(ServerLevel level, int expected) {
        var state = new CompoundTag();
        var pos = new ChunkPos(CONTROL);
        ChunkTickets.capture(level, pos, state);
        int remaining = ChunkTickets.read(pos, state).portals().stream().filter(p -> p.key().equals(CONTROL))
                .findFirst().map(ChunkTickets.Portal::remainingTicks).orElse(-1);
        trace.append("portal=").append(remaining).append('\n');
        if (remaining != expected) failures.add("冻结期间消耗传送门寿命，期望 " + expected + " 实际 " + remaining);
    }

    /** 单独构造一个不挂载到世界的 FULL 存档，精确模拟取到 NBT 后等七刻才开始方块演算。 */
    private void verifyActivation(ServerLevel level) {
        var pos = new ChunkPos(712, -111);
        var at = new BlockPos(pos.getMinBlockX() + 3, 180, pos.getMinBlockZ() + 1);
        var chunk = new LevelChunk(level, pos);
        long now = level.getGameTime();
        chunk.getBlockTicks().schedule(new ScheduledTick<>(Blocks.REPEATER, at, now + 2,
                TickPriority.VERY_HIGH, level.nextSubTickCount()));
        chunk.getFluidTicks().schedule(new ScheduledTick<>(Fluids.WATER, at.above(), now + 5,
                TickPriority.NORMAL, level.nextSubTickCount()));
        // 同一维度普通卸载时 blockEvents 不被原版移走。本地两列之间的先后也应当不变。
        var queue = ((LevelStateAccess) level).player_to_player$blockEvents();
        level.blockEvent(at, Blocks.PISTON, 0, 1);
        level.blockEvent(SECOND.above(9), Blocks.PISTON, 1, 2);
        var original = List.copyOf(queue);
        var unload = ChunkState.unloadSnapshot(level, chunk);
        ChunkState.install(level, pos, Optional.of(unload));
        if (!List.copyOf(queue).equals(original)) failures.add("普通卸载后维度内待处理方块事件被挪到了队尾");
        queue.removeIf(event -> event.pos().equals(at) || event.pos().equals(SECOND.above(9)));
        var tag = ChunkState.snapshot(level, chunk);
        // 本轮是独立来源，不能与此前加载的真实机器共用时间基准。
        var origin = java.util.UUID.randomUUID();
        tag.getCompound(ChunkState.KEY).getCompound("timing").putUUID("origin", origin);
        ChunkState.install(level, pos, Optional.of(tag));
        var copy = ((ImposterProtoChunk) ChunkSerializer.read(level, level.getPoiManager(), pos, tag)).getWrapped();
        long activated = now + 7;
        copy.unpackTicks(activated);
        var block = ((LevelChunkTicks<Block>) copy.getBlockTicks()).getAll().findFirst().orElseThrow();
        var fluid = ((LevelChunkTicks<Fluid>) copy.getFluidTicks()).getAll().findFirst().orElseThrow();
        trace.append("remaining=").append(block.triggerTick() - activated).append('/')
                .append(fluid.triggerTick() - activated).append('\n');
        if (block.triggerTick() != activated + 2 || fluid.triggerTick() != activated + 5)
            failures.add("从申请到激活的加载等待吞掉了计划刻延时");
        ChunkState.forget(level, pos.toLong());

        // 同批快照还可能含有相隔很远的另一台机器。它没有和前一台一起获准演算，
        // 不能因同源同刻而从前一台的激活时刻开始计时。
        var far = new ChunkPos(-712, 111);
        var independent = new LevelChunk(level, far);
        var other = new BlockPos(far.getMinBlockX(), 100, far.getMinBlockZ());
        independent.getBlockTicks().schedule(new ScheduledTick<>(Blocks.REPEATER, other, now + 2,
                TickPriority.VERY_HIGH, level.nextSubTickCount()));
        var later = ChunkState.snapshot(level, independent);
        later.getCompound(ChunkState.KEY).getCompound("timing").putUUID("origin", origin);
        ChunkState.install(level, far, Optional.of(later));
        var loaded = ((ImposterProtoChunk) ChunkSerializer.read(level, level.getPoiManager(), far, later)).getWrapped();
        loaded.unpackTicks(activated + 12);
        var remaining = ((LevelChunkTicks<Block>) loaded.getBlockTicks()).getAll().findFirst().orElseThrow()
                .triggerTick() - (activated + 12);
        if (remaining != 2) failures.add("远处独立机器共用了早先的激活时间，剩余 " + remaining);
        ChunkState.forget(level, far.toLong());
    }

    private static boolean lit(ServerLevel level) {
        return level.getBlockState(TORCH).getValue(BlockStateProperties.LIT);
    }

    private static void powerTorch(ServerLevel level, boolean powered) {
        // 火把检查其正下方的供电，直接替换支撑方块，避免用弱充能的侧方红石块。
        level.setBlockAndUpdate(TORCH.below(), (powered ? Blocks.REDSTONE_BLOCK : Blocks.STONE).defaultBlockState());
        if (level.hasSignal(TORCH.below(), Direction.DOWN) != powered)
            throw new IllegalStateException("火把支撑未按预期供电");
    }

    private static void ticket(ServerLevel level, boolean add) {
        var pos = new ChunkPos(MOVING);
        var source = level.getChunkSource();
        if (add) source.addRegionTicket(TicketType.FORCED, pos, 2, pos);
        else source.removeRegionTicket(TicketType.FORCED, pos, 2, pos);
    }

    private static boolean ready(ServerLevel level, BlockPos base) {
        for (var pos : List.of(new ChunkPos(base), new ChunkPos(base.east()))) {
            if (!level.getChunkSource().isPositionTicking(pos.toLong()) || !level.areEntitiesLoaded(pos.toLong()))
                return false;
        }
        return true;
    }

    private static boolean released(ServerLevel level) {
        for (var pos : List.of(new ChunkPos(MOVING), new ChunkPos(MOVING.east()))) {
            var key = new ChunkKey("minecraft:overworld", pos.x, pos.z);
            if (level.getChunkSource().getChunkNow(pos.x, pos.z) != null || GroupRuntime.claims().isClaimed(key))
                return false;
        }
        return true;
    }

    private static long schedule(ServerLevel level) {
        long rank = level.nextSubTickCount();
        level.getBlockTicks().schedule(new ScheduledTick<>(Blocks.STONE, MOVING.above(10),
                level.getGameTime() + 6000, TickPriority.HIGH, rank));
        return rank;
    }

    private static ScheduledTick<Block> restored(ServerLevel level) {
        var pos = new ChunkPos(MOVING);
        var ticks = (LevelChunkTicks<Block>) level.getChunkSource().getChunkNow(pos.x, pos.z).getBlockTicks();
        return ticks.getAll().filter(t -> t.pos().equals(MOVING.above(10))).findFirst().orElseThrow();
    }

    private static void build(ServerLevel level, BlockPos base) {
        level.setBlockAndUpdate(base, Blocks.STICKY_PISTON.defaultBlockState()
                .setValue(BlockStateProperties.FACING, Direction.EAST));
        level.setBlockAndUpdate(base.east(), Blocks.STONE.defaultBlockState());
        // 第一个中继器和活塞同时获电，第二个中继器在另一列，过渡中必须保留剩余延时。
        var repeater = Blocks.REPEATER.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST)
                .setValue(BlockStateProperties.DELAY, 2);
        for (int i = 0; i < 2; ++i) {
            var at = base.south(3).east(i);
            level.setBlockAndUpdate(at.below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(at, repeater);
        }
        level.setBlockAndUpdate(base.west().south(3), Blocks.REDSTONE_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(base.west(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        // 侦测器的上升沿跨过快照，下降沿由接管端的原版计划刻继续驱动。
        level.setBlockAndUpdate(base.east().north(2), Blocks.OBSERVER.defaultBlockState()
                .setValue(BlockStateProperties.FACING, Direction.WEST));
        level.setBlockAndUpdate(base.north(2), Blocks.STONE.defaultBlockState());
        // 两对漏斗分别按左右、右左顺序注册。每对争抢同一容器的最后一个空槽，
        // 这样无论哪个区块先返回，都不能靠恰好相同的区块到达顺序蒙混过关。
        for (int row = 0; row < 2; ++row) {
            var center = base.above(4 + 2 * row).east();
            level.setBlockAndUpdate(center, Blocks.BARREL.defaultBlockState());
            var barrel = (Container) level.getBlockEntity(center);
            for (int i = 1; i < barrel.getContainerSize(); i++)
                barrel.setItem(i, new ItemStack(Items.STONE, 64));
            for (int dx : row == 0 ? new int[]{-1, 1} : new int[]{1, -1})
                level.setBlockAndUpdate(center.east(dx), Blocks.HOPPER.defaultBlockState()
                        .setValue(BlockStateProperties.FACING_HOPPER, dx < 0 ? Direction.EAST : Direction.WEST));
        }
        var comparator = base.above(4).east().south();
        level.setBlockAndUpdate(comparator.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(comparator, Blocks.COMPARATOR.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH));
    }

    private static void armHoppers(ServerLevel level, BlockPos base) {
        for (int y : new int[]{4, 6}) {
            var left = (Container) level.getBlockEntity(base.above(y));
            var right = (Container) level.getBlockEntity(base.above(y).east(2));
            left.setItem(0, new ItemStack(Items.DIAMOND));
            right.setItem(0, new ItemStack(Items.EMERALD));
        }
    }

    private void compare(ServerLevel level) {
        String expected = signal(level, CONTROL);
        String actual = signal(level, MOVING);
        trace.append(phase).append('/').append(resumed).append(" ").append(expected).append(" | ").append(actual).append('\n');
        if (!expected.equals(actual)) failures.add("第 " + phase + "/" + resumed + " 步与连续演算不同");
        if (!actual.equals(vanilla(resumed))) failures.add("与独立原版服样本不同 " + resumed);
        if (resumed == 1 && !expected.endsWith("diamond/emerald"))
            throw new IllegalStateException("漏斗对照组未按相反顺序争用 " + expected);
    }

    /** 独立的未装 Fabric 的 1.20.4 专用服使用 /tick step 实测，见 docs/REDSTONE_TRANSFERS.md。 */
    private static String vanilla(int step) {
        String piston = switch (step) {
            case 0 -> "sticky_piston 0.0>0.5* 0.0>0.5*";
            case 1 -> "sticky_piston 0.5>1.0* 0.5>1.0*";
            case 2, 3, 4 -> "sticky_piston piston_head stone";
            case 5 -> "0.0>0.5* 0.0>0.5* air";
            case 6 -> "0.5>1.0* 0.5>1.0* air";
            default -> "sticky_piston stone air";
        };
        return piston + " " + (step >= 3 && step < 8 ? "1" : "0") + (step >= 7 && step < 12 ? "1" : "0")
                + " observer=" + (step == 1 || step == 2) + " comparator=" + (step < 3 ? 0 : 14)
                + (step == 0 ? " air/air" : " diamond/emerald");
    }

    private static String signal(ServerLevel level, BlockPos base) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < 3; ++i) {
            var at = base.east(i);
            if (level.getBlockEntity(at) instanceof PistonMovingBlockEntity piston) {
                result.append(piston.getProgress(0)).append('>').append(piston.getProgress(1))
                        .append(piston.getLastTicked() == level.getGameTime() ? '*' : '-');
            } else result.append(level.getBlockState(at).getBlock().getDescriptionId().replace("block.minecraft.", ""));
            result.append(' ');
        }
        for (int i = 0; i < 2; ++i)
            result.append(level.getBlockState(base.south(3).east(i)).getValue(BlockStateProperties.POWERED) ? '1' : '0');
        result.append(" observer=").append(level.getBlockState(base.east().north(2))
                .getValue(BlockStateProperties.POWERED));
        var comparator = base.above(4).east().south();
        result.append(" comparator=").append(level.getSignal(comparator, Direction.NORTH));
        for (int y : new int[]{4, 6}) {
            var barrel = (Container) level.getBlockEntity(base.above(y).east());
            result.append(y == 4 ? ' ' : '/').append(barrel.getItem(0).getItem().toString());
        }
        return result.toString();
    }

    private void finish() {
        phase = -1;
        GroupRuntime.setTickFrozen(false);
        try {
            var root = FabricLoader.getInstance().getGameDir();
            var tmp = Files.writeString(root.resolve("redstone-result.tmp"),
                    (failures.isEmpty() ? "OK " : "FAIL " + failures) + "\n" + trace);
            Files.move(tmp, root.resolve("redstone-result.txt"), StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException error) {
            throw new IllegalStateException(error);
        }
    }
}
