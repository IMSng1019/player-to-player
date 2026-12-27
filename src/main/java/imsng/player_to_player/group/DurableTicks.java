package imsng.player_to_player.group;

import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.metadata.MetadataClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.runtime.WorkerBootstrap;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/**
 * 可选强同步模式。一次演算只产生一份独立快照，下一轮开始时若中心尚未确认就只推进控制、
 * 区块加载和保持连接所需的服务。世界读取只在所属主线程发生；压缩、分片和等待均在后台。
 * 模组自己的外部文件不属于该事务。发生无法确认的写入时禁止退回普通异步写入。
 */
public final class DurableTicks {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/ticks");
    private static volatile DurableTicks active;
    private final MinecraftServer server;
    private final ControlConnection connection;
    private final UUID owner;
    private final TickFrame.Encoder encoder;
    private final TickOutbox outbox = new TickOutbox(8192);
    private volatile boolean held;
    private boolean armed, failed, waitingForAnchor;
    private boolean forceBaseline = true;
    private long counter, deferred;
    private int rosterRetries;

    private DurableTicks(MinecraftServer server, UUID owner, ControlConnection connection) {
        this.server = server;
        this.owner = owner;
        this.connection = connection;
        encoder = new TickFrame.Encoder(owner);
    }

    private record Snapshot(long tick, Map<UUID, CompoundTag> players,
                            Map<ChunkKey, CheckpointNbt.Measured> columns) { }

    private boolean current() {
        return active == this && GroupRuntime.server() == server && GroupRuntime.conn() == connection
                && connection.isOpen() && !GroupRuntime.writerRetired();
    }

    static void attach(MinecraftServer server, UUID owner, ControlConnection connection) {
        if (WorkerBootstrap.isWorker() && NodeContext.get().config().durableTickCommits) {
            active = new DurableTicks(server, owner, connection);
            LOGGER.info("[P2P-DIAG] event=tick_mode group={} per_step=true", owner);
        }
    }

    static void detach(MinecraftServer server) {
        var tick = active;
        if (tick != null && tick.server == server) {
            active = null;
            tick.outbox.close();
            LOGGER.info("[P2P-DIAG] event=tick_mode_end group={} commits={} deferred={} failed={}",
                    tick.owner, tick.encoder.sequence(), tick.deferred, tick.failed);
        }
    }

    static boolean holding() {
        var tick = active;
        return tick != null && tick.held;
    }

    public static boolean enabled() { return active != null; }

    /** 每次实际封帧最多一次宽限。已经暂停的控制轮次、合并和离线收尾不延长。 */
    static java.util.function.BooleanSupplier commitWindow(
            MinecraftServer server, java.util.function.BooleanSupplier elapsed) {
        var tick = active;
        if (tick == null || tick.server != server || tick.held || !tick.armed || tick.failed
                || GroupRuntime.isTickFrozen() || GroupRuntime.exitPending()) return elapsed;
        var pending = tick.outbox.drained();
        if (pending.isDone()) return elapsed;
        return new CommitWindow(elapsed, pending, () -> !server.isRunning() || !tick.current()
                || GroupRuntime.isTickFrozen() || GroupRuntime.exitPending(), System::nanoTime);
    }

    static CompletableFuture<Void> drained() {
        var tick = active;
        return tick == null ? CompletableFuture.completedFuture(null) : tick.outbox.drained();
    }

    static CompletableFuture<Void> exitReady() {
        var tick = active;
        return tick == null ? CompletableFuture.completedFuture(null) : tick.outbox.exitReady();
    }

    static void isolate() {
        var tick = active;
        if (tick != null) tick.outbox.isolate();
    }

    /** 仅供已登录游戏连接的主线程状态通知使用。切换、断开和协议保活不进入此队列。 */
    public static boolean defer(MinecraftServer server, Runnable action) {
        var tick = active;
        if (tick == null || tick.server != server || !server.isSameThread() || !tick.armed
                || GroupRuntime.isExitDraining() || GroupRuntime.writerRetired()) return false;
        try { return tick.outbox.enqueue(action); }
        catch (RuntimeException failure) { tick.fail(failure); return true; }
    }

    /** 时间帧确认期间不丢弃输入。延后的是原来的任务，放行时仍要复查连接、冻结和人物状态。 */
    public static void input(MinecraftServer server, Runnable task) {
        var tick = active;
        if (tick == null || tick.server != server || !tick.armed || !server.isSameThread()
                || GroupRuntime.isTickFrozen() || GroupRuntime.exitPending()) {
            task.run();
            return;
        }
        try { tick.outbox.input(task, tick.held); }
        catch (TickOutbox.InputOverflow overflow) { tick.fail(overflow); }
    }

    static void begin(MinecraftServer server) {
        var tick = active;
        if (tick == null || tick.server != server || tick.failed || !tick.current()) return;
        try {
            tick.held = !tick.outbox.poll() || tick.waitingForAnchor;
            if (tick.held) tick.deferred++;
            else tick.rosterRetries = 0;
        } catch (RuntimeException failure) {
            if (root(failure) instanceof TickTransport.RosterChanged && ++tick.rosterRetries <= 40) {
                tick.outbox.retry();
                tick.forceBaseline = true;
                tick.held = tick.waitingForAnchor = true;
                LOGGER.info("[P2P-DIAG] event=tick_refresh_roster group={} last={}", tick.owner, tick.encoder.sequence());
            } else tick.fail(failure);
            return;
        }
        // 保留原版包任务自身的异常处理，不能将其他模组的交互异常误判为保存失败。
        if (!tick.held) tick.outbox.releaseInputs();
    }

    static void end(MinecraftServer server) {
        var tick = active;
        if (tick == null || tick.server != server || !tick.current() || tick.failed
                || (tick.held && !tick.waitingForAnchor) || GroupRuntime.isTickFrozen()
                || !MetadataClient.isSimulationReady() || GroupRuntime.exitPending()) return;
        try {
            Snapshot capture = tick.capture();
            if (capture == null) {
                // 第一次登录必须先等 FULL 落点。没有玩家时没有可发布的玩家帧。
                tick.waitingForAnchor = tick.armed && !server.getPlayerList().getPlayers().isEmpty();
                return;
            }
            tick.waitingForAnchor = false;
            tick.armed = true;
            var done = new CompletableFuture<Void>();
            if (!GroupRuntime.trySealFrame(tick.outbox, done)) return;
            tick.send(capture, tick.forceBaseline).whenComplete((ignored, error) -> {
                if (error == null) done.complete(null);
                else done.completeExceptionally(error);
                // 只唤醒已绑定的事件循环，任何游戏包与世界写入仍在主线程放行。
                java.util.concurrent.locks.LockSupport.unpark(server.getRunningThread());
            });
        } catch (Exception failure) { tick.fail(failure); }
    }

    private Snapshot capture() throws IOException {
        var claims = GroupRuntime.claims();
        if (claims == null || server.getPlayerList().getPlayers().isEmpty()) return null;
        var players = new HashMap<UUID, CompoundTag>();
        for (var player : server.getPlayerList().getPlayers()) {
            UUID id = LocalPermissions.canonicalMemberId(player.getUUID(), player.getGameProfile().getName());
            if (id == null) continue;
            var tag = player.saveWithoutId(new CompoundTag()).copy();
            InventoryEscrow.capture(player, tag);
            tag.putUUID("UUID", id);
            players.put(id, tag);
        }
        if (!players.containsKey(owner)) return null;
        var dimensions = new HashMap<String, ServerLevel>();
        for (var level : server.getAllLevels()) dimensions.put(level.dimension().location().toString(), level);
        var columns = new HashMap<ChunkKey, CheckpointNbt.Measured>();
        var releasing = GroupRuntime.preUnloads();
        long footprint = 0;
        for (var key : claims.claimedSnapshot()) {
            var level = dimensions.get(key.dimension());
            if (level == null || releasing != null && releasing.isReleasing(key)) continue;
            var chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
            if (chunk == null) continue; // 不因存档而生成地形或提升外圈 holder。
            // 同一份独立 NBT 只遍历一次大小。保留原有单列差量预算和整帧上限。
            var captured = new CheckpointNbt.Measured(ChunkState.snapshot(level, chunk));
            footprint += captured.bytes();
            if (footprint > (192L << 20) || columns.size() >= TickFrame.MAX_COLUMNS)
                throw new IOException("完整时间帧超过 192 MiB 或 4096 列，请降低视距或调整模式");
            columns.put(key, captured);
        }
        for (var row : players.entrySet()) {
            var required = PlayerStateNbt.requiredAnchor(row.getValue(), row.getKey());
            if (required.isPresent() && !columns.containsKey(required.get())) return null;
        }
        return new Snapshot(++counter, players, columns);
    }

    private CompletableFuture<Void> send(Snapshot state, boolean baseline) {
        long start = System.nanoTime();
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (!current()) throw new IOException("计算实例已失效");
                Map<UUID, byte[]> members = new HashMap<>();
                for (var member : state.players.entrySet())
                    members.put(member.getKey(), PlayerStateNbt.encode(member.getValue()));
                return encoder.prepareConcurrent(state.tick, members, state.columns, baseline,
                        ThreadPools.compute(), Runtime.getRuntime().availableProcessors());
            } catch (IOException ex) { throw new CompletionException(ex); }
        }, ThreadPools.compute()).thenCompose(work -> work).thenCompose(pending -> {
            // 摘要计算期间可能已经退出。发送前重查本代连接，不能让迟到的工作跨代发布。
            if (!current()) return CompletableFuture.failedFuture(new IOException("计算实例已失效"));
            return transmit(pending, 0).thenAccept(receipt -> {
                if (!current()) throw new IllegalStateException("确认到达前计算实例已失效");
                encoder.confirm(pending, receipt.digest());
                var claims = GroupRuntime.claims();
                if (claims != null) state.columns.keySet().forEach(claims::markServerDataKnown);
                forceBaseline = receipt.forceBaseline();
                if (pending.frame().baseline() || encoder.sequence() % 100 == 0) {
                    LOGGER.info("[P2P-DIAG] event=tick_confirmed group={} sequence={} epoch={} players={} chunks={} baseline={} bytes={} elapsed_ms={}",
                            owner, encoder.sequence(), receipt.epoch(), state.players.size(), state.columns.size(),
                            pending.frame().baseline(), pending.byteCount(), (System.nanoTime() - start) / 1_000_000);
                }
            });
        }).exceptionallyCompose(error -> {
            Throwable cause = root(error);
            if (!baseline && cause instanceof TickTransport.Rebase && current()) return send(state, true);
            return CompletableFuture.failedFuture(cause);
        });
    }

    private CompletableFuture<TickTransport.Receipt> transmit(TickFrame.Prepared prepared, int attempt) {
        return TickTransport.send(prepared, connection::request).exceptionallyCompose(error -> {
            Throwable cause = root(error);
            // 超时不能断定未落盘。只允许同一事务重发，且不越过该次回执发布下一帧。
            if (attempt < 2 && current() && cause instanceof java.util.concurrent.TimeoutException) {
                return CompletableFuture.supplyAsync(() -> true, CompletableFuture.delayedExecutor(250, TimeUnit.MILLISECONDS))
                        .thenCompose(ignored -> transmit(prepared, attempt + 1));
            }
            return CompletableFuture.failedFuture(cause);
        });
    }

    private static Throwable root(Throwable cause) {
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        return cause;
    }

    private void fail(Throwable failure) {
        if (failed) return;
        held = failed = true;
        outbox.close();
        GroupRuntime.setTickFrozen(true);
        LOGGER.error("[P2P-DIAG] event=tick_commit_failed group={} last={} 当前计算实例停止发布，请检查中心存档",
                owner, encoder.sequence(), failure);
        // 交给已有的本地退出保护与中心断主恢复。绝不把未落盘的进度继续广播给玩家。
        connection.close();
    }
}
