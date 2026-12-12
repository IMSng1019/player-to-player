package imsng.player_to_player.server;

import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ChunkTickets;
import imsng.player_to_player.group.PresyncStore;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ForcedChunksSavedData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** 从原版 chunks.dat 启动，随后只解析区块 WAL 已耐久发布的增量。 */
final class IdleTicketIndex {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/server");
    private static final long MAX_NBT_BYTES = 64L * 1024 * 1024;
    private static final int MAX_UPDATES_PER_REFRESH = 1024;
    private static final ChunkTickets.Snapshot FORCED = new ChunkTickets.Snapshot(true, List.of());
    private final Thread mainThread = Thread.currentThread();
    private final Map<String, ForcedChunksSavedData> dimensions;
    private final DurableChunkJournal journal;
    private final Executor decoder;
    private final Map<ChunkKey, ChunkTickets.Snapshot> current = new HashMap<>();
    private final Set<ChunkKey> invalid = new HashSet<>();
    /** 仅保留确认为纯地形的已落盘坐标。复用票据索引解压结果，不再读盘或保留第二份 NBT。 */
    private final Set<ChunkKey> idleTerrain = new HashSet<>();
    private Map<ChunkKey, ChunkTickets.Snapshot> published;
    private CompletableFuture<List<Update>> decoding;
    private int applied;

    IdleTicketIndex(MinecraftServer server, DurableChunkJournal journal) {
        this(savedData(server), journal, ThreadPools.compute());
    }

    private static Map<String, ForcedChunksSavedData> savedData(MinecraftServer server) {
        if (!server.isSameThread()) throw new IllegalStateException("必须在主线程建立票据索引");
        Map<String, ForcedChunksSavedData> result = new HashMap<>();
        for (var level : server.getAllLevels()) {
            result.put(level.dimension().location().toString(), level.getDataStorage()
                    .computeIfAbsent(ForcedChunksSavedData.factory(), ForcedChunksSavedData.FILE_ID));
        }
        return result;
    }

    /** 测试可传入真实 SavedData 与可控的解压队列，无需启动维度或构造区块。 */
    IdleTicketIndex(Map<String, ForcedChunksSavedData> dimensions, DurableChunkJournal journal, Executor decoder) {
        this.dimensions = Map.copyOf(dimensions);
        this.journal = journal;
        this.decoder = decoder;
        dimensions.forEach((dimension, saved) -> {
            for (long packed : saved.getChunks()) {
                ChunkPos pos = new ChunkPos(packed);
                current.put(new ChunkKey(dimension, pos.x, pos.z), FORCED);
            }
        });
        published = Map.copyOf(current);
    }

    /** 仅允许主线程读取完整批次的不可变快照。启动模拟或分配前必须先确认 refresh 成功。 */
    Map<ChunkKey, ChunkTickets.Snapshot> active() {
        checkThread();
        return published;
    }

    /** 尚未完成新一批日志分析时不提供任何旧证明。 */
    boolean canReleaseTerrain(ChunkKey key) {
        checkThread();
        return decoding == null && !journal.hasTicketChanges() && invalid.isEmpty()
                && idleTerrain.contains(key) && !current.containsKey(key);
    }

    /**
     * 同时只有一批在途。后台取走记录后 hasTicketChanges 可能为空，仍须等这一批应用完。
     * 大存档重启时把主线程上的更新分摊到多次轮询，绝不等待解压线程。
     */
    boolean refresh() {
        checkThread();
        if (decoding != null) {
            if (!decoding.isDone()) return false;
            List<Update> updates = decoding.join();
            int limit = Math.min(updates.size(), applied + MAX_UPDATES_PER_REFRESH);
            while (applied < limit) {
                apply(updates.get(applied));
                applied++;
            }
            if (applied < updates.size()) return false;
            if (applied != 0) published = Map.copyOf(current);
            applied = 0;
            decoding = null;
        }
        if (journal.hasTicketChanges()) {
            decoding = CompletableFuture.supplyAsync(() -> decode(journal.drainTicketChanges()), decoder);
            return false;
        }
        return invalid.isEmpty();
    }

    private void checkThread() {
        if (Thread.currentThread() != mainThread) throw new IllegalStateException("只能在主线程访问票据索引");
    }

    /** null 仅标记损坏的记录，等待同一坐标的后续有效版本修复，不能据此撤销旧强加载。 */
    private record Update(ChunkKey key, ChunkTickets.Snapshot snapshot, boolean terrainOnly, boolean legacy) { }

    private static List<Update> decode(Map<ChunkKey, DurableChunkJournal.Entry> changes) {
        List<Update> result = new ArrayList<>();
        for (var entry : changes.values()) {
            ChunkKey key = entry.key();
            try {
                CompoundTag tag = NbtIo.readCompressed(new ByteArrayInputStream(entry.payload()),
                        NbtAccounter.create(MAX_NBT_BYTES));
                // 老版本只含地形，缺失整个附属状态不表示玩家执行了 /forceload remove。
                if (!tag.contains(ChunkState.KEY)) {
                    // 老版记录只撤销旧的回收依据，保留已知强加载票据。
                    result.add(new Update(key, null, false, true));
                    continue;
                }
                CompoundTag state = tag.getCompound(ChunkState.KEY);
                if (!tag.contains("xPos", Tag.TAG_INT) || !tag.contains("zPos", Tag.TAG_INT)
                        || tag.getInt("xPos") != key.x() || tag.getInt("zPos") != key.z()
                        || state.getInt("version") != 1) {
                    throw new IllegalArgumentException("区块坐标或附属状态版本不匹配");
                }
                var snapshot = ChunkTickets.read(new ChunkPos(key.x(), key.z()), state);
                result.add(new Update(key, snapshot, PresyncStore.isIdleTerrain(key, tag), false));
            } catch (IOException | RuntimeException failure) {
                LOGGER.error("区块 {} 加载票据无效，暂停无人模拟并等待新存档", key.asString(), failure);
                result.add(new Update(key, null, false, false));
            }
        }
        return result;
    }

    private void apply(Update change) {
        ChunkKey key = change.key();
        ForcedChunksSavedData saved = dimensions.get(key.dimension());
        if (saved == null) return; // 暂时未安装的维度保留在日志中，下一次启动再恢复。
        if (change.terrainOnly()) idleTerrain.add(key);
        else idleTerrain.remove(key);
        if (change.legacy()) return;
        var snapshot = change.snapshot();
        if (snapshot == null) {
            invalid.add(key);
            return;
        }
        invalid.remove(key);
        // 直接更新原版 /forceload 清单。setChunkForced 会同步 getChunk，可能递归加载，
        // 同时这里绝不能给已有客户端写者的区块在物理服安装一张运行中的票据。
        long packed = ChunkPos.asLong(key.x(), key.z());
        boolean dirty = snapshot.forced() ? saved.getChunks().add(packed) : saved.getChunks().remove(packed);
        if (dirty) saved.setDirty();
        if (snapshot.active()) current.put(key, snapshot);
        else current.remove(key);
    }
}
