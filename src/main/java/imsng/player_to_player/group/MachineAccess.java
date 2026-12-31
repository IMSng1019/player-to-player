package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.SimulationLinks;
import imsng.player_to_player.runtime.WorkerBootstrap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.function.Supplier;

/**
 * 只追踪受管计算服主线程正在执行的设备、方块、流体和非玩家实体。回调结束后立即撤销来源，
 * 异步渲染、区块生成、玩家交互及其它服务器的读取都不能误算为这台机器的依赖。
 */
public final class MachineAccess {
    private static final ThreadLocal<MachineAccess> CURRENT = ThreadLocal.withInitial(MachineAccess::new);
    private ServerLevel level;
    private int x;
    private int z;
    private boolean sampleLookups;

    private MachineAccess() { }

    /** 在构造回调之前检查，普通专用服、单组世界及异步线程不分配观察对象。 */
    public static boolean observing(ServerLevel level) {
        return WorkerBootstrap.simulationLinksEnabled() && GroupRuntime.isManagedLevel(level)
                && level.getServer().isSameThread();
    }

    /** 同一线程复用上下文。某些模组会嵌套调用 ticker 或方块事件，异常退出也必须恢复外层来源。 */
    public static <T> T during(ServerLevel source, BlockPos pos, boolean sample, Supplier<T> operation) {
        MachineAccess state = CURRENT.get();
        ServerLevel previous = state.level;
        int previousX = state.x, previousZ = state.z;
        boolean previousSample = state.sampleLookups;
        state.sampleLookups = sample;
        state.level = source;
        state.x = pos.getX() >> 4;
        state.z = pos.getZ() >> 4;
        try {
            return operation.get();
        } finally {
            state.level = previous;
            state.x = previousX;
            state.z = previousZ;
            state.sampleLookups = previousSample;
        }
    }

    /** 高频读路径只查坐标。绝不在探针里再次 getChunk、等待网络或改变原版方法返回值。 */
    public static void accessed(ServerLevel destination, int x, int z, boolean direct) {
        if (!WorkerBootstrap.simulationLinksEnabled() || destination == null || !destination.getServer().isSameThread()) return;
        MachineAccess state = CURRENT.get();
        ServerLevel source = state.level;
        // 同列和紧邻机器已受区块独占、四邻缓冲和完整加载岛约束。跳过漏斗等常见短距离查询。
        if (source == null || !direct && !state.sampleLookups || source == destination && Math.abs((long) x - state.x) <= 1
                && Math.abs((long) z - state.z) <= 1) return;
        if (source.getServer() != destination.getServer() || !GroupRuntime.isManagedLevel(source)) return;
        ChunkClaimClient claims = GroupRuntime.claims();
        if (claims == null || GroupRuntime.writerRetired() || GroupRuntime.isExitDraining()) return;
        var from = key(source, state.x, state.z);
        var to = key(destination, x, z);
        if (direct) claims.machines.observe(from, to);
        else claims.machines.sample(from, to);
    }

    /** 显式依赖也可用于非方块实体的网络调度器。返回 true 仅在两个实际加载的端点都可用时。 */
    public static boolean ready(ServerLevel from, BlockPos origin, ServerLevel to, BlockPos destination) {
        if (from.getServer() != to.getServer() || !from.getServer().isSameThread())
            throw new IllegalStateException("计算依赖只能在同一台服务端的主线程检查");
        var a = new ChunkPos(origin);
        var b = new ChunkPos(destination);
        if (loaded(from, a) == null) return false;
        if (WorkerBootstrap.simulationLinksEnabled())
            GroupRuntime.claims().machines.observe(key(from, a.x, a.z), key(to, b.x, b.z));
        return loaded(to, b) != null;
    }

    public static String networkKey(ResourceLocation family, Tag... fields) {
        String key = NetworkKeys.digest(family.toString(), fields);
        if (key == null) throw new IllegalArgumentException("未绑定的频道不能生成设备网络标识");
        return key;
    }

    /** 只续期当前已授权且已加载的源列，不推断其他端点归属或远端操作结果。 */
    public static void observeNetwork(ServerLevel level, BlockPos origin, String key) {
        if (!WorkerBootstrap.simulationNetworksEnabled()) return;
        var column = new ChunkPos(origin);
        if (loaded(level, column) != null) GroupRuntime.claims().machines.observe(
                new SimulationLinks.Endpoint(key(level, column.x, column.z), key));
    }

    /** 文档和设备访问的列必须已经授权、可演算、未进入释放。此处只读 FULL 缓存，不产生新票。 */
    public static LevelChunk loaded(ServerLevel level, ChunkPos pos) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("区块文档只能在计算服主线程访问");
        if (!GroupRuntime.isManagedLevel(level) || !GroupRuntime.canSimulate() || GroupRuntime.writerRetired()
                || GroupRuntime.isExitDraining() || SplitMonitor.draining()) return null;
        var claims = GroupRuntime.claims();
        var unloads = GroupRuntime.preUnloads();
        var key = key(level, pos.x, pos.z);
        if (claims == null || unloads == null || !claims.isClaimed(key) || unloads.isReleasing(key)) return null;
        return level.getChunkSource().getChunkNow(pos.x, pos.z);
    }

    private static ChunkKey key(ServerLevel level, int x, int z) {
        return new ChunkKey(level.dimension().location().toString(), x, z);
    }
}
