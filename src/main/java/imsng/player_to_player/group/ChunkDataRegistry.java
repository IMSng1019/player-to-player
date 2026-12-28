package imsng.player_to_player.group;

import imsng.player_to_player.api.ChunkDataAdapter;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.WeakHashMap;

/**
 * 适配器状态附在现有 ChunkState 中，随同一个压缩快照参与所有权、合并和退出事务。
 * 未安装适配器的中间节点只保管未知字段，不解释或重新编码其版本。网络层校验只查
 * 格式，不允许从后台线程调用模组。不同 ServerLevel 的相同坐标永不共用状态。
 */
public final class ChunkDataRegistry {
    static final ChunkDataRegistry INSTANCE = new ChunkDataRegistry();
    private static final String KEY = "adapters";
    private static final int MAX_ADAPTERS = 128;
    private static final int MAX_SIZE = 4 * 1024 * 1024;
    private static final CompoundTag EMPTY = new CompoundTag();
    private record Binding(String id, int version, ChunkDataAdapter adapter) { }

    private final Map<String, Binding> registered = new TreeMap<>();
    private final Map<ServerLevel, Map<Long, CompoundTag>> levels = new WeakHashMap<>();
    private volatile List<Binding> active;

    ChunkDataRegistry() { }

    public static void register(ResourceLocation id, int version, ChunkDataAdapter adapter) {
        INSTANCE.add(id, version, adapter);
    }

    synchronized void add(ResourceLocation id, int version, ChunkDataAdapter adapter) {
        Objects.requireNonNull(id);
        Objects.requireNonNull(adapter);
        if (active != null) throw new IllegalStateException("区块状态已在使用，请在模组初始化时注册");
        String name = id.toString();
        if (version < 1 || name.length() > 256 || registered.size() >= MAX_ADAPTERS)
            throw new IllegalArgumentException("适配器标识、版本或数量不合法 " + name);
        if (registered.putIfAbsent(name, new Binding(name, version, adapter)) != null)
            throw new IllegalArgumentException("重复的区块适配器 " + name);
    }

    /** 确定的回调顺序及格式集合，不能在一次加载与卸载之间切换。 */
    private List<Binding> bindings() {
        List<Binding> snapshot = active;
        if (snapshot != null) return snapshot;
        synchronized (this) {
            if (active == null) active = List.copyOf(registered.values());
            return active;
        }
    }

    static void validate(CompoundTag state) {
        if (!state.contains(KEY)) return;
        if (!(state.get(KEY) instanceof CompoundTag values))
            throw new IllegalArgumentException("区块适配器数据必须是复合标签");
        check(values);
    }

    private static void check(CompoundTag values) {
        int size = values.sizeInBytes();
        if (values.size() > MAX_ADAPTERS || size < 0 || size > MAX_SIZE)
            throw new IllegalArgumentException("区块适配器数据超过预算");
        for (String name : values.getAllKeys()) {
            var id = ResourceLocation.tryParse(name);
            if (name.length() > 256 || id == null || !id.toString().equals(name)
                    || !(values.get(name) instanceof CompoundTag row)
                    || !row.contains("version", Tag.TAG_INT) || row.getInt("version") < 1
                    || !row.contains("data", Tag.TAG_COMPOUND)
                    || (row.contains("timed") && (!row.contains("timed", Tag.TAG_BYTE) || row.getByte("timed") != 1)))
                throw new IllegalArgumentException("区块适配器数据格式错误 " + name);
        }
    }

    public static boolean awaitingActivation(ServerLevel level, ChunkPos pos, ChunkDataAdapter.Timed timer) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("只能在维度主线程查询接管状态");
        return RedstoneActivation.of(level).waitingFor(pos.toLong(), timer);
    }

    /** 不认识的定时适配器也保留标记，中心和中间节点不需要装载对端的 Java 类。 */
    static boolean hasTimers(CompoundTag state) {
        if (!state.contains(KEY)) return false;
        var values = state.getCompound(KEY);
        for (var id : values.getAllKeys()) if (values.getCompound(id).getBoolean("timed")) return true;
        return false;
    }

    List<ChunkDataAdapter.Timed> timers(CompoundTag state) {
        var values = state.getCompound(KEY);
        List<ChunkDataAdapter.Timed> timers = new ArrayList<>();
        for (var binding : bindings())
            if (binding.adapter() instanceof ChunkDataAdapter.Timed timed
                    && values.getCompound(binding.id()).getBoolean("timed")) timers.add(timed);
        return List.copyOf(timers);
    }

    private Map<Long, CompoundTag> columns(ServerLevel level) {
        synchronized (levels) { return levels.computeIfAbsent(level, ignored -> new HashMap<>()); }
    }

    void load(ServerLevel level, ChunkPos pos, CompoundTag state) {
        validate(state);
        var handlers = bindings();
        var values = state.getCompound(KEY);
        var columns = columns(level);
        if (columns.containsKey(pos.toLong())) forget(level, pos.toLong());
        if (handlers.isEmpty() && values.isEmpty()) return;
        for (var binding : handlers) {
            if (values.getCompound(binding.id()).getInt("version") > binding.version())
                throw new IllegalStateException("区块数据来自更高版本的适配器 " + binding.id());
        }
        CompoundTag unknown = new CompoundTag();
        for (String key : values.getAllKeys()) {
            if (!registered.containsKey(key)) unknown.put(key, values.getCompound(key).copy());
        }
        int invoked = 0;
        try {
            for (var binding : handlers) {
                var row = values.getCompound(binding.id());
                int version = row.getInt("version");
                Optional<CompoundTag> data = version == 0
                        ? Optional.empty() : Optional.of(row.getCompound("data").copy());
                invoked++;
                binding.adapter().load(level, pos, version, data);
            }
            columns.put(pos.toLong(), unknown.isEmpty() ? EMPTY : unknown);
        } catch (RuntimeException | Error failure) {
            // 失败的回调本身也可能已经修改内存，按相反次序全部清理。
            release(level, pos, handlers, invoked);
            throw failure;
        }
    }

    void save(ServerLevel level, ChunkPos pos, CompoundTag state) {
        var handlers = bindings();
        CompoundTag carried = columns(level).get(pos.toLong());
        if (handlers.isEmpty() && carried == null) return;
        CompoundTag values = carried == null || carried == EMPTY ? new CompoundTag() : carried.copy();
        long budget = MAX_SIZE - values.sizeInBytes();
        for (var binding : handlers) {
            var payload = Objects.requireNonNull(binding.adapter().save(level, pos),
                    "适配器保存必须返回 Optional");
            if (payload.isEmpty()) continue;
            // 在深复制前逐个计费，避免多个模组同时超限时先分配全部大标签再报错。
            int size = payload.get().sizeInBytes();
            if (size < 0 || (budget -= size) < 0)
                throw new IllegalArgumentException("适配器数据超过区块预算 " + binding.id());
            CompoundTag row = new CompoundTag();
            row.putInt("version", binding.version());
            row.put("data", payload.get().copy());
            if (binding.adapter() instanceof ChunkDataAdapter.Timed) row.putBoolean("timed", true);
            values.put(binding.id(), row);
        }
        check(values);
        if (!values.isEmpty()) state.put(KEY, values);
    }

    void forget(ServerLevel level, long packed) {
        if (columns(level).remove(packed) == null) return;
        var handlers = bindings();
        release(level, new ChunkPos(packed), handlers, handlers.size());
    }

    private static void release(ServerLevel level, ChunkPos pos, List<Binding> handlers, int count) {
        for (int i = count - 1; i >= 0; --i) {
            var binding = handlers.get(i);
            try {
                binding.adapter().unload(level, pos);
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger("player_to_player/adapters")
                        .warn("区块适配器未能清理本机状态 id={} pos={}", binding.id(), pos, failure);
            }
        }
    }

    /** 回收停服时没走正常 holder 卸载回调的列。在映射锁外调用模组，避免锁序反转。 */
    public static void stopped(MinecraftServer server) {
        List<ServerLevel> stale = new ArrayList<>();
        synchronized (INSTANCE.levels) {
            for (var level : INSTANCE.levels.keySet()) if (level.getServer() == server) stale.add(level);
        }
        for (var level : stale) {
            var columns = INSTANCE.columns(level);
            for (long pos : List.copyOf(columns.keySet())) INSTANCE.forget(level, pos);
            synchronized (INSTANCE.levels) { INSTANCE.levels.remove(level); }
        }
    }
}
