package imsng.player_to_player.group;

import imsng.player_to_player.mixin.DistanceManagerAccess;
import imsng.player_to_player.mixin.TicketAccess;
import imsng.player_to_player.mixin.TicketClockAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ForcedChunksSavedData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 只交接 1.20.4 原版 PortalForcer 创建的 PORTAL 和用户显式 /forceload。
 * 没有源票据就不产生新票据。玩家、传送后临时加载、世代、刷怪和模组的票据
 * 由各自的原版逻辑管理。所有操作均以所在维度主线程为准，NBT 的读写除外。
 */
public final class ChunkTickets {
    private static final String KEY = "tickets";
    private static final int PORTAL_RADIUS = 3;
    // 中心临时运行的 FORCED 不应污染 ForcedChunksSavedData，交回时仍须能捕获此标志。
    // 只登记本次借用的运行时票据对象，按对象身份识别手工移除再创建的同名票据。
    private static final Map<ServerLevel, Map<Long, Ticket<?>>> TEMP_FORCED = new WeakHashMap<>();

    private ChunkTickets() {}

    public record Portal(BlockPos key, int radius, int remainingTicks) {
        public Portal {
            if (key == null || !BlockPos.of(key.asLong()).equals(key) || radius != PORTAL_RADIUS
                    || remainingTicks < 0 || remainingTicks > TicketType.PORTAL.timeout()) {
                throw new IllegalArgumentException("传送门键、原版半径或票据剩余时长无效");
            }
            key = key.immutable();
        }
    }

    public record Snapshot(boolean forced, List<Portal> portals) {
        public Snapshot {
            portals = List.copyOf(portals);
            Set<BlockPos> keys = new HashSet<>();
            for (Portal portal : portals) {
                if (!keys.add(portal.key())) throw new IllegalArgumentException("传送门票据键重复");
            }
        }

        public boolean active() {
            return forced || !portals.isEmpty();
        }
    }

    private static final Snapshot EMPTY = new Snapshot(false, List.of());

    /** 获取原版计时器和实际票据，绝不调用 getChunk 触发新的同步加载。 */
    private static DistanceManager manager(ServerLevel level) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("必须在主线程读取或更新加载票据");
        return level.getChunkSource().chunkMap.getDistanceManager();
    }

    private static long clock(DistanceManager manager) {
        return ((TicketClockAccess) manager).player_to_player$ticketTickCounter();
    }

    private static TicketAccess access(Ticket<?> ticket) {
        return (TicketAccess) (Object) ticket;
    }

    private static boolean vanillaPortal(Ticket<?> ticket) {
        return ticket.getType() == TicketType.PORTAL
                && ticket.getTicketLevel() == ChunkLevel.byStatus(FullChunkStatus.FULL) - PORTAL_RADIUS;
    }

    /**
     * P2P 等待提交或移交时，ServerChunkCache.tick(false) 仍会先给票据时钟加一并清理过期项。
     * 只为仍有效的原版传送门票据同步挪动一刻创建时间，避免机器没运行却失去加载票。
     * 不能重新 addRegionTicket，那会重置整段寿命。也不能停掉整个 purge，否则原版临时票
     * 和登录预加载票无法到期，分离需要等待的真实卸载可能永远不能完成。
     */
    public static void holdPortalsForMaintenance(ServerLevel level) {
        DistanceManager manager = manager(level);
        var entries = ((DistanceManagerAccess) manager).player_to_player$tickets().long2ObjectEntrySet().fastIterator();
        long now = clock(manager);
        while (entries.hasNext()) {
            for (var ticket : entries.next().getValue()) {
                if (!vanillaPortal(ticket)) continue;
                var access = access(ticket);
                long created = access.player_to_player$createdTick();
                long age = now - created;
                if (age >= 0 && age <= TicketType.PORTAL.timeout()) access.player_to_player$setCreatedTick(created + 1);
            }
        }
    }

    /**
     * 原版 Ticket.timedOut 使用 age > timeout，恰好 300 时仍存在，
     * 下次 purge 才会移除。因此剩余 0 有效，不能丢弃或重置为 300。
     */
    static int remaining(long now, long created) {
        long age = now - created;
        if (age < 0 || age > TicketType.PORTAL.timeout()) {
            throw new IllegalStateException("原版传送门票据时钟不一致");
        }
        return Math.toIntExact(TicketType.PORTAL.timeout() - age);
    }

    static long createdAt(long now, Portal portal) {
        // 新进程的计数器可能刚从零开始，负创建时刻正是此时保持原年龄的表示。
        return now - (TicketType.PORTAL.timeout() - portal.remainingTicks());
    }

    public static Set<ChunkPos> activePositions(ServerLevel level) {
        DistanceManager manager = manager(level);
        Set<ChunkPos> result = new HashSet<>();
        for (long key : level.getForcedChunks()) result.add(new ChunkPos(key));
        for (var e : ((DistanceManagerAccess) manager).player_to_player$tickets().long2ObjectEntrySet()) {
            for (Ticket<?> ticket : e.getValue()) {
                if (vanillaPortal(ticket) || (ticket.getType() == TicketType.FORCED
                        && temporary(level, e.getLongKey()) == ticket)) {
                    result.add(new ChunkPos(e.getLongKey()));
                    break;
                }
            }
        }
        return result;
    }

    /** 参数 state 始终为 ChunkState.KEY 下的附属状态。无票据的列不增加任何网络字段。 */
    public static void capture(ServerLevel level, ChunkPos pos, CompoundTag state) {
        DistanceManager manager = manager(level);
        boolean forced = level.getForcedChunks().contains(pos.toLong());
        var tickets = ((DistanceManagerAccess) manager).player_to_player$tickets().get(pos.toLong());
        List<Portal> portals = new ArrayList<>();
        if (tickets != null) {
            for (Ticket<?> ticket : tickets) {
                if (ticket.getType() == TicketType.FORCED && temporary(level, pos.toLong()) == ticket) forced = true;
                if (vanillaPortal(ticket) && access(ticket).player_to_player$key() instanceof BlockPos key) {
                    portals.add(new Portal(key, PORTAL_RADIUS,
                            remaining(clock(manager), access(ticket).player_to_player$createdTick())));
                }
            }
        }
        write(pos, state, new Snapshot(forced, portals));
    }

    static void write(ChunkPos pos, CompoundTag state, Snapshot snapshot) {
        state.remove(KEY);
        if (!snapshot.active()) return;
        CompoundTag encoded = new CompoundTag();
        encoded.putLong("chunk", pos.toLong());
        encoded.putBoolean("forced", snapshot.forced());
        ListTag list = new ListTag();
        for (Portal portal : snapshot.portals()) {
            checkPosition(pos, portal);
            CompoundTag tag = new CompoundTag();
            tag.putLong("key", portal.key().asLong());
            tag.putInt("radius", portal.radius());
            tag.putInt("remaining", portal.remainingTicks());
            list.add(tag);
        }
        encoded.put("portals", list);
        state.put(KEY, encoded);
    }

    /** 停服后的原版可能已清除所有动态票据。只沿用停服前这一字段，其他列采用最后保存结果。 */
    public static void preserve(CompoundTag before, CompoundTag current) {
        Tag saved = before.get(KEY);
        if (saved == null) current.remove(KEY);
        else current.put(KEY, saved.copy());
    }

    public static Snapshot read(ChunkPos pos, CompoundTag state) {
        if (!state.contains(KEY)) return EMPTY;
        if (!(state.get(KEY) instanceof CompoundTag encoded)
                || !encoded.contains("chunk", Tag.TAG_LONG) || encoded.getLong("chunk") != pos.toLong()
                || !encoded.contains("forced", Tag.TAG_BYTE)
                || (encoded.getByte("forced") != 0 && encoded.getByte("forced") != 1)
                || !(encoded.get("portals") instanceof ListTag list)
                || (!list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND)) {
            throw new IllegalArgumentException("加载票据列类型或位置错误");
        }
        List<Portal> portals = new ArrayList<>();
        for (Tag value : list) {
            CompoundTag tag = (CompoundTag) value;
            if (!tag.contains("key", Tag.TAG_LONG) || !tag.contains("radius", Tag.TAG_INT)
                    || !tag.contains("remaining", Tag.TAG_INT)) {
                throw new IllegalArgumentException("传送门票据不完整");
            }
            Portal portal = new Portal(BlockPos.of(tag.getLong("key")), tag.getInt("radius"), tag.getInt("remaining"));
            checkPosition(pos, portal);
            portals.add(portal);
        }
        return new Snapshot(encoded.getBoolean("forced"), portals);
    }

    private static void checkPosition(ChunkPos pos, Portal portal) {
        BlockPos key = portal.key();
        if ((key.getX() >> 4) != pos.x || (key.getZ() >> 4) != pos.z
                || key.getX() < -30_000_000 || key.getX() >= 30_000_000
                || key.getZ() < -30_000_000 || key.getZ() >= 30_000_000) {
            throw new IllegalArgumentException("传送门票据键超出所属区块或世界边界");
        }
    }

    private static Ticket<?> find(DistanceManager manager, ChunkPos pos, BlockPos key) {
        var set = ((DistanceManagerAccess) manager).player_to_player$tickets().get(pos.toLong());
        if (set == null) return null;
        for (Ticket<?> ticket : set) {
            if (key == null ? ticket.getType() == TicketType.FORCED && pos.equals(access(ticket).player_to_player$key())
                    : vanillaPortal(ticket) && key.equals(access(ticket).player_to_player$key())) {
                return ticket;
            }
        }
        return null;
    }

    private static Ticket<?> temporary(ServerLevel level, long key) {
        synchronized (TEMP_FORCED) {
            Map<Long, Ticket<?>> live = TEMP_FORCED.get(level);
            return live == null ? null : live.get(key);
        }
    }

    /** 中心临时运行。绝不通过 setChunkForced 写入或清除中心用户的强制加载清单。 */
    public static Lease install(ServerLevel level, ChunkPos pos, Snapshot snapshot) {
        DistanceManager manager = manager(level);
        for (Portal portal : snapshot.portals()) {
            checkPosition(pos, portal);
            if (level.isOutsideBuildHeight(portal.key())) {
                throw new IllegalArgumentException("传送门票据键超出当前维度高度");
            }
        }
        Lease lease = new Lease(level, pos);
        try {
            if (snapshot.forced()) {
                Ticket<?> existing = find(manager, pos, null);
                if (existing == null) {
                    level.getChunkSource().updateChunkForced(pos, true);
                    lease.forced = find(manager, pos, null);
                    if (lease.forced == null) throw new IllegalStateException("未能安装原版强制加载票据");
                    synchronized (TEMP_FORCED) {
                        TEMP_FORCED.computeIfAbsent(level, ignored -> new HashMap<>()).put(pos.toLong(), lease.forced);
                    }
                }
            }
            for (Portal portal : snapshot.portals()) {
                // addRegionTicket 对同键会刷新原票据；本地已有更新的运行状态时不要覆盖其时钟。
                if (find(manager, pos, portal.key()) != null) continue;
                level.getChunkSource().addRegionTicket(TicketType.PORTAL, pos, portal.radius(), portal.key());
                Ticket<?> added = find(manager, pos, portal.key());
                if (added == null) throw new IllegalStateException("未能安装原版传送门票据");
                lease.portals.put(portal.key(), added);
                access(added).player_to_player$setCreatedTick(createdAt(clock(manager), portal));
            }
            return lease;
        } catch (RuntimeException failure) {
            lease.close();
            throw failure;
        }
    }

    /** Worker 在收到明确的交回决定后调用一次。在原版加载回调中不能调用 setChunkForced 递归加载。 */
    public static void restore(ServerLevel level, ChunkPos pos, Snapshot snapshot) {
        Lease lease = install(level, pos, snapshot);
        if (snapshot.forced()) {
            try {
                var saved = level.getDataStorage().computeIfAbsent(ForcedChunksSavedData.factory(), "chunks");
                if (saved.getChunks().add(pos.toLong())) saved.setDirty();
                lease.forgetTemporaryForce();
            } catch (RuntimeException failure) {
                lease.close();
                throw failure;
            }
        }
        // 此后由原版自然过期或 /forceload remove，不能再用中心临时租约移除。
    }

    /** 交回当前时刻确认过的传送门，包括中心接管期间机器重新创建的出口。 */
    public static void removePortals(ServerLevel level, ChunkPos pos, Snapshot snapshot) {
        manager(level);
        for (Portal portal : snapshot.portals()) {
            checkPosition(pos, portal);
            level.getChunkSource().removeRegionTicket(TicketType.PORTAL, pos, portal.radius(), portal.key());
        }
    }

    public static final class Lease implements AutoCloseable {
        private final ServerLevel level;
        private final ChunkPos pos;
        private final Map<BlockPos, Ticket<?>> portals = new HashMap<>();
        private Ticket<?> forced;
        private boolean closed;

        private Lease(ServerLevel level, ChunkPos pos) {
            this.level = level;
            this.pos = pos;
        }

        private void forgetTemporaryForce() {
            if (forced == null) return;
            synchronized (TEMP_FORCED) {
                Map<Long, Ticket<?>> live = TEMP_FORCED.get(level);
                if (live != null && live.get(pos.toLong()) == forced) live.remove(pos.toLong());
            }
        }

        /** 只撤销本租约创建且尚未被替换的对象。后来用户手工加入的强加载具有优先权。 */
        @Override
        public void close() {
            if (closed) return;
            DistanceManager manager = manager(level);
            for (var e : portals.entrySet()) {
                if (find(manager, pos, e.getKey()) == e.getValue()) {
                    level.getChunkSource().removeRegionTicket(TicketType.PORTAL, pos, PORTAL_RADIUS, e.getKey());
                }
            }
            if (forced != null && find(manager, pos, null) == forced
                    && !level.getForcedChunks().contains(pos.toLong())) {
                level.getChunkSource().updateChunkForced(pos, false);
            }
            forgetTemporaryForce();
            closed = true;
        }
    }
}
