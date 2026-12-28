package imsng.player_to_player.runtime;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.metadata.MetadataClient;
import imsng.player_to_player.registry.ChunkKey;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HopperBlockEntity;

import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** 真实末地门碰撞。一个向下穿过门面的沙子和一个横穿的掉落物都只有一刻接触机会。 */
public final class EndMachineProbe implements ModInitializer {
    private static final BlockPos DOOR = new BlockPos(6, 180, 6);
    private static final BlockPos LANDING = DOOR.south(2);
    private static final ChunkPos EXIT = new ChunkPos(ServerLevel.END_SPAWN_POINT);
    private boolean warm;
    private boolean reopen;
    private boolean reloaded;
    private UUID canceled;
    private int stage;
    private long sent;
    private UUID sand;
    private UUID dust;
    private UUID landedSand;
    private UUID landedDust;
    private boolean waiting;
    private int readyTicks;
    private final StringBuilder trace = new StringBuilder();

    @Override public void onInitialize() {
        warm = FabricLoader.getInstance().isModLoaded("p2p_end_hot");
        reopen = FabricLoader.getInstance().isModLoaded("p2p_end_reopen");
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (stage < 0 || !MetadataClient.isSimulationReady()) return;
            try { step(server.overworld(), server.getLevel(Level.END)); }
            catch (Throwable failure) {
                failure.printStackTrace();
                done("FAIL " + failure);
            }
        });
    }

    private static boolean ready(ServerLevel end) {
        for (int x = EXIT.x - 1; x <= EXIT.x + 1; x++)
            for (int z = EXIT.z - 1; z <= EXIT.z + 1; z++)
                if (!GroupRuntime.claims().isClaimed(new ChunkKey("minecraft:the_end", x, z))
                        || end.getChunkSource().getChunkNow(x, z) == null) return false;
        return true;
    }

    private void step(ServerLevel level, ServerLevel end) {
        switch (stage) {
            case 0 -> {
                level.setChunkForced(0, 0, true);
                if (warm) end.getChunkSource().addRegionTicket(TicketType.FORCED, EXIT, 1, EXIT);
                stage++;
            }
            case 1 -> {
                if (!level.isPositionEntityTicking(DOOR) || !level.areEntitiesLoaded(ChunkPos.asLong(DOOR))
                        || warm && !ready(end)) return;
                if (!warm && ready(end)) throw new IllegalStateException("冷启动对照的末地平台已提前加载");
                level.setBlockAndUpdate(DOOR, Blocks.END_PORTAL.defaultBlockState());
                level.setBlockAndUpdate(DOOR.below(9), Blocks.STONE.defaultBlockState());
                var falling = FallingBlockEntity.fall(level, DOOR.above(), Blocks.SAND.defaultBlockState());
                falling.setDeltaMovement(0, -1.1, 0);
                sand = falling.getUUID();
                var item = new ItemEntity(level, 5.5, 180.45, 6.5, new ItemStack(Items.REDSTONE), 1, 0, 0);
                item.setNoGravity(true);
                if (!level.addFreshEntity(item)) throw new IllegalStateException("末地测试掉落物创建失败");
                dust = item.getUUID();
                // 第二扇门正下方紧贴漏斗。原版落沙在这一刻同时接触地面与门，目标端有一个
                // 沙实体，原来的堆栈还会完成入口侧的着地分支。漏斗收到沙子，不能抢走过门物品。
                level.setBlockAndUpdate(LANDING.below(), Blocks.HOPPER.defaultBlockState());
                level.setBlockAndUpdate(LANDING, Blocks.END_PORTAL.defaultBlockState());
                var grounded = FallingBlockEntity.fall(level, LANDING.above(), Blocks.SAND.defaultBlockState());
                grounded.setDeltaMovement(0, -1.1, 0);
                landedSand = grounded.getUUID();
                var cargo = new ItemEntity(level, 5.5, 180.45, 8.5, new ItemStack(Items.EMERALD), 1, 0, 0);
                cargo.setNoGravity(true);
                if (!level.addFreshEntity(cargo)) throw new IllegalStateException("漏斗上方的物料创建失败");
                landedDust = cargo.getUUID();
                if (!warm) {
                    // 第三个物品碰到另一扇门后将门拆除，不得在旧请求成功时从空中换维。
                    level.setBlockAndUpdate(DOOR.south(4), Blocks.END_PORTAL.defaultBlockState());
                    var removed = new ItemEntity(level, 5.5, 180.45, 10.5, new ItemStack(Items.IRON_INGOT), 0.8, 0, 0);
                    removed.setNoGravity(true);
                    if (!level.addFreshEntity(removed)) throw new IllegalStateException("拆门对照物品创建失败");
                    canceled = removed.getUUID();
                }
                sent = level.getGameTime();
                stage++;
            }
            case 2 -> {
                long tick = level.getGameTime() - sent;
                var first = end.getEntity(sand);
                var second = end.getEntity(dust);
                if (canceled != null) {
                    if (tick == 1) level.setBlockAndUpdate(DOOR.south(4), Blocks.AIR.defaultBlockState());
                    if (end.getEntity(canceled) != null) throw new IllegalStateException("拆除的末地门仍在传送");
                    if (tick == 2 && (level.getEntity(canceled) == null || level.getEntity(canceled).getX() < 6.8))
                        throw new IllegalStateException("拆门后没有恢复运动");
                }
                if (tick <= 2 || tick % 20 == 0 || first != null || second != null) {
                    trace.append("t=").append(tick).append(" ready=").append(ready(end))
                            .append(" sand=").append(first == null ? level.getEntity(sand) : first)
                            .append(" item=").append(second == null ? level.getEntity(dust) : second).append('\n');
                }
                var hopper = (HopperBlockEntity) level.getBlockEntity(LANDING.below());
                if (hopper == null) throw new IllegalStateException("末地门下的漏斗丢失");
                if (!ready(end)) {
                    waiting = true;
                    if (!hopper.isEmpty() || level.getEntity(landedDust) == null || level.getEntity(landedSand) == null)
                        throw new IllegalStateException("等待授权期间漏斗吸走了过门物品或提前结算了着地 " + hopper.getItem(0));
                    if (first != null || second != null) throw new IllegalStateException("未获准便把机器实体写入末地");
                    if (reopen && !reloaded && tick == 2) {
                        GroupRuntime.setTickFrozen(true);
                        level.setChunkForced(0, 0, false);
                        stage = 3;
                    }
                    if (tick > 700) done("FAIL 末地申请没有完成");
                    return;
                }
                if (first == null || second == null || end.getEntity(landedSand) == null || end.getEntity(landedDust) == null) {
                    // 目的地也可能在本刻实体阶段之后才完成装载，允许下一次原版演算消费。
                    if (++readyTicks > 1) done("FAIL 末地门加载期间错过穿越");
                    return;
                }
                if (warm && tick != 1 || !warm && !waiting) throw new IllegalStateException("未命中指定落点时序");
                if (!(first instanceof FallingBlockEntity block) || !block.getBlockState().is(Blocks.SAND)
                        || !(second instanceof ItemEntity item) || !item.getItem().is(Items.REDSTONE)
                        || level.getEntity(sand) != null || level.getEntity(dust) != null)
                    throw new IllegalStateException("状态错误或源世界残留副本");
                if (!(end.getEntity(landedSand) instanceof FallingBlockEntity grounded)
                        || !grounded.getBlockState().is(Blocks.SAND) || grounded.time != 1
                        || Math.abs(grounded.getDeltaMovement().y) > 1.0E-6
                        || !(end.getEntity(landedDust) instanceof ItemEntity cargo) || !cargo.getItem().is(Items.EMERALD)
                        || cargo.getAge() != 0 || level.getEntity(landedSand) != null || level.getEntity(landedDust) != null
                        || !hopper.getItem(0).is(Items.SAND) || hopper.getItem(0).getCount() != 1)
                    throw new IllegalStateException("着地穿门没有保留原版两侧结果 " + hopper.getItem(0));
                for (int i = 1; i < hopper.getContainerSize(); ++i)
                    if (!hopper.getItem(i).isEmpty()) throw new IllegalStateException("原版着地分支多执行了一次");
                trace.append("landingTime=").append(grounded.time).append(" sourceSand=1 portalCargo=1\n");
                trace.append("sandTime=").append(block.time).append(" vy=").append(block.getDeltaMovement().y)
                        .append(" itemAge=").append(item.getAge()).append(" vx=").append(item.getDeltaMovement().x);
                if (block.time != 1 || Math.abs(block.getDeltaMovement().y + 1.14) > 1.0E-6
                        || item.getAge() != 0 || Math.abs(item.getDeltaMovement().x - 1) > 1.0E-6)
                    throw new IllegalStateException("等待期间继续推进了物品或落沙的运动");
                done("OK ");
            }
            case 3 -> {
                if (level.getChunkSource().getChunkNow(0, 0) != null
                        || GroupRuntime.claims().isClaimed(new ChunkKey("minecraft:overworld", 0, 0))) return;
                level.setChunkForced(0, 0, true);
                stage = 4;
            }
            case 4 -> {
                if (!level.isPositionEntityTicking(DOOR) || !level.areEntitiesLoaded(ChunkPos.asLong(DOOR))) return;
                if (level.getEntity(sand) == null || level.getEntity(dust) == null
                        || level.getEntity(landedSand) == null || level.getEntity(landedDust) == null)
                    throw new IllegalStateException("交权期间丢失末地门物料");
                reloaded = true;
                trace.append("reloaded=true\n");
                GroupRuntime.setTickFrozen(false);
                stage = 2;
            }
        }
    }

    private void done(String status) {
        stage = -1;
        var root = FabricLoader.getInstance().getGameDir();
        try {
            var tmp = Files.writeString(root.resolve("redstone-result.tmp"), status + "\n" + trace);
            Files.move(tmp, root.resolve("redstone-result.txt"), StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
    }
}
