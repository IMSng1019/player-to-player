package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 中转连接管理器（客户端侧，Phase 2）：维护到中转端（{@code RelayCore}）的
 * <b>共享</b>控制连接，供多条 {@link RelayClient} 中转会话复用。
 * <p>
 * 端点来源：HELLO_ACK 的 relayAddress/relayPort（{@code WorldSession} 在握手后
 * 调用 {@link #configure} 填入；relayAddress 空串 = 服务端兼任中转，复用服务端主机）。
 * <p>
 * 生命周期与世界会话一致：{@code WorldSession.onLeave} 调用 {@link #closeAll}。
 * 连接懒建立（首次需要中转时才连），建立后：
 * <ol>
 *   <li>挂 {@link RelayClient#registerDispatcher}（每条连接一次，RELAY_FORWARD
 *       入站按 sessionId 分发到各中转会话）；</li>
 *   <li>发 RELAY_REGISTER 登记本机 clientId（使本机可被对端经中转寻址）。</li>
 * </ol>
 * 线程模型：{@link #getOrConnect} 阻塞建连，只能在 io/后台线程调用；
 * 同一端点的预备与正式使用共享一次拨号。网络连接在锁外进行，避免阻塞退服与控制连接。
 */
public final class RelayConnector {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/relay-connector");

    /** 配置的中转端点（configure 填入；host 空串表示未配置/不可用）。 */
    private static String host = "";
    private static int port;

    /** 共享中转连接；null = 尚未建立。 */
    private static ControlClient client;
    private static CompletableFuture<ControlConnection> pending;

    private RelayConnector() {
    }

    /**
     * 配置中转端点（WorldSession 握手后调用）。
     *
     * @param relayHost 中转主机；空串 = 无独立中转（调用方应传服务端主机作兜底）
     * @param relayPort 中转端口；&le;0 表示中转不可用
     */
    public static synchronized void configure(String relayHost, int relayPort) {
        String next = relayHost == null ? "" : relayHost.trim();
        if (!next.equals(host) || relayPort != port) closeAll();
        host = next;
        port = relayPort;
    }

    /** 中转是否已配置且可用。 */
    public static synchronized boolean available() {
        return !host.isEmpty() && port > 0 && port <= 65535;
    }

    /**
     * 获取（或懒建立）共享中转连接（阻塞，io/后台线程调用）。
     *
     * @throws IOException 未配置中转或建连失败
     */
    public static ControlConnection getOrConnect() throws IOException {
        try {
            return prepare().get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("中转连接等待被中断", interrupted);
        } catch (ExecutionException failed) {
            throw new IOException("中转连接失败", failed.getCause());
        }
    }

    /** 只建立共享 TCP 并注册身份。尚未收到中心指令时不创建会话，不发送游戏流量。 */
    static synchronized CompletableFuture<ControlConnection> prepare() {
        if (!available()) return CompletableFuture.failedFuture(new IOException("中转端点未配置或不可用"));
        if (pending != null) return pending;
        if (client != null) {
            ControlConnection existing = client.connection();
            if (existing != null) {
                // 闲置的中转 TCP 可能早已半开。新会话先确认这条管道仍能双向收发。
                return probe(existing).whenComplete((connection, error) -> {
                    // 保留仍有其他业务入站的连接。若心跳也连续失联，下一次撮合应重新拨号。
                    if (error != null && !existing.isResponsive()) existing.close();
                });
            }
            // 旧连接已死：整体丢弃重建（ControlClient 的事件循环随 close 释放）
            client.close();
            client = null;
        }
        ControlClient cc = new ControlClient(host, port);
        // RELAY_FORWARD 入站分发器：每条连接只注册一次（HandlerRegistry 拒绝重复注册）
        RelayClient.registerDispatcher(cc);
        UUID selfId = NodeContext.get().clientId();
        var future = new CompletableFuture<ControlConnection>();
        pending = future;
        ThreadPools.startBlocking("relay-connect", () -> {
            try {
                ControlConnection conn = cc.connect();
                synchronized (RelayConnector.class) {
                    // 换服时旧拨号可能仍在 DNS/TCP 中，归来后只释放自己，不得重新登记旧身份。
                    if (pending != future) {
                        cc.close();
                        return;
                    }
                    JsonObject reg = new JsonObject();
                    reg.addProperty("clientId", selfId.toString());
                    conn.send(ControlMessage.of(MessageType.RELAY_REGISTER, reg));
                }
                // 登记处理在中转端事件循环内同步完成，同连接紧随其后的 PONG 就是有序回执。
                // 旧中转端也会回显 _rid，不要求新消息或版本升级。等待不能持有换服锁。
                probe(conn).get(5, TimeUnit.SECONDS);
                synchronized (RelayConnector.class) {
                    if (pending != future || !conn.isOpen()) {
                        throw new IOException("中转登记期间连接失效");
                    }
                    client = cc;
                    pending = null;
                }
                LOGGER.info("[P2P-DIAG] event=relay_connected client={}", selfId);
                future.complete(conn);
            } catch (Exception failure) {
                cc.close();
                synchronized (RelayConnector.class) {
                    if (pending == future) pending = null;
                }
                future.completeExceptionally(failure);
            }
        });
        return future;
    }

    private static CompletableFuture<ControlConnection> probe(ControlConnection connection) {
        return connection.request(ControlMessage.of(MessageType.PING))
                .orTimeout(5, TimeUnit.SECONDS)
                .thenApply(reply -> {
                    if (reply.type() != MessageType.PONG || !connection.isOpen()) {
                        throw new IllegalStateException("中转双向确认失败");
                    }
                    return connection;
                });
    }

    /** 关闭共享中转连接（世界会话结束时调用；幂等）。 */
    public static synchronized void closeAll() {
        host = "";
        port = 0;
        if (pending != null) {
            var obsolete = pending;
            pending = null;
            obsolete.completeExceptionally(new IOException("中转会话已失效"));
        }
        if (client != null) {
            client.close();
            client = null;
            LOGGER.info("中转连接已关闭");
        }
    }
}
