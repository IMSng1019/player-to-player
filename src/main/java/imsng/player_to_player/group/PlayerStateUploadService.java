package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 组内玩家完整 NBT 的实时确认上传器。
 * 同一玩家只保留最新状态；与最后确认内容相同则跳过，失败状态留在 pending 中。
 */
public final class PlayerStateUploadService {

    private static final Logger LOGGER =
            LoggerFactory.getLogger("player_to_player/player-upload");

    /** 子进程内序号跨上行器保持，父进程 WorkerEnvelope 在转发时加上本次计算进程的号段。 */
    private static final AtomicLong UPLOAD_SEQUENCE = new AtomicLong();
    /** 同一玩家仅允许一条在途写。不同玩家独立等待，避免拥塞时无限放大中心刷盘压力。 */
    private static final int MAX_IN_FLIGHT = 4;

    private final ControlConnection connection;
    private final Executor executor;
    private final Consumer<Runnable> retryScheduler;
    private record QueuedState(CompoundTag tag, long version) { }
    private record Confirmation(long version, CompletableFuture<Void> future) { }
    private final Map<UUID, QueuedState> pending = new LinkedHashMap<>();
    private final Map<UUID, byte[]> confirmed = new java.util.HashMap<>();
    /**
     * 已发出更新但尚未取得可信ACK的玩家。旧confirmed仍可供退出快照兜底，但不能再
     * 用于去重：A已确认→B超时→又回到A时，必须发送A的新序号屏障，阻止迟到B覆盖。
     */
    private final Set<UUID> uncertainWrites = new HashSet<>();
    private final Map<UUID, List<Confirmation>> confirmations = new java.util.HashMap<>();

    private boolean workerRunning;
    private boolean transferPaused;
    private final Map<UUID, CompletableFuture<ControlMessage>> inFlight = new java.util.HashMap<>();
    private final Set<UUID> deferred = new HashSet<>();
    private volatile boolean shutdown;

    public PlayerStateUploadService(ControlConnection connection, Executor executor,
                                    Consumer<Runnable> retryScheduler) {
        this.connection = connection;
        this.executor = executor;
        this.retryScheduler = retryScheduler;
    }

    public void offer(UUID playerId, CompoundTag state) {
        if (shutdown || playerId == null || state == null) {
            return;
        }
        synchronized (pending) {
            if (shutdown) return;
            deferred.remove(playerId);
            pending.put(playerId, new QueuedState(state.copy(), UPLOAD_SEQUENCE.incrementAndGet()));
            startWorkerLocked();
        }
    }

    /**
     * 分离最终玩家状态与该玩家的实时上行共用串行通路。仅在本快照（或其后的更新）
     * 收到 durable ACK 后完成，防止“直接另发最终包”被较早的实时包反向覆盖。
     */
    public CompletableFuture<Void> offerConfirmed(UUID playerId, CompoundTag state) {
        if (playerId == null || state == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("玩家最终快照缺失"));
        }
        synchronized (pending) {
            if (shutdown) {
                return CompletableFuture.failedFuture(new IllegalStateException("玩家上行器已停止"));
            }
            long version = UPLOAD_SEQUENCE.incrementAndGet();
            CompletableFuture<Void> future = new CompletableFuture<>();
            confirmations.computeIfAbsent(playerId, ignored -> new ArrayList<>())
                    .add(new Confirmation(version, future));
            deferred.remove(playerId);
            pending.put(playerId, new QueuedState(state.copy(), version));
            startWorkerLocked();
            return future;
        }
    }

    private void startWorkerLocked() {
        // 失联后保留最新 NBT 供最终本地保存。退出重连不会恢复这一代玩家写权。
        if (!workerRunning && !pending.isEmpty() && !shutdown && !transferPaused
                && inFlight.size() < MAX_IN_FLIGHT && connection.isOpen()) {
            workerRunning = true;
            executor.execute(this::drainLoop);
        }
    }

    /**
     * 编码仅使用一个工作线程，不阻塞等待网络。轮到某玩家后就把它移到队尾，即使新的
     * offer 在编码、等待响应时覆盖同一键，也不会长时间抢占其他玩家的机会。
     */
    private void drainLoop() {
        while (true) {
            UUID id;
            QueuedState state;
            synchronized (pending) {
                if (shutdown || transferPaused || !connection.isOpen() || inFlight.size() >= MAX_IN_FLIGHT) {
                    workerRunning = false;
                    return;
                }
                id = pending.keySet().stream()
                        .filter(key -> !inFlight.containsKey(key) && !deferred.contains(key))
                        .findFirst().orElse(null);
                if (id == null) {
                    workerRunning = false;
                    return;
                }
                state = pending.remove(id);
                pending.put(id, state);
            }
            try {
                byte[] gzip = PlayerStateNbt.encode(state.tag());
                CompletableFuture<ControlMessage> request;
                synchronized (pending) {
                    // 与 pauseForTransfer 共用发包临界区，迁移不会漏等正在派发的玩家。
                    if (shutdown || transferPaused || !connection.isOpen() || pending.get(id) != state) continue;
                    if (!uncertainWrites.contains(id) && Arrays.equals(confirmed.get(id), gzip)) {
                        request = null;
                    } else {
                        JsonObject json = new JsonObject();
                        json.addProperty("playerUuid", id.toString());
                        json.addProperty("uploadSequence", state.version());
                        uncertainWrites.add(id);
                        request = connection.request(ControlMessage.of(MessageType.PLAYER_DATA_UPLOAD, json, gzip))
                                .orTimeout(Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                        inFlight.put(id, request);
                    }
                }
                if (request == null) {
                    confirm(id, state, gzip);
                    continue;
                }
                request.whenComplete((reply, error) -> {
                    if (error != null) failed(id, state, error);
                    else if (reply == null || reply.type() != MessageType.PLAYER_DATA
                            || !JsonUtil.getBoolean(reply.json(), "written", false)) {
                        failed(id, state, new IllegalStateException("玩家实时上行未获写盘确认"));
                    } else confirm(id, state, gzip);
                });
            } catch (Exception error) {
                failed(id, state, error);
            }
        }
    }

    /** 退避只作用于失败的那个版本，较新的快照可以直接取代它，其他玩家继续发送。 */
    private void failed(UUID id, QueuedState state, Throwable error) {
        synchronized (pending) {
            inFlight.remove(id);
            if (shutdown || !connection.isOpen()) return;
            if (pending.get(id) == state) deferred.add(id);
            startWorkerLocked();
        }
        LOGGER.warn("玩家实时状态上行失败，保留最新状态等待重试: {}", id, error);
        retryScheduler.accept(() -> {
            synchronized (pending) {
                if (pending.get(id) == state && deferred.remove(id)) startWorkerLocked();
            }
        });
    }

    /** ACK只确认不晚于该快照的等待者，较新的最终快照仍须等待自己的写盘。 */
    private void confirm(UUID playerId, QueuedState state, byte[] gzip) {
        List<CompletableFuture<Void>> completed = new ArrayList<>();
        synchronized (pending) {
            if (shutdown) return;
            inFlight.remove(playerId);
            confirmed.put(playerId, gzip.clone());
            uncertainWrites.remove(playerId);
            QueuedState current = pending.remove(playerId);
            if (current != null && current != state) pending.put(playerId, current);
            List<Confirmation> waiting = confirmations.get(playerId);
            if (waiting != null) {
                waiting.removeIf(confirmation -> {
                    if (confirmation.version() > state.version()) return false;
                    completed.add(confirmation.future());
                    return true;
                });
                if (waiting.isEmpty()) confirmations.remove(playerId);
            }
            startWorkerLocked();
        }
        completed.forEach(future -> future.complete(null));
    }

    /** 退出构建最终数据时取得最新待传状态；没有 pending 则返回最后确认版本。 */
    public byte[] latestEncoded(UUID playerId) {
        synchronized (pending) {
            QueuedState state = pending.get(playerId);
            if (state != null) {
                try {
                    return PlayerStateNbt.encode(state.tag());
                } catch (Exception e) {
                    LOGGER.warn("编码退出玩家状态失败: {}", playerId, e);
                }
            }
            byte[] value = confirmed.get(playerId);
            return value != null ? value.clone() : null;
        }
    }

    /** 暂停期间仍保留最新内存快照，取消后按原串行顺序继续，不把它写到中心的迁移检查点之后。 */
    CompletableFuture<Void> pauseForTransfer() {
        synchronized (pending) {
            if (shutdown) throw new IllegalStateException("玩家上行已停止，无法开始迁移");
            transferPaused = true;
            return CompletableFuture.allOf(inFlight.values().toArray(CompletableFuture[]::new));
        }
    }

    void resumeAfterAbort() {
        synchronized (pending) {
            if (!transferPaused) return;
            transferPaused = false;
            startWorkerLocked();
        }
    }

    public void shutdown() {
        List<CompletableFuture<Void>> abandoned = new ArrayList<>();
        synchronized (pending) {
            shutdown = true;
            confirmations.values().forEach(list -> list.forEach(c -> abandoned.add(c.future())));
            confirmations.clear();
            pending.clear();
            inFlight.clear();
            deferred.clear();
        }
        abandoned.forEach(future -> future.completeExceptionally(
                new IllegalStateException("玩家上行器在最终状态确认前停止")));
    }
}
