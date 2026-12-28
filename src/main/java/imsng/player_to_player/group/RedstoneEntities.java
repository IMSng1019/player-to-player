package imsng.player_to_player.group;

import imsng.player_to_player.mixin.EntityPortalAccess;
import imsng.player_to_player.mixin.EntityTickListAccess;
import imsng.player_to_player.mixin.LevelStateAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityTickList;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * 实体的 Age、PortalCooldown 和坐标均交给原版。另行保存未落盘的 tickCount、同刻执行顺序
 * 及刚发生的传送门碰撞。例如静止物品按 tickCount % 40 归并，Age 相同并不能保持这个时刻。
 * 只在所属维度的主线程访问实体。附属记录不进入原版 entities MCA 或第三方实体存档。
 */
public final class RedstoneEntities {
    static final String ACTORS = "actors";

    /** 只传递四刻周期内的相位。即使多次换主也以第一次捕获的节拍为准。 */
    public interface ItemPhase {
        int player_to_player$groundPhase();
        void player_to_player$groundPhase(int phase);
    }

    private record Slot(RedstoneOrder.Cycle cycle, int rank) { }
    private record Pending(RedstoneOrder.Cycle cycle, Map<UUID, CompoundTag> entries) { }
    private final Long2ObjectOpenHashMap<Pending> pending = new Long2ObjectOpenHashMap<>();
    private final Map<Entity, Slot> attached = new WeakHashMap<>();
    private final Map<UUID, CompoundTag> snapshot = new HashMap<>();
    private boolean frozen;
    private boolean orderDue;
    private long capturedAt = Long.MIN_VALUE;
    private int capturedSize = -1;

    private static boolean participates(Entity entity) {
        if (entity instanceof Player) return false;
        var portal = (EntityPortalAccess) entity;
        return entity instanceof ItemEntity || entity instanceof AbstractMinecart || entity instanceof FallingBlockEntity
                || entity instanceof PrimedTnt || entity instanceof Projectile || entity instanceof Boat
                || entity instanceof ArmorStand || portal.player_to_player$insidePortal()
                || portal.player_to_player$portalTime() > 0;
    }

    /**
     * 票据降级可能先把矿车移出活动列表，再由 ChunkMap 写回。必须在降级前记录次序。
     * 只留小型值对象，不让被卸载的实体或世界被缓存强引用。
     */
    void freeze(ServerLevel level) {
        if (frozen) return;
        capturedSize = -1;
        collect(level);
        frozen = true;
    }

    void begin() {
        if (frozen) {
            frozen = false;
            snapshot.clear();
            capturedSize = -1;
        }
    }

    private void collect(ServerLevel level) {
        if (frozen) return;
        var list = ((LevelStateAccess) level).player_to_player$entityTicks();
        var active = ((EntityTickListAccess) list).player_to_player$active();
        if (capturedAt == level.getGameTime() && capturedSize == active.size()) return;
        snapshot.clear();
        capturedAt = level.getGameTime();
        capturedSize = active.size();
        int index = 0;
        for (Entity entity : active.values()) {
            int rank = index++;
            if (entity.isRemoved() || !participates(entity)) continue;
            var data = new CompoundTag();
            data.putUUID("uuid", entity.getUUID());
            data.putInt("rank", rank);
            data.putInt("ticks", entity.tickCount);
            if (entity instanceof ItemPhase item)
                data.putByte("groundPhase", (byte) item.player_to_player$groundPhase());
            var access = (EntityPortalAccess) entity;
            if (access.player_to_player$insidePortal() && access.player_to_player$portalEntrance() != null) {
                BlockPos entrance = access.player_to_player$portalEntrance();
                if (near(entrance, entity.getX(), entity.getY(), entity.getZ())) data.putLong("portal", entrance.asLong());
            }
            if (data.contains("portal") || access.player_to_player$portalTime() > 0)
                data.putInt("wait", access.player_to_player$portalTime());
            // 刚刚接触门的那一刻漏斗仍可吸取。只保护已经实际尝试穿门却被授权挡住的物品。
            if (data.contains("portal") && entity instanceof NetherPortalGate.WaitingItem item
                    && item.player_to_player$waitingForExit()) data.putBoolean("heldExit", true);
            var waiting = ((EndPortalTransit.Pending) entity).player_to_player$contact();
            if (waiting != null && near(waiting.door(), entity.getX(), entity.getY(), entity.getZ()))
                data.putLong("endDoor", waiting.door().asLong());
            snapshot.put(entity.getUUID(), data);
        }
    }

    /** 仅交接真实实体列中仍存在的根实体，不依靠运行时数字 ID 跨进程寻找对象。 */
    void capture(ServerLevel level, ChunkPos pos, CompoundTag state, CompoundTag info) {
        if (!state.contains("entities")) return;
        collect(level);
        var old = pending.get(pos.toLong());
        var entries = new ListTag();
        for (Tag raw : state.getCompound("entities").getList("Entities", Tag.TAG_COMPOUND)) {
            var saved = (CompoundTag) raw;
            if (!saved.hasUUID("UUID")) continue;
            UUID id = saved.getUUID("UUID");
            // 未开始演算即再次转交时，不能用临时的解码顺序覆盖源顺序。
            CompoundTag row = old == null ? null : old.entries().get(id);
            if (row == null) row = snapshot.get(id);
            if (row != null) entries.add(row.copy());
        }
        if (!entries.isEmpty()) info.put(ACTORS, entries);
    }

    private static boolean near(BlockPos pos, double x, double y, double z) {
        // 只接受实体所在位置附近的入口，不能借一个伪造的门坐标引起远处同步加载。
        return Math.abs(pos.getX() + 0.5 - x) <= 8 && Math.abs(pos.getY() + 0.5 - y) <= 8
                && Math.abs(pos.getZ() + 0.5 - z) <= 8;
    }

    static void validate(CompoundTag state, CompoundTag info) {
        if (!info.contains(ACTORS)) return;
        var entities = state.getCompound("entities").getList("Entities", Tag.TAG_COMPOUND);
        if (!RedstoneOrder.continuous(info) || !(info.get(ACTORS) instanceof ListTag rows)
                || rows.getElementType() != Tag.TAG_COMPOUND || rows.size() > entities.size())
            throw new IllegalArgumentException("机器实体交接表无效");
        Map<UUID, CompoundTag> byId = new HashMap<>();
        for (Tag raw : entities) {
            var entity = (CompoundTag) raw;
            if (entity.hasUUID("UUID")) byId.put(entity.getUUID("UUID"), entity);
        }
        var ranks = new HashSet<Integer>();
        for (Tag raw : rows) {
            var row = (CompoundTag) raw;
            CompoundTag saved = row.hasUUID("uuid") ? byId.remove(row.getUUID("uuid")) : null;
            if (saved == null || !row.contains("ticks", Tag.TAG_INT) || !row.contains("rank", Tag.TAG_INT)
                    || row.getInt("rank") < 0 || !ranks.add(row.getInt("rank")))
                throw new IllegalArgumentException("实体刻缺少原实体、类型错误或序号重复");
            if (row.contains("groundPhase") && (!row.contains("groundPhase", Tag.TAG_BYTE)
                    || row.getByte("groundPhase") < 0 || row.getByte("groundPhase") > 3))
                throw new IllegalArgumentException("掉落物的运动检查相位无效");
            if (row.contains("heldExit") && (!row.contains("heldExit", Tag.TAG_BYTE)
                    || row.getByte("heldExit") != 1 || !row.contains("portal")))
                throw new IllegalArgumentException("等待出口的物料缺少实际下界门接触");
            if (row.contains("wait") || row.contains("portal")) {
                if (!row.contains("wait", Tag.TAG_INT) || row.getInt("wait") < 0)
                    throw new IllegalArgumentException("传送门等待时间错误");
                var xyz = saved.getList("Pos", Tag.TAG_DOUBLE);
                if (row.contains("portal") && (!row.contains("portal", Tag.TAG_LONG) || xyz.size() != 3
                        || !near(BlockPos.of(row.getLong("portal")), xyz.getDouble(0), xyz.getDouble(1), xyz.getDouble(2))))
                    throw new IllegalArgumentException("门位置与实体不符");
            }
            if (row.contains("endDoor")) {
                var xyz = saved.getList("Pos", Tag.TAG_DOUBLE);
                if (!row.contains("endDoor", Tag.TAG_LONG) || xyz.size() != 3
                        || !near(BlockPos.of(row.getLong("endDoor")), xyz.getDouble(0), xyz.getDouble(1), xyz.getDouble(2)))
                    throw new IllegalArgumentException("等待中的末地门与实体位置不符");
            }
        }
    }

    void install(long key, CompoundTag info) {
        pending.remove(key);
        if (!info.contains(ACTORS)) return;
        var rows = new HashMap<UUID, CompoundTag>();
        for (Tag raw : info.getList(ACTORS, Tag.TAG_COMPOUND)) {
            var row = (CompoundTag) raw;
            rows.put(row.getUUID("uuid"), row);
        }
        pending.put(key, new Pending(new RedstoneOrder.Cycle(info.getUUID("origin"), info.getLong("tick")), rows));
    }

    boolean awaitingActors(long key) {
        return pending.containsKey(key);
    }

    /** 等到块与实体都能演算才消费顺序。之前可能只看到了西列，东列仍在提升加载等级。 */
    void activate(long key) {
        if (pending.remove(key) != null) orderDue = true;
    }

    void forget(long key) {
        pending.remove(key);
    }

    /** 必须晚于实体列代次与 UUID 校验，避免较旧的异步解码结果修改已在运行的实体。 */
    public static void accepted(Entity entity, long key) {
        if (!(entity.level() instanceof ServerLevel level) || entity instanceof Player) return;
        var order = RedstoneActivation.of(level).entities;
        var batch = order.pending.get(key);
        if (batch == null) return;
        var row = batch.entries().get(entity.getUUID());
        if (row == null) return;
        entity.tickCount = row.getInt("ticks");
        if (entity instanceof ItemPhase item && row.contains("groundPhase"))
            item.player_to_player$groundPhase(row.getByte("groundPhase"));
        if (row.contains("wait")) {
            var portal = (EntityPortalAccess) entity;
            portal.player_to_player$portalTime(Math.min(row.getInt("wait"), entity.getPortalWaitTime()));
            if (row.contains("portal")) {
                portal.player_to_player$portalEntrance(BlockPos.of(row.getLong("portal")));
                portal.player_to_player$insidePortal(true);
                if (entity instanceof NetherPortalGate.WaitingItem item)
                    item.player_to_player$waitingForExit(row.getBoolean("heldExit"));
            }
        }
        // 仍由下一次实体演算重新检查入口及目标授权，不从 NBT 直接发起换维。
        if (row.contains("endDoor") && EndPortalTransit.material(entity))
            ((EndPortalTransit.Pending) entity).player_to_player$contact(new EndPortalTransit.Contact(
                    BlockPos.of(row.getLong("endDoor")), entity.getDeltaMovement()));
        order.attached.put(entity, new Slot(batch.cycle(), row.getInt("rank")));
    }

    /** 仅在原版开始遍历前恢复同源槽位。保持每个实例原有的网络 ID、乘坐关系和碰撞索引。 */
    void beforeTick(EntityTickList list) {
        capturedSize = -1;
        if (!orderDue) return;
        orderDue = false;
        var active = ((EntityTickListAccess) list).player_to_player$active();
        var all = new ArrayList<>(active.values());
        Map<RedstoneOrder.Cycle, List<Integer>> groups = new HashMap<>();
        for (int i = 0; i < all.size(); i++) {
            var entity = all.get(i);
            var slot = attached.get(entity);
            if (slot != null && !awaitingActors(entity.chunkPosition().toLong()))
                groups.computeIfAbsent(slot.cycle(), ignored -> new ArrayList<>()).add(i);
        }
        boolean changed = false;
        for (var indices : groups.values()) {
            if (indices.size() < 2) continue;
            var sorted = new ArrayList<Entity>(indices.size());
            for (int index : indices) sorted.add(all.get(index));
            sorted.sort(Comparator.comparingInt(entity -> attached.get(entity).rank()));
            for (int i = 0; i < sorted.size(); i++) {
                Entity value = sorted.get(i);
                changed |= all.set(indices.get(i), value) != value;
            }
        }
        // 此后即使票据降级再升级，也由原版重新安排顺序。不能让另一批交接唤醒已用过的槽位。
        attached.keySet().removeIf(entity -> !awaitingActors(entity.chunkPosition().toLong()));
        if (changed) {
            // 用 EntityTickList 的原版接口改序，不交换实体数字 ID，不改动底层集合实现。
            for (Entity entity : all) list.remove(entity);
            for (Entity entity : all) list.add(entity);
        }
    }
}
