package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.registry.SimulationLinks;
import imsng.player_to_player.registry.SimulationLinks.Endpoint;
import net.minecraft.nbt.CompoundTag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 只在计算服主线程使用。按 Fabric 事件索引配置命中的实体，空闲世界没有全区块扫描。
 * 轮转队列只保存已加载的对象引用。快照在一次访问中提取完立即丢弃，无异步 NBT 读取。
 */
final class MachineNetworkSampler<T> {
    static final int BUDGET = 32;
    private static final int INTERVAL = 20;
    private static final int MAX_BINDINGS = 2048;
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/device-networks");

    private static final class Device<T> {
        final T entity;
        final ChunkKey column;
        final List<NetworkKeys.Selector> rules;
        long next;
        // null 表示未观察或读取失败。在下一轮拿到确切状态前无法证明分离安全。
        List<Endpoint> endpoints;

        Device(T entity, ChunkKey column, List<NetworkKeys.Selector> rules) {
            this.entity = entity;
            this.column = column;
            this.rules = rules;
        }
    }

    private final Map<T, Device<T>> devices = new IdentityHashMap<>();
    private final ArrayDeque<Device<T>> pending = new ArrayDeque<>();
    private final ArrayDeque<Device<T>> order = new ArrayDeque<>();
    private final Function<T, CompoundTag> snapshot;
    private int bindings;
    private long tick;
    private boolean dirty, overflow, warned;
    private int lastCount;

    MachineNetworkSampler(Function<T, CompoundTag> snapshot) {
        this.snapshot = snapshot;
    }

    void loaded(T entity, ChunkKey column, List<NetworkKeys.Selector> rules) {
        if (rules.isEmpty() || devices.containsKey(entity)) return;
        if (bindings + rules.size() > MAX_BINDINGS) {
            // 此后不能断言被略去的对象已经全部卸载。本实例余下时间保留组，重启重新建表。
            if (!overflow) LOGGER.warn("[P2P-DIAG] event=network_capacity limit={} 本次计算实例暂停分离", MAX_BINDINGS);
            overflow = dirty = true;
            return;
        }
        var device = new Device<>(entity, column, rules);
        bindings += rules.size();
        devices.put(entity, device);
        pending.addLast(device);
        dirty = true;
    }

    void unloaded(T entity) {
        var removed = devices.remove(entity);
        if (removed == null) return;
        bindings -= removed.rules.size();
        // 释放实体引用，避免旧区块跟随整个世界存活。只清理配置命中的小队列。
        if (removed.next == 0) pending.remove(removed);
        else order.remove(removed);
        dirty = true;
    }

    void tick(MachineLinks links, Predicate<ChunkKey> active) {
        ++tick;
        for (int i = 0; i < BUDGET; i++) {
            boolean due = !order.isEmpty() && order.getFirst().next <= tick;
            if (!due && pending.isEmpty()) break;
            // 新区块连续涌入时，至少半数名额留给已到期的设备。另一队无事可做就让出剩余名额。
            var device = due && (pending.isEmpty() || (i & 1) != 0) ? order.removeFirst() : pending.removeFirst();
            sample(device, active);
            // 部分模组保存数据时会触发替换事件。失效对象不得再次插入队列。
            if (devices.get(device.entity) == device) {
                device.next = tick + INTERVAL;
                order.addLast(device);
            }
        }
        if (dirty) publish(links);
    }

    /** 合并复核独立使用当前源列的实况，不能把上一秒的频道当作这次迁移的授权。 */
    void recheck(MachineLinks links, Predicate<ChunkKey> active, MergeContact check) {
        var endpoint = new Endpoint(check.dependencyFrom(), check.network());
        int remaining = BUDGET;
        // 先复制引用，兼容保存时触发的实体生命周期回调。任何一个仍在同网的设备都足以确认本列。
        for (var device : List.copyOf(devices.values())) {
            if (!device.column.equals(endpoint.source()) || device.endpoints == null
                    || !device.endpoints.contains(endpoint)) continue;
            if (remaining == 0) {
                // 本次无法在预算内证明，临时撤下未检查的证据，待轮转恢复后重新匹配。
                device.endpoints = null;
                dirty = true;
                continue;
            }
            --remaining;
            sample(device, active);
            if (device.endpoints != null && device.endpoints.contains(endpoint)
                    && devices.get(device.entity) == device) break;
        }
        if (dirty) publish(links);
    }

    private void sample(Device<T> device, Predicate<ChunkKey> active) {
        List<Endpoint> latest;
        try {
            var tag = active.test(device.column) ? snapshot.apply(device.entity) : null;
            latest = new ArrayList<>(device.rules.size());
            if (tag != null) {
                for (var rule : device.rules) {
                    String key = rule.extract(tag);
                    if (key != null) latest.add(new Endpoint(device.column, key));
                }
            }
        } catch (RuntimeException failure) {
            // 异常内容可能含有频道名或私有 NBT，日志只保留错误类型。
            if (!warned) LOGGER.warn("[P2P-DIAG] event=network_read_failed type={} 暂停分离，等待重读",
                    failure.getClass().getSimpleName());
            warned = true;
            latest = null;
        }
        if (!java.util.Objects.equals(device.endpoints, latest)) {
            device.endpoints = latest;
            dirty = true;
        }
    }

    /** 只在绑定发生变化时重建去重后的集合。重合的多个设备共用一条列级端点。 */
    private void publish(MachineLinks links) {
        boolean incomplete = overflow;
        Set<Endpoint> current = new LinkedHashSet<>();
        for (var device : devices.values()) {
            if (device.endpoints == null) incomplete = true;
            else current.addAll(device.endpoints);
        }
        if (current.size() > SimulationLinks.LIMIT) incomplete = true;
        links.synchronizeNetworks(current, incomplete);
        if (!incomplete) warned = false;
        if (lastCount != current.size() && (lastCount == 0 || current.isEmpty()))
            LOGGER.info("[P2P-DIAG] event=network_membership endpoints={} devices={}", current.size(), devices.size());
        lastCount = current.size();
        dirty = false;
    }
}
