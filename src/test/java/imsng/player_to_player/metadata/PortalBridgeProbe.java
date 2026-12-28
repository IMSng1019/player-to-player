package imsng.player_to_player.metadata;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.registry.ChunkKey;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ComparatorBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** 入口与出口分别由两个真实主端占用。唯一的合并触发源是物料穿门引发的跨维度区块申请。 */
public final class PortalBridgeProbe implements ModInitializer {
    private static final BlockPos ENTRY = new BlockPos(772, 174, 4);
    private static final BlockPos EXIT = new BlockPos(100, 105, 5);
    private static final BlockPos PLATE = new BlockPos(103, 50, 0);
    private final StringBuilder history = new StringBuilder();
    private boolean source;
    private boolean end;
    private boolean landing;
    private boolean reverse;
    private int stacks;
    private int perStack;
    private UUID sand;
    private int phase;
    private int waited;
    private int observed;

    @Override public void onInitialize() {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (phase < 0 || !GroupRuntime.isManagedServer(server) || !MetadataClient.isSimulationReady()) return;
            var root = FabricLoader.getInstance().getGameDir();
            try { step(server, root); }
            catch (Exception error) {
                error.printStackTrace();
                finish(root, "FAIL " + error);
            }
        });
    }

    private static UUID itemId(int index) {
        return new UUID(41051, 91420L + index);
    }

    private String result() {
        return "OK " + stacks * perStack + " redstone, " + stacks + (stacks == 1 ? " UUID" : " UUIDs");
    }

    private static void load(ServerLevel level, BlockPos cell) {
        var chunk = new ChunkPos(cell);
        level.getChunkSource().addRegionTicket(TicketType.FORCED, chunk, 2, chunk);
    }

    private void step(MinecraftServer server, Path root) throws Exception {
        if (phase == 0) {
            if (!Files.isRegularFile(root.resolve("machine-arm"))) return;
            var config = Files.readString(root.resolve("machine-arm")).split("-");
            source = config[0].equals("source");
            landing = config[1].equals("landing");
            end = landing || config[1].equals("end");
            reverse = config[1].equals("reverse");
            stacks = Integer.parseInt(config[2]);
            // 单个非满组验证具体物品数。批量使用满组，以免原版合堆改变用于追踪的实体集合。
            perStack = stacks == 1 ? 17 : 64;
        }
        ServerLevel from = reverse ? server.getLevel(Level.NETHER) : server.overworld();
        ServerLevel destination = server.getLevel(end ? Level.END : reverse ? Level.OVERWORLD : Level.NETHER);
        from.resetEmptyTime();
        destination.resetEmptyTime();
        var level = source ? from : destination;
        var entry = reverse ? EXIT : ENTRY;
        var exit = end ? ServerLevel.END_SPAWN_POINT : reverse ? ENTRY : EXIT;
        var at = source ? entry : exit;
        if (phase == 0) {
            load(level, at);
            phase = 1;
            return;
        }
        switch (phase) {
            case 1 -> {
                if (!level.isPositionEntityTicking(at) || !level.areEntitiesLoaded(ChunkPos.asLong(at))) return;
                if (!end) frame(level, at);
                else if (source) {
                    if (landing) {
                        level.setBlockAndUpdate(ENTRY.below(2), Blocks.STONE.defaultBlockState());
                        level.setBlockAndUpdate(ENTRY.below(2).south(), Blocks.STONE.defaultBlockState());
                        level.setBlockAndUpdate(ENTRY.below(), Blocks.HOPPER.defaultBlockState());
                        level.setBlockAndUpdate(ENTRY.below().south(), Blocks.COMPARATOR.defaultBlockState()
                                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH));
                    }
                    level.setBlockAndUpdate(ENTRY, Blocks.END_PORTAL.defaultBlockState());
                    level.setBlockAndUpdate(ENTRY.below(9), Blocks.STONE.defaultBlockState());
                    var block = FallingBlockEntity.fall(level, ENTRY.above(), Blocks.SAND.defaultBlockState());
                    block.setDeltaMovement(0, -1.1, 0);
                    sand = block.getUUID();
                } else buildReceiver(level);
                if (!source) {
                    Files.createFile(root.resolve("machine-ready"));
                    phase = 3;
                    return;
                }
                for (int i = 0; i < stacks; ++i) {
                    var item = new ItemEntity(level, at.getX() + (end ? -0.5 : 0.5),
                            at.getY() + (end ? 0.45 : 0.1), at.getZ() + 0.5,
                            new ItemStack(Items.REDSTONE, perStack), end ? 1 : 0, 0, 0);
                    item.setUUID(itemId(i));
                    item.setNoGravity(true);
                    if (!level.addFreshEntity(item)) throw new IllegalStateException("进门物料生成失败");
                }
                phase = 2;
            }
            case 2 -> {
                if (GroupRuntime.isTickFrozen() || GroupRuntime.writerRetired()) return;
                for (int i = 0; i < stacks; ++i) {
                    var id = itemId(i);
                    if (!(from.getEntity(id) instanceof ItemEntity item) || item.getItem().getCount() != perStack
                            || item.tickCount != 1 || item.getAge() != (end ? 0 : 1) || destination.getEntity(id) != null)
                        throw new IllegalStateException("未获权时物料丢失、抢跑或在两边同时出现 " + i);
                }
                if (landing && !((HopperBlockEntity) from.getBlockEntity(ENTRY.below())).isEmpty())
                    throw new IllegalStateException("等待期间入口漏斗已经收到物品");
                if (end && (!(from.getEntity(sand) instanceof FallingBlockEntity block) || block.time != 1
                        || Math.abs(block.getDeltaMovement().y + (landing ? 0 : 1.14)) > 1.0E-6))
                    throw new IllegalStateException("合并等待中落沙继续移动或消失");
                if (++waited == 6) Files.createFile(root.resolve("machine-ready"));
            }
            case 3 -> {
                for (int i = 0; i < stacks; ++i)
                    if (destination.getEntity(itemId(i)) != null) throw new IllegalStateException("目标端在提交前已经收到了物料");
                if (!Files.isRegularFile(root.resolve("machine-adopt"))) return;
                load(from, entry);
                phase = 4;
            }
            case 4 -> {
                if (!(destination.getEntity(itemId(0)) instanceof ItemEntity item)) {
                    if (observed > 0) throw new IllegalStateException("物料到达后消失");
                    for (int i = 1; i < stacks; ++i)
                        if (destination.getEntity(itemId(i)) != null) throw new IllegalStateException("批次内物品分刻到达");
                    return;
                }
                // 逐个匹配 UUID 和数量，不能用不同实体的一次丢失和一次重复抵消。
                for (int i = 0; i < stacks; ++i) {
                    var id = itemId(i);
                    if (!(destination.getEntity(id) instanceof ItemEntity moved) || from.getEntity(id) != null
                            || !moved.getItem().is(Items.REDSTONE) || moved.getItem().getCount() != perStack
                            || (!end && !moved.isOnPortalCooldown())
                            || (end && (moved.getAge() != item.getAge() || !moved.position().equals(item.position()))))
                        throw new IllegalStateException("物料未在同一刻完整穿门 " + i);
                }
                int count = 0;
                for (var entity : destination.getAllEntities())
                    if (entity instanceof ItemEntity drop && drop.getItem().is(Items.REDSTONE))
                        count += drop.getItem().getCount();
                if (count != stacks * perStack || !GroupRuntime.claims().isClaimed(
                        new ChunkKey(from.dimension().location().toString(), entry.getX() >> 4, entry.getZ() >> 4)))
                    throw new IllegalStateException("跨组换维次数、物品总数或写权异常");
                ++observed;
                if (end) checkReceiver(from, destination, item, root);
                else if (observed == 12) finish(root, result() + ", one destination, 12 ticks");
            }
        }
    }

    /** 平台外的一块木质压力板连接红石灯。原版重建末地平台时不会擦除接收机。 */
    private static void buildReceiver(ServerLevel level) {
        for (var at : BlockPos.betweenClosed(PLATE.offset(0, -1, -1), PLATE.offset(5, 2, 1)))
            level.setBlock(at, Blocks.AIR.defaultBlockState(), 2);
        level.setBlockAndUpdate(PLATE.below(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(PLATE, Blocks.OAK_PRESSURE_PLATE.defaultBlockState());
        level.setBlockAndUpdate(PLATE.south(), Blocks.REDSTONE_LAMP.defaultBlockState());
        level.setBlockAndUpdate(PLATE.east(2), Blocks.OBSIDIAN.defaultBlockState());
    }

    /** 1.20.4 独立原版服 /tick step 逐刻记录。出口已有实体演算票，进入末地这一刻也要移动一次。 */
    private void checkReceiver(ServerLevel from, ServerLevel level, ItemEntity item, Path root) {
        var landed = level.getBlockState(new BlockPos(100, 49, 0)).is(Blocks.SAND);
        var powered = level.getBlockState(PLATE).getValue(BlockStateProperties.POWERED);
        var lit = level.getBlockState(PLATE.south()).getValue(BlockStateProperties.LIT);
        history.append(observed).append(" age=").append(item.getAge()).append(" x=").append(item.getX())
                .append(" sand=").append(landed).append(" plate=").append(powered).append(" lamp=").append(lit);
        if (landing) {
            var hopper = (HopperBlockEntity) from.getBlockEntity(ENTRY.below());
            var reader = (ComparatorBlockEntity) from.getBlockEntity(ENTRY.below().south());
            int signal = reader.getOutputSignal();
            history.append(" sourceSand=").append(hopper.countItem(Items.SAND)).append(" signal=").append(signal);
            if (hopper.countItem(Items.SAND) != 1 || hopper.countItem(Items.REDSTONE) != 0
                    || signal != (observed < 3 ? 0 : 1))
                throw new IllegalStateException("换主后入口漏斗或比较器与原版不符 " + history);
        }
        history.append('\n');
        double x = switch (observed) {
            case 1 -> 101.5;
            case 2 -> 102.48000001907349;
            case 3 -> 103.44040005645752;
            case 4 -> 104.38159211141205;
            default -> 104.875;
        };
        // 有漏斗支撑时，落沙以零竖直速度穿门，第 7 刻才落地。无支撑时第 1 刻已落地。
        if (landed != (!landing || observed >= 7) || item.getAge() != observed || Math.abs(item.getX() - x) > 1.0E-6
                || item.getY() != 50 || item.getZ() != 0.5
                || powered != (observed >= 3 && observed < 23) || lit != (observed >= 3 && observed < 27))
            throw new IllegalStateException("接管后的末地接收机与原版逐刻结果不符 " + history);
        if (observed == 30) finish(root, result() + (landing ? ", source comparator" : "")
                + ", sand, pressure plate and lamp\n" + history);
    }

    private static void frame(ServerLevel level, BlockPos bottom) {
        for (int dx = -2; dx <= 3; ++dx) for (int dy = -1; dy <= 3; ++dy) {
            var p = bottom.offset(dx, dy, 0);
            for (int dz = -1; dz <= 1; ++dz) level.setBlock(p.south(dz), Blocks.AIR.defaultBlockState(), 2);
            if (dx >= -1 && dx <= 2 && (dx == -1 || dx == 2 || dy == -1 || dy == 3))
                level.setBlockAndUpdate(p, Blocks.OBSIDIAN.defaultBlockState());
        }
        level.setBlockAndUpdate(bottom, Blocks.FIRE.defaultBlockState());
        if (!level.getBlockState(bottom).is(Blocks.NETHER_PORTAL)) throw new IllegalStateException("无法点燃下界门");
    }

    private void finish(Path root, String status) {
        phase = -1;
        try {
            Path temporary = Files.writeString(root.resolve("machine-result.tmp"), status);
            Files.move(temporary, root.resolve("machine-result"), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) { throw new IllegalStateException(error); }
    }
}
