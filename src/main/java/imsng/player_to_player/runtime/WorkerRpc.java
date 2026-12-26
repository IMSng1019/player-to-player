package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.util.JsonUtil;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 仅用于父子进程的异步 RPC。停服保存/预同步可能超过远端控制协议的 15 秒默认超时，
 * 因此使用独立序号；连接断开会统一异常完成所有等待，不把超时误当成 COMMIT/ABORT。
 */
public final class WorkerRpc {
    private final AtomicLong sequence = new AtomicLong();
    private final Map<Long, CompletableFuture<ControlMessage>> pending = new ConcurrentHashMap<>();
    private final Function<ControlMessage, CompletionStage<ControlMessage>> handler;
    private final BiConsumer<ControlConnection, ControlMessage> events;
    private volatile ControlConnection connection;

    public WorkerRpc(Function<ControlMessage, CompletionStage<ControlMessage>> handler,
                     BiConsumer<ControlConnection, ControlMessage> events) {
        this.handler = handler;
        this.events = events;
    }
    public void register(HandlerRegistry registry) {
        registry.on(MessageType.WORKER_CONTROL, this::receive);
        registry.on(MessageType.WORKER_EVENT, this::event);
    }
    public synchronized void attach(ControlConnection conn) { connection = conn; }
    public ControlConnection connection() { return connection; }
    public CompletableFuture<ControlMessage> request(String op, JsonObject json) {
        JsonObject payload = json == null ? new JsonObject() : json.deepCopy();
        payload.addProperty("op", op);
        return request(ControlMessage.of(MessageType.WORKER_CONTROL, payload));
    }
    public synchronized CompletableFuture<ControlMessage> request(ControlMessage message) {
        ControlConnection conn = connection;
        if (conn == null || !conn.isOpen()) return CompletableFuture.failedFuture(new IOException("计算进程IPC已断开"));
        long id = sequence.incrementAndGet();
        JsonObject json = message.json().deepCopy();
        json.addProperty("_workerRid", id);
        var future = new CompletableFuture<ControlMessage>();
        pending.put(id, future);
        try { conn.send(ControlMessage.of(MessageType.WORKER_CONTROL, json, message.binary())); }
        catch (RuntimeException error) { pending.remove(id); future.completeExceptionally(error); }
        return future;
    }
    public void emit(String op, JsonObject json, byte[] binary) {
        ControlConnection conn = connection;
        if (conn == null || !conn.isOpen()) {
            // 父进程异常结束后，子服仍要完成原版保存和全部 SERVER_STOPPED 回调。
            // 此时两条单向停止通知已无接收方，不能抛异常打断后续清理。正常事件和
            // 必须取得确认的退出数据请求仍按原规则报错，断线绝不代表提交成功。
            if ("stopped".equals(op) || "server_stopped".equals(op) || "load".equals(op)) return;
            throw new IllegalStateException("计算进程IPC已断开");
        }
        JsonObject payload = json == null ? new JsonObject() : json.deepCopy();
        payload.addProperty("op", op);
        conn.send(ControlMessage.of(MessageType.WORKER_EVENT, payload, binary));
    }
    private void receive(ControlConnection conn, ControlMessage message) {
        if (conn != connection) { conn.close(); return; }
        long id = message.json().get("_workerRid").getAsLong();
        try {
            handler.apply(message).whenComplete((result, error) -> reply(conn, id, result, error));
        } catch (Throwable error) { reply(conn, id, null, error); }
    }
    private void reply(ControlConnection conn, long id, ControlMessage result, Throwable error) {
        JsonObject json = result != null ? result.json().deepCopy() : new JsonObject();
        json.addProperty("_workerReply", id);
        if (error != null) json.addProperty("workerError", error.toString());
        conn.send(ControlMessage.of(MessageType.WORKER_EVENT, json,
                result != null ? result.binary() : ControlMessage.NO_BINARY));
    }
    private void event(ControlConnection conn, ControlMessage message) {
        if (conn != connection) { conn.close(); return; }
        if (message.json().has("_workerReply")) {
            var future = pending.remove(message.json().get("_workerReply").getAsLong());
            if (future == null) return;
            String error = JsonUtil.getString(message.json(), "workerError", "");
            if (error.isEmpty()) future.complete(message);
            else future.completeExceptionally(new IOException(error));
        } else events.accept(conn, message);
    }
    public void disconnected() {
        List<CompletableFuture<ControlMessage>> unfinished;
        synchronized (this) {
            // 与 request 的登记和 attach 的换代互斥。先摘出旧请求，回调发起的重连不受影响。
            connection = null;
            unfinished = List.copyOf(pending.values());
            pending.clear();
        }
        // 完成 future 可能在当前线程同步回调区块申请或释放，并获取区块生命周期锁。
        // 发送方持有该锁再进入 request，因此断连方必须先释放 RPC 锁，避免两线程互等。
        IOException error = new IOException("计算进程IPC连接已断开，未完成操作不能视为成功");
        unfinished.forEach(future -> future.completeExceptionally(error));
    }
    public static ControlMessage ok() { return ControlMessage.of(MessageType.WORKER_EVENT); }
}
