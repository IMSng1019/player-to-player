package imsng.player_to_player.runtime;

import com.mojang.serialization.Codec;
import imsng.player_to_player.api.ChunkDataAdapter;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.RedstoneActivation;
import imsng.player_to_player.group.RedstoneEntities;
import imsng.player_to_player.metadata.MetadataClient;
import imsng.player_to_player.mixin.LevelStateAccess;
import imsng.player_to_player.registry.ChunkKey;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.MinecartHopper;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.SculkSensorBlockEntity;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.vibrations.VibrationInfo;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 两列争抢、静止掉落物第 40 刻合并和下界门实际跨维度，共用同一轮交接。 */
public final class MachineEntityProbe implements ModInitializer, ChunkDataAdapter.Timed {
    private static final BlockPos PORTAL = new BlockPos(8, 168, 11);
    private static final BlockPos BLINK = PORTAL.north(6);
    private static final BlockPos EXIT = new BlockPos(5, 105, 6);
    private static final BlockPos SENSOR = new BlockPos(12, 207, 6);
    private static final ChunkPos AREA = new ChunkPos(0, 0);
    private static final UUID FIRST = id(1), SECOND = id(2), TRAVELER = id(3), PULSE = id(4);
    private final List<String> failures = new ArrayList<>();
    private final List<String> trace = new ArrayList<>();
    private int phase;
    private boolean receiver;
    private boolean sending;
    private boolean cold;
    private long thaw;
    private int heldTicks;
    private boolean ordinary;
    private int ageAtUnload;
    private UUID survivor;

    private static UUID id(int n) {
        return new UUID(83759, n);
    }

    // 这些值只经过 Fabric 标准存档入口。下方金织适配器只存 delay，不能帮测试回填附件。
    private AttachmentType<Integer> attachment;
    private int remaining;
    private int resumes;
    private long due;

    @Override public Optional<CompoundTag> save(ServerLevel level, ChunkPos pos) {
        if (level.dimension() != Level.OVERWORLD || !AREA.equals(pos) || remaining == 0) return Optional.empty();
        var data = new CompoundTag();
        data.putInt("delay", due == 0 ? remaining : (int) Math.max(0, due - level.getGameTime()));
        return Optional.of(data);
    }

    @Override public void load(ServerLevel level, ChunkPos pos, int version, Optional<CompoundTag> tag) {
        if (level.dimension() == Level.OVERWORLD && AREA.equals(pos)) {
            remaining = tag.map(data -> data.getInt("delay")).orElse(0);
            if (awaitingActivation(level, pos) != (receiver && !ordinary && remaining > 0))
                throw new IllegalStateException("不能区分普通读档与本机交接");
        }
    }

    @Override public void resume(ServerLevel level, ChunkPos pos, long lastCompletedTick) {
        if (level.dimension() != Level.OVERWORLD || !AREA.equals(pos) || !level.getServer().isSameThread())
            throw new IllegalStateException("定时器在错误的列或线程恢复");
        if (awaitingActivation(level, pos)) throw new IllegalStateException("回调发生在接管之前");
        ++resumes;
        due = lastCompletedTick + remaining;
    }

    @Override public void onInitialize() {
        ChunkDataAdapter.register(new ResourceLocation("p2p_machine", "pulse"), 1, this);
        attachment = AttachmentRegistry.createPersistent(new ResourceLocation("independent_mod", "charge"), Codec.INT);
        cold = FabricLoader.getInstance().isModLoaded("p2p_material_cold");
        receiver = cold || FabricLoader.getInstance().isModLoaded("p2p_material_target");
        sending = FabricLoader.getInstance().isModLoaded("p2p_material_source");
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (phase < 0 || !MetadataClient.isSimulationReady()) return;
            try {
                advance(server.overworld(), server.getLevel(Level.NETHER));
            } catch (Throwable failure) {
                failure.printStackTrace();
                failures.add(failure.toString());
                finish();
            }
        });
    }

    private static boolean ready(ServerLevel level, BlockPos pos) {
        long key = ChunkPos.asLong(pos);
        return level.getChunkSource().isPositionTicking(key) && level.isPositionEntityTicking(pos)
                && level.areEntitiesLoaded(key);
    }

    private static void ticket(ServerLevel level, boolean add) {
        if (add) level.getChunkSource().addRegionTicket(TicketType.FORCED, AREA, 3, AREA);
        else level.getChunkSource().removeRegionTicket(TicketType.FORCED, AREA, 3, AREA);
    }

    private void advance(ServerLevel level, ServerLevel nether) {
        switch (phase) {
            case 0 -> {
                if (receiver && !cold) GroupRuntime.setTickFrozen(true);
                ticket(level, true);
                if (!cold) nether.setChunkForced(0, 0, true);
                phase++;
            }
            case 1 -> {
                if (!ready(level, PORTAL) || !ready(level, PORTAL.east(10)) || !cold && !ready(nether, EXIT)) {
                    if (cold && level.getEntity(FIRST) instanceof ItemEntity early && early.tickCount != 39)
                        throw new IllegalStateException("一侧实体尚未就绪时另一侧已提前执行 " + early.tickCount);
                    return;
                }
                if (!cold) frame(nether, EXIT);
                if (receiver) {
                    if (!level.getBlockState(PORTAL).is(Blocks.NETHER_PORTAL))
                        throw new IllegalStateException("下界门未从中心恢复");
                    inspect(level);
                    if (!cold) delayRightCartActivation(level);
                    thaw = level.getGameTime();
                    if (!cold) GroupRuntime.setTickFrozen(false);
                    phase = 4;
                    return;
                }
                frame(level, PORTAL);
                frame(level, BLINK);
                spawn(level, FIRST, Items.GOLD_INGOT, 4.4, 176.1, 4.5);
                phase = 2;
            }
            case 2 -> {
                var item = (ItemEntity) level.getEntity(FIRST);
                if (item.tickCount < 38) return;
                if (item.tickCount != 38) throw new IllegalStateException("错过第 38 刻");
                // 实际与传送门方块接触。原版 ItemEntity 本刻记下门位置，下一刻才执行换维。
                spawn(level, TRAVELER, Items.REDSTONE, PORTAL.getX() + 0.5, PORTAL.getY() + 0.1, PORTAL.getZ() + 0.5);
                spawn(level, PULSE, Items.EMERALD, BLINK.getX() + 0.5, BLINK.getY() + 0.1, BLINK.getZ() + 0.5);
                // 放在同一石面上的四个掉落物使用相同的原版四刻检查相位。
                // 解码后新分配的数字 ID 一般连续，不能用它们代替原来的检查相位。
                for (int i = 0; i < 4; ++i) {
                    var floor = new BlockPos(2 + i * 2, 179, 13);
                    level.setBlockAndUpdate(floor, Blocks.STONE.defaultBlockState());
                    ItemEntity sample;
                    do {
                        sample = new ItemEntity(level, floor.getX() + 0.5, 180, 13.5,
                                new ItemStack(Items.LAPIS_LAZULI), 0, 0, 0);
                    } while ((sample.getId() & 3) != 2);
                    sample.setUUID(id(30 + i));
                    if (!level.addFreshEntity(sample)) throw new IllegalStateException("地面物料创建失败");
                }
                phase = 3;
            }
            case 3 -> {
                remaining = 3;
                // 原版已经登记上一轮的门碰撞。红石在随后一次实体刻前熄灭门，仍应完成该次穿越。
                level.setBlockAndUpdate(BLINK, Blocks.AIR.defaultBlockState());
                // 先有真实碰撞，再改变入口底座。等待出口写权不应给源世界多一次吸取机会。
                level.setBlockAndUpdate(BLINK.below(), Blocks.HOPPER.defaultBlockState());
                for (int i = 0; i < 4; ++i) {
                    var sample = level.getEntity(id(30 + i));
                    if (!sample.onGround() || sample.tickCount != 1)
                        throw new IllegalStateException("移去支撑前物品没有实际着地");
                    level.setBlockAndUpdate(new BlockPos(2 + i * 2, 179, 13), Blocks.AIR.defaultBlockState());
                }
                // 模拟一个比接管端多运行很久的世界。候选在本刻产生，下一刻应开始传播。
                level.getServer().getWorldData().overworldData().setGameTime(100019);
                level.setBlockAndUpdate(SENSOR, Blocks.SCULK_SENSOR.defaultBlockState());
                var sensor = (SculkSensorBlockEntity) level.getBlockEntity(SENSOR);
                ((AttachmentTarget) level.getChunkAt(SENSOR)).setAttached(attachment, 801);
                ((AttachmentTarget) sensor).setAttached(attachment, 802);
                ((AttachmentTarget) level.getEntity(TRAVELER)).setAttached(attachment, 803);
                sensor.getVibrationData().getSelectionStrategy().addCandidate(
                        new VibrationInfo(GameEvent.BLOCK_ACTIVATE, 3.0F, Vec3.atCenterOf(SENSOR.west(3)), null),
                        level.getGameTime());
                spawn(level, SECOND, Items.GOLD_INGOT, 4.5, 176.1, 4.5);
                for (int row = 0; row < 2; row++) {
                    for (int side : row == 0 ? new int[]{0, 1} : new int[]{1, 0}) {
                        var cart = new MinecartHopper(level, side == 0 ? 15.4 : 16.6, 182.05, 3.5 + row * 4);
                        cart.setNoGravity(true);
                        cart.setUUID(id(10 + 2 * row + side));
                        if (!level.addFreshEntity(cart)) throw new IllegalStateException("漏斗矿车创建失败");
                    }
                    spawn(level, id(20 + row), Items.DIAMOND, 16, 182.2, 3.5 + row * 4);
                }
                inspect(level);
                if (sending) {
                    GroupRuntime.setTickFrozen(true);
                    ticket(level, false);
                    nether.setChunkForced(0, 0, false);
                    phase = 5;
                } else phase = 4;
            }
            case 4 -> {
                var sensor = (SculkSensorBlockEntity) level.getBlockEntity(SENSOR);
                var vibration = sensor.getVibrationData();
                var activation = ((RedstoneActivation.Owner) level).player_to_player$redstone();
                if (activation.waiting(AREA.toLong()) || activation.waiting(ChunkPos.asLong(1, 0))) {
                    // 地形可见不代表相关的全部活动列都就绪。在此期间任何一个环节抢跑都算偏差。
                    trace.add("deferred=" + level.getGameTime());
                    if (resumes != 0) failures.add("同源列未就绪时提前恢复了模组定时器");
                    if (level.getEntity(FIRST) == null || level.getEntity(FIRST).tickCount != 39
                            || vibration.getCurrentVibration() != null || count(level, 10) + count(level, 11)
                            + count(level, 12) + count(level, 13) != 0)
                        throw new IllegalStateException("同源列仍在等待时，物品、矿车或传感器提前推进");
                    return;
                }
                if (receiver) {
                    trace.add("modTimer=" + (due - level.getGameTime()) + " resumes=" + resumes);
                    if (remaining != 3 || resumes != 1 || due - level.getGameTime() != 2)
                        failures.add("自定义机器没有从实际演算刻续算剩余时间");
                }
                trace.add("sensorTime=" + level.getGameTime() + " remaining=" + vibration.getTravelTimeInTicks());
                if (vibration.getCurrentVibration() == null || vibration.getTravelTimeInTicks() != 2)
                    failures.add("换主后候选振动没有在第一刻开始传播");
                for (int row = 0; row < 2; ++row) {
                    int left = count(level, 10 + row * 2);
                    int right = count(level, 11 + row * 2);
                    trace.add("cart" + row + "=" + left + "/" + right);
                    if (left != 1 - row || right != row) failures.add("漏斗矿车争抢顺序改变 " + row);
                }
                int falling = 0;
                for (int i = 0; i < 4; ++i) {
                    var sample = level.getEntity(id(30 + i));
                    if (sample.getY() < 180 && sample.tickCount == 2) ++falling;
                }
                trace.add("fallingAfterSupportRemoved=" + falling);
                if (falling != 4) failures.add("移去支撑后掉落物的四刻运动节拍改变 " + falling);
                var a = (ItemEntity) level.getEntity(FIRST);
                var b = (ItemEntity) level.getEntity(SECOND);
                int gold = (a == null ? 0 : a.getItem().getCount()) + (b == null ? 0 : b.getItem().getCount());
                trace.add("merged=" + (a == null || b == null) + " gold=" + gold);
                if ((a != null && b != null) || gold != 2) failures.add("静止掉落物未在第 40 刻合并");
                var traveler = nether.getEntity(TRAVELER);
                if (cold && traveler == null) {
                    thaw = level.getGameTime() - 1;
                    phase = 6;
                    return;
                }
                if (cold && level.getGameTime() - thaw < 8)
                    failures.add("冷下界等待阻塞了整轮世界演算");
                verifyPulse(level, nether);
                trace.add("crossed=" + (traveler != null) + " original=" + (level.getEntity(TRAVELER) != null));
                if (!(traveler instanceof ItemEntity moved) || !moved.getItem().is(Items.REDSTONE)
                        || !moved.isOnPortalCooldown() || level.getEntity(TRAVELER) != null)
                    failures.add("已进入传送门的掉落物未在第一刻跨维度");
                verifyAttachment(traveler, 803, "下界物品");
                if (receiver && !cold && failures.isEmpty()) {
                    // 用原版冻结固定卸载帧。实体 Age 会正常落盘，而普通重载应恢复原版的 tickCount=0。
                    var merged = a != null ? a : b;
                    survivor = merged.getUUID();
                    ageAtUnload = merged.getAge();
                    ordinary = true;
                    level.getServer().tickRateManager().setFrozen(true);
                    ticket(level, false);
                    phase = 7;
                    return;
                }
                finish();
            }
            case 5 -> {
                if (GroupRuntime.claims().isClaimed(new ChunkKey("minecraft:the_nether", 0, 0))) return;
                for (int x : new int[]{0, 1}) {
                    var key = new ChunkKey("minecraft:overworld", x, 0);
                    if (GroupRuntime.claims().isClaimed(key) || level.getChunkSource().getChunkNow(x, 0) != null) return;
                }
                finish();
            }
            case 7 -> {
                for (int x : new int[]{0, 1}) {
                    var key = new ChunkKey("minecraft:overworld", x, 0);
                    if (GroupRuntime.claims().isClaimed(key) || level.getChunkSource().getChunkNow(x, 0) != null) return;
                }
                ticket(level, true);
                phase++;
            }
            case 8 -> {
                if (!ready(level, PORTAL) || !ready(level, PORTAL.east(10))) return;
                var item = (ItemEntity) level.getEntity(survivor);
                if (item == null || item.getAge() != ageAtUnload || item.tickCount != 0 || item.getItem().getCount() != 2)
                    failures.add("真正卸载时错误地保留在线实体状态或丢失物品");
                if (resumes != 1) failures.add("普通重载不应再次触发模组接管回调");
                verifyAttachment(level.getChunkAt(SENSOR), 801, "普通重载区块");
                verifyAttachment(level.getBlockEntity(SENSOR), 802, "普通重载方块实体");
                for (int i = 0; i < 4; ++i) {
                    var drop = level.getEntity(id(30 + i));
                    if (drop == null || drop.tickCount != 0
                            || ((RedstoneEntities.ItemPhase) drop).player_to_player$groundPhase() != (drop.getId() & 3))
                        failures.add("真实卸载残留了在线物品的检查相位");
                }
                trace.add("ordinaryAge=" + ageAtUnload + " ticks=" + (item == null ? -1 : item.tickCount));
                level.getServer().tickRateManager().setFrozen(false);
                finish();
            }
            case 6 -> {
                long elapsed = level.getGameTime() - thaw;
                var moved = nether.getEntity(TRAVELER);
                var still = level.getEntity(TRAVELER);
                if (elapsed % 20 == 0) {
                    var holders = ((imsng.player_to_player.mixin.ChunkMapSplitAccess) nether.getChunkSource().chunkMap)
                            .player_to_player$updatingChunks();
                    var stats = new java.util.TreeMap<String, Integer>();
                    for (int x = -2; x <= 2; ++x) for (int z = -2; z <= 2; ++z) {
                        var holder = holders.get(ChunkPos.asLong(x, z));
                        String status = holder == null ? "absent" : holder.getTicketLevel() + "/"
                                + (holder.getLastAvailableStatus() == null ? "pending" : holder.getLastAvailableStatus().toString());
                        if (x == 0 && z == 0) status = "center=" + status;
                        stats.merge(status, 1, Integer::sum);
                    }
                    trace.add("tick=" + elapsed + " held=" + heldTicks + " " + stats);
                }
                if (moved == null && elapsed < 240) {
                    if (still == null) return; // 已交给目标索引，可能到本轮结束才可见
                    if (still.tickCount == 1) {
                        ++heldTicks;
                        return;
                    }
                    failures.add("等待下界落点时物品在源世界继续老化或消失");
                    finish();
                    return;
                }
                if (resumes != 1) failures.add("模组恢复回调重复执行");
                verifyAttachment(moved, 803, "延迟下界物品");
                verifyPulse(level, nether);
                trace.add("waitingTicks=" + elapsed + " crossed=" + (moved != null) + " original=" + (still != null));
                if (heldTicks < 8 || !(moved instanceof ItemEntity item) || !item.getItem().is(Items.REDSTONE)
                        || !item.isOnPortalCooldown() || still != null) failures.add("冷下界穿越失败或阻塞主线程");
                finish();
            }
        }
    }

    /**
     * 模拟实体列已经装入、右列稍晚一轮才提升到 ENTITY_TICKING 的顺序。
     * 只让原版活动表先看到西列，绝不执行矿车 tick 或改变它们在空间索引里的位置。
     * 随后的争抢仍完全由原版漏斗矿车决定，冷接管场景另保留真实的异步区块到达过程。
     */
    private void delayRightCartActivation(ServerLevel level) {
        var list = ((LevelStateAccess) level).player_to_player$entityTicks();
        var right = List.of(level.getEntity(id(11)), level.getEntity(id(13)));
        for (var cart : right) {
            if (!list.contains(cart)) throw new IllegalStateException("右列矿车尚未进入原版活动表");
            list.remove(cart);
        }
        var activation = ((RedstoneActivation.Owner) level).player_to_player$redstone();
        activation.beforeEntities(list, entity -> { });
        right.forEach(list::add);
        trace.add("delayedEntityActivation=true");
    }

    private void verifyPulse(ServerLevel level, ServerLevel nether) {
        var moved = nether.getEntity(PULSE);
        var hopper = (net.minecraft.world.level.block.entity.HopperBlockEntity) level.getBlockEntity(BLINK.below());
        if (hopper == null || !hopper.isEmpty()) failures.add("等待出口期间物品被入口漏斗吸走");
        trace.add("extinguishedPortalCrossed=" + (moved != null));
        if (!(moved instanceof ItemEntity item) || !item.getItem().is(Items.EMERALD)
                || !item.isOnPortalCooldown() || level.getEntity(PULSE) != null)
            failures.add("熄灭下界门错误地取消了前一刻已经发生的接触");
    }

    private void verifyAttachment(Object value, int expected, String location) {
        int actual = value instanceof AttachmentTarget target ? target.getAttachedOrElse(attachment, -1) : -1;
        trace.add("fabric=" + actual);
        if (actual != expected) failures.add(location + "丢失持久附件，实际值 " + actual);
    }

    private void inspect(ServerLevel level) {
        verifyAttachment(level.getChunkAt(SENSOR), 801, "主世界区块");
        verifyAttachment(level.getBlockEntity(SENSOR), 802, "感测体");
        verifyAttachment(level.getEntity(TRAVELER), 803, "入口物品");
        if (level.getBlockState(BLINK).is(Blocks.NETHER_PORTAL) || level.getEntity(PULSE) == null)
            failures.add("脉冲下界门或进门的物品状态不正确");
        var before = (ItemEntity) level.getEntity(FIRST);
        trace.add("tick=" + before.tickCount + " age=" + before.getAge());
        if (before.getAge() != 39 || before.tickCount != 39) failures.add("实体刻相位丢失");
        if (level.getEntity(TRAVELER) == null) failures.add("接触传送门的物品未留在源世界");
    }

    private static int count(ServerLevel level, int n) {
        var cart = (MinecartHopper) level.getEntity(id(n));
        return cart.getItem(0).getCount();
    }

    private static void spawn(ServerLevel level, UUID id, Item item, double x, double y, double z) {
        var value = new ItemEntity(level, x, y, z, new ItemStack(item), 0, 0, 0);
        value.setUUID(id);
        value.setNoGravity(true);
        if (!level.addFreshEntity(value)) throw new IllegalStateException("掉落物创建失败");
    }

    private static void frame(ServerLevel level, BlockPos bottom) {
        for (int dx = -2; dx <= 3; ++dx) for (int dy = -1; dy <= 3; ++dy) {
            var p = bottom.offset(dx, dy, 0);
            for (int dz = -1; dz <= 1; ++dz) level.setBlock(p.south(dz), Blocks.AIR.defaultBlockState(), 2);
            if (dx >= -1 && dx <= 2 && (dx == -1 || dx == 2 || dy == -1 || dy == 3))
                level.setBlockAndUpdate(p, Blocks.OBSIDIAN.defaultBlockState());
        }
        level.setBlockAndUpdate(bottom, Blocks.FIRE.defaultBlockState());
        if (!level.getBlockState(bottom).is(Blocks.NETHER_PORTAL)) throw new IllegalStateException("下界门未点燃");
    }

    private void finish() {
        phase = -1;
        GroupRuntime.setTickFrozen(false);
        try {
            var root = FabricLoader.getInstance().getGameDir();
            var tmp = Files.writeString(root.resolve("redstone-result.tmp"),
                    (failures.isEmpty() ? "OK " : "FAIL " + failures) + "\n" + String.join("\n", trace));
            Files.move(tmp, root.resolve("redstone-result.txt"), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) { throw new IllegalStateException(failure); }
    }
}
