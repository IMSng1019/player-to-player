package imsng.player_to_player.api;

import imsng.player_to_player.group.MachineAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;

/**
 * 由当前区块持有者维护的小型 NBT 文档。每个标识在每列有一份独立状态，复用现有的
 * 区块保存、预同步、退出事务与冷启动路径。模组无需再维护自己的维度表或编写保存回调。
 * 仅限受管计算服主线程。跨列交易、全局唯一计数等应使用 {@link GlobalData}。
 */
public final class ChunkDocument {
    /** 128 个通道全用满时仍为同列的其它适配器保留空间。总预算仍由区块注册表核验。 */
    public static final int MAX_BYTES = 16 * 1024;
    private static final int FORMAT = 1;
    private static final Snapshot NEW = new Snapshot(0, Optional.empty());
    private final Storage storage = new Storage();

    private ChunkDocument() { }

    /** 在各端模组的公共初始化入口注册一次。标识与 ChunkDataAdapter 共用命名空间。 */
    public static ChunkDocument register(ResourceLocation id) {
        var document = new ChunkDocument();
        ChunkDataAdapter.register(id, FORMAT, document.storage);
        return document;
    }

    public record Snapshot(long revision, Optional<CompoundTag> value) {
        public Snapshot {
            if (revision < 0 || revision == 0 && value.isPresent())
                throw new IllegalArgumentException("区块文档修订号无效");
            value = value.map(tag -> {
                int bytes = tag.sizeInBytes();
                if (bytes < 0 || bytes > MAX_BYTES) throw new IllegalArgumentException("区块文档超过 16 KiB");
                return tag.copy();
            });
        }

        @Override public Optional<CompoundTag> value() { return value.map(CompoundTag::copy); }
    }

    public enum Status { APPLIED, CONFLICT, UNAVAILABLE }

    /** 外层为空表示暂停、未授权或尚未完整加载。内层为空表示已知该列没有值或已有删除记录。 */
    public Optional<Snapshot> readIfReady(ServerLevel level, ChunkPos pos) {
        return MachineAccess.loaded(level, pos) == null ? Optional.empty() : Optional.of(storage.read(level, pos));
    }

    /**
     * 只替换期望版本。成功时自动标脏，APPLIED 只表示本机已修改，持久化边界与方块相同。
     * 传入 Optional.empty() 删除内容，保留递增的修订号，避免旧任务复活已删除记录。
     */
    public Status compareAndSet(ServerLevel level, ChunkPos pos, long expectedRevision, Optional<CompoundTag> value) {
        var chunk = MachineAccess.loaded(level, pos);
        if (chunk == null) return Status.UNAVAILABLE;
        if (!storage.replace(level, pos, expectedRevision, value)) return Status.CONFLICT;
        chunk.setUnsaved(true);
        return Status.APPLIED;
    }

    /** 只持有有值或曾删除过的列。键不引用服务器以外的会话，停服和失败加载均走适配器卸载。 */
    static final class Storage implements ChunkDataAdapter {
        private final Map<ServerLevel, Map<Long, Snapshot>> levels = new WeakHashMap<>();

        synchronized Snapshot read(ServerLevel level, ChunkPos pos) {
            var entries = levels.get(level);
            return entries == null ? NEW : entries.getOrDefault(pos.toLong(), NEW);
        }

        synchronized boolean replace(ServerLevel level, ChunkPos pos, long expected, Optional<CompoundTag> next) {
            if (expected < 0 || expected == Long.MAX_VALUE) throw new IllegalArgumentException("无效的预期修订号");
            if (read(level, pos).revision() != expected) return false;
            var replacement = new Snapshot(expected + 1, Objects.requireNonNull(next));
            levels.computeIfAbsent(level, ignored -> new HashMap<>()).put(pos.toLong(), replacement);
            return true;
        }

        @Override public Optional<CompoundTag> save(ServerLevel level, ChunkPos pos) {
            var snapshot = read(level, pos);
            if (snapshot.revision() == 0) return Optional.empty();
            CompoundTag tag = new CompoundTag();
            tag.putLong("revision", snapshot.revision());
            snapshot.value().ifPresent(value -> tag.put("value", value));
            return Optional.of(tag);
        }

        @Override public synchronized void load(ServerLevel level, ChunkPos pos, int version, Optional<CompoundTag> data) {
            if (version == 0 && data.isEmpty()) {
                unload(level, pos);
                return;
            }
            if (version != FORMAT || data.isEmpty()) throw new IllegalArgumentException("区块文档格式版本不兼容");
            CompoundTag tag = data.get();
            if (!tag.contains("revision", Tag.TAG_LONG) || tag.getLong("revision") < 1
                    || tag.contains("value") && !tag.contains("value", Tag.TAG_COMPOUND))
                throw new IllegalArgumentException("区块文档缺少有效的版本或值");
            var snapshot = new Snapshot(tag.getLong("revision"),
                    tag.contains("value") ? Optional.of(tag.getCompound("value")) : Optional.empty());
            levels.computeIfAbsent(level, ignored -> new HashMap<>()).put(pos.toLong(), snapshot);
        }

        @Override public synchronized void unload(ServerLevel level, ChunkPos pos) {
            var entries = levels.get(level);
            if (entries == null) return;
            entries.remove(pos.toLong());
            if (entries.isEmpty()) levels.remove(level);
        }
    }
}
