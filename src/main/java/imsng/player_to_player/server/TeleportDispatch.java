package imsng.player_to_player.server;

import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 以被传送玩家为单位串行下发。每人最多一条在途指令和一条尚未发送的新指令，
 * 不同玩家互不等待。仅当执行端明确表示尚未移动玩家时才可重选组和重试。
 */
final class TeleportDispatch {
    private static final String REPLACED = "传送已被更新的指令取代，未执行";
    private final Map<UUID, Request> active = new HashMap<>();
    private final Executor retry;
    private final LongSupplier clock;

    TeleportDispatch() {
        this(CompletableFuture.delayedExecutor(250, TimeUnit.MILLISECONDS));
    }

    TeleportDispatch(Executor retry) {
        this(retry, System::nanoTime);
    }

    TeleportDispatch(Executor retry, LongSupplier clock) {
        this.retry = retry;
        this.clock = clock;
    }

    private static final class Request {
        final Supplier<CompletableFuture<ControlMessage>> route;
        final CompletableFuture<String> result = new CompletableFuture<>();
        // 排队也计入原始 COMMAND_RELAY 的超时预算，不能为每次重试重新计时。
        final long deadline;
        String waitReason = "";
        boolean inFlight;
        Request next;

        Request(Supplier<CompletableFuture<ControlMessage>> route, long now) {
            this.route = route;
            this.deadline = now + TimeUnit.MILLISECONDS.toNanos(Protocol.REQUEST_TIMEOUT_MILLIS - 1500);
        }
    }

    CompletableFuture<String> send(UUID player, Supplier<CompletableFuture<ControlMessage>> route) {
        Request request = new Request(route, clock.getAsLong());
        Request replaced;
        boolean start;
        synchronized (active) {
            Request current = active.get(player);
            start = current == null || !current.inFlight;
            if (start) {
                // 尚未发出或上一轮明确返回 pending，旧定时器会在 attempt 中失效。
                replaced = active.put(player, request);
            } else {
                // 原版可能已经执行，必须等终态回执。后续只保留最新一条未发送指令。
                replaced = current.next;
                current.next = request;
            }
        }
        if (replaced != null) replaced.result.complete(REPLACED);
        if (start) attempt(player, request);
        return request.result;
    }

    private void attempt(UUID player, Request request) {
        synchronized (active) {
            if (active.get(player) != request || request.inFlight) return;
            request.inFlight = true;
        }
        // 查组、网络调用和完成 future 都在锁外，避免回调重入时阻塞其他玩家。
        if (clock.getAsLong() - request.deadline >= 0 || request.result.isCancelled()) {
            String reason = switch (request.waitReason) {
                case "ownership" -> "仍在等待目标区块授权或组间合并";
                case "terrain" -> "目标区块仍在加载";
                case "switching" -> "玩家所在组尚未就绪";
                default -> "传送落点未及时就绪";
            };
            finish(player, request, reason + "，未执行，请稍后重试");
            return;
        }
        try {
            request.route.get().whenComplete((reply, error) -> {
                if (error != null || reply == null) {
                    finish(player, request, "传送执行组未应答，执行结果未确认");
                    return;
                }
                boolean normal = reply.type() == MessageType.COMMAND_RELAY;
                // Gson 会把任意非 "true" 字符串转成 false，不能据此推断旧指令一定没执行。
                var executedFlag = reply.json().get("executed");
                var pendingFlag = reply.json().get("teleportPending");
                boolean confirmed = normal && executedFlag != null && executedFlag.isJsonPrimitive()
                        && executedFlag.getAsJsonPrimitive().isBoolean();
                boolean executed = confirmed && executedFlag.getAsBoolean();
                if (confirmed && !executed && pendingFlag != null && pendingFlag.isJsonPrimitive()
                        && pendingFlag.getAsJsonPrimitive().isBoolean() && pendingFlag.getAsBoolean()) {
                    // 只接受有限的枚举含义，不原样转发对端可控的文本。旧端无此字段时沿用原提示。
                    request.waitReason = JsonUtil.getString(reply.json(), "teleportWait", "");
                    finish(player, request, null);
                    return;
                }
                new CommandAggregator(1, message -> finish(player, request, message)).record(
                        false, executed, JsonUtil.getString(reply.json(), "message", ""));
            });
        } catch (RuntimeException error) {
            finish(player, request, "传送请求异常，执行结果未确认");
        }
    }

    /** message 为 null 仅表示已确认未执行且允许重试，超时或断线绝不自动重发。 */
    private void finish(UUID player, Request request, String message) {
        Request next;
        synchronized (active) {
            if (active.get(player) != request) return;
            next = request.next;
            request.next = null;
            if (next != null) {
                active.put(player, next);
            } else if (message != null) {
                active.remove(player);
            } else {
                request.inFlight = false;
            }
        }
        if (next == null && message == null) {
            try {
                retry.execute(() -> attempt(player, request));
            } catch (RuntimeException rejected) {
                finish(player, request, "传送重试调度失败，未执行");
            }
            return;
        }
        request.result.complete(message == null ? REPLACED : message);
        if (next != null) attempt(player, next);
    }
}
