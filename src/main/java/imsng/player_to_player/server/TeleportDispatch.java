package imsng.player_to_player.server;

import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 传送等待期间主客户端可能切换。只有执行端明确表示尚未移动玩家，才可重新选组下发。 */
final class TeleportDispatch {
    private TeleportDispatch() { }

    static CompletableFuture<String> send(Supplier<CompletableFuture<ControlMessage>> route) {
        CompletableFuture<String> result = new CompletableFuture<>();
        // 给上行的 COMMAND_RELAY 原始请求预留回复时间，不让合并失败后无限追加加载票据。
        attempt(route, result, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Protocol.REQUEST_TIMEOUT_MILLIS - 1500));
        return result;
    }

    private static void attempt(Supplier<CompletableFuture<ControlMessage>> route,
                                CompletableFuture<String> result, long deadline) {
        if (result.isDone()) return;
        if (System.nanoTime() - deadline >= 0) {
            result.complete("传送落点未及时就绪，未执行，请稍后重试");
            return;
        }
        try {
            route.get().whenComplete((reply, error) -> {
                if (error != null || reply == null) {
                    // 应答可能在原版已执行后丢失。不能把断线和超时当成可以重发的等待状态。
                    result.complete("传送执行组未应答，执行结果未确认");
                    return;
                }
                boolean normal = reply.type() == MessageType.COMMAND_RELAY;
                boolean executed = normal && JsonUtil.getBoolean(reply.json(), "executed", false);
                if (normal && reply.json().has("executed") && !JsonUtil.getBoolean(reply.json(), "executed", true)
                        && JsonUtil.getBoolean(reply.json(), "teleportPending", false)) {
                    CompletableFuture.delayedExecutor(250, TimeUnit.MILLISECONDS)
                            .execute(() -> attempt(route, result, deadline));
                    return;
                }
                new CommandAggregator(1, result::complete).record(false, executed,
                        JsonUtil.getString(reply.json(), "message", ""));
            });
        } catch (RuntimeException error) {
            result.complete("传送请求异常，执行结果未确认");
        }
    }
}
