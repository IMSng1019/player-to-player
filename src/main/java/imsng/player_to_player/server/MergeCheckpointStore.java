package imsng.player_to_player.server;

import imsng.player_to_player.group.PlayerStateNbt;
import imsng.player_to_player.util.ThreadPools;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;

/**
 * 组交接的世界检查点。注册表移交之前，先把源端冻结时的玩家和区块写入同一个 WAL 事务。
 * 合并最终若取消，这仍是原主在同一时刻的一次有效存盘，不会释放任何区块。
 * 只有最后的确认标记也写入后才解除玩家写入保护，防止重启不断回放旧玩家背包。
 */
public final class MergeCheckpointStore {
    private final DurableChunkJournal journal;
    private final Path directory;
    private final ChunkDataHandlers chunks;

    public MergeCheckpointStore(DurableChunkJournal journal, Path playerDirectory, ChunkDataHandlers chunks) {
        this.journal = journal;
        this.directory = playerDirectory;
        this.chunks = chunks;
        // 此时尚未接受连接。半写入的 .dat 可以幂等替换，失败则拒绝启动。
        journal.pendingCheckpointPlayers().forEach((id, players) -> {
            reserve(id, players);
            publish(id, players);
        });
    }

    /** 上层在持有会话和组归属屏障的情况下调用，区块已走过上行校验。 */
    public synchronized Set<UUID> apply(ExitCommitPayload payload) {
        UUID id = payload.manifest().shutdownId();
        Set<UUID> detached = new HashSet<>();
        Map<UUID, byte[]> players = payload.playerData();
        players.forEach((playerId, bytes) -> {
            try {
                var player = PlayerStateNbt.decodeValidated(bytes);
                var anchor = PlayerStateNbt.requiredAnchor(player, playerId);
                if (anchor.isEmpty()) detached.add(playerId);
                if (anchor.isPresent() && !payload.manifest().chunks().contains(anchor.get())) {
                    throw new IllegalArgumentException("玩家所在区块尚未进入检查点");
                }
            } catch (IOException e) {
                throw new IllegalArgumentException("检查点中的玩家存档无效", e);
            }
        });
        // 先重试未成功发布的同一事务。失败期间只封锁这批玩家，其他组仍可存盘。
        boolean retry = journal.pendingCheckpointPlayers().containsKey(id);
        if (!retry) reserve(id, players);
        DurableChunkJournal.AppendResult result;
        try {
            result = journal.appendCheckpoint(payload);
        } catch (RuntimeException e) {
            if (!retry && !journal.pendingCheckpointPlayers().containsKey(id)) release(id, players);
            throw e;
        }
        if (result.duplicate() && !retry) {
            release(id, players);
            return Set.copyOf(detached);
        }
        publish(id, players);
        if (chunks != null) chunks.materializeDurableBatch(payload.chunkDeltas());
        return Set.copyOf(detached);
    }

    /**
     * 时间帧已做成员、落点与授权核验。保留与合并相同的玩家文件预约和发布顺序，
     * 但 WAL 保存时间差量，区块后台物化按键合并，避免高频写盘阻塞后续演算。
     */
    synchronized long applyTick(imsng.player_to_player.group.TickFrame frame, String digest) {
        UUID id = frame.transaction();
        var players = frame.players();
        boolean retry = journal.checkpointPending(id);
        if (!retry) reserve(id, players);
        DurableChunkJournal.AppendResult result;
        try {
            result = journal.appendTick(frame, digest);
        } catch (RuntimeException failure) {
            if (!retry && !journal.checkpointPending(id)) release(id, players);
            throw failure;
        }
        // 逐刻只强制持久化一份完整玩家文件，原版的两份 JSON 与区块在后台按键合并。
        // 冷启动恢复、即时接管和普通合并仍同步安装，始终从已确认的同一份文件读取。
        publish(id, players, chunks == null || !chunks.canDeferProfiles());
        if (chunks != null) chunks.materializeTick(frame);
        return result.durableEpoch();
    }

    private void reserve(UUID id, Map<UUID, byte[]> players) {
        HashSet<Path> held = new HashSet<>();
        for (UUID player : players.keySet()) {
            Path file = directory.resolve(player + ".dat");
            if (!PlayerDataFileStore.reserve(file, id)) {
                held.forEach(acquired -> PlayerDataFileStore.release(acquired, id));
                throw new IllegalStateException("已有玩家检查点未完成");
            }
            held.add(file);
        }
    }

    private void publish(UUID id, Map<UUID, byte[]> players) {
        publish(id, players, true);
    }

    private void publish(UUID id, Map<UUID, byte[]> players, boolean exportJson) {
        writePlayers(players, ThreadPools.playerCheckpointExecutor(), (player, bytes) -> {
            if (!PlayerDataFileStore.writeCheckpoint(directory, player, bytes, id, exportJson)) {
                throw new IllegalStateException("玩家检查点尚未写入，禁止放行合并 " + player);
            }
        });
        journal.markCheckpointApplied(id);
        release(id, players);
    }

    /**
     * 不同玩家的文件和临时路径互不相同。每个玩家仍通过原来的条带锁、写入预约与两次
     * 强制刷盘。一次最多复用一个辅助线程；在世界日志和组锁内绝不能排队等待普通 IO 池，
     * 因为那个池的其他写者也可能在等待当前事务。关闭或繁忙时直接在调用线程串行完成。
     */
    static void writePlayers(Map<UUID, byte[]> players, Executor worker, BiConsumer<UUID, byte[]> write) {
        if (players.size() < 2) {
            players.forEach(write);
            return;
        }
        var entries = List.copyOf(players.entrySet());
        int middle = (entries.size() + 1) / 2;
        CompletableFuture<Void> background;
        try {
            background = CompletableFuture.runAsync(() -> entries.subList(middle, entries.size())
                    .forEach(entry -> write.accept(entry.getKey(), entry.getValue())), worker);
        } catch (RejectedExecutionException stopped) {
            players.forEach(write);
            return;
        }
        // 调用线程写失败也要等另一半彻底结束，随后才能用同一操作号重新安装文件。
        // try-with-resources 使两边都失败时保留两份原始异常，不会提前写入 WAL 完成标记。
        try (var pending = new PendingWrites(background)) {
            entries.subList(0, middle).forEach(entry -> write.accept(entry.getKey(), entry.getValue()));
        }
    }

    private record PendingWrites(CompletableFuture<Void> running) implements AutoCloseable {
        @Override
        public void close() {
            try {
                running.join();
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                if (failure.getCause() instanceof Error cause) throw cause;
                throw failure;
            }
        }
    }

    private void release(UUID id, Map<UUID, byte[]> players) {
        players.keySet().forEach(player ->
                PlayerDataFileStore.release(directory.resolve(player + ".dat"), id));
    }
}
