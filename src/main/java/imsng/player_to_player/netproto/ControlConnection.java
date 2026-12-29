package imsng.player_to_player.netproto;

import java.net.SocketAddress;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 一条控制协议连接的抽象（服务端视角的"某个客户端"，或客户端视角的"服务端/中转端"）。
 * <p>
 * 实现位于 netproto 包内（基于 Netty Channel）。消息处理器（{@link MessageHandler}）
 * 只面向本接口编程，不接触 Netty 细节 —— 这样 Phase 2 的 P2P 加密通道也可以
 * 实现本接口，让上层逻辑对"经服务端"还是"点对点"透明。
 */
public interface ControlConnection {

    /** 异步发送一条消息（fire-and-forget，进入 Netty 出站队列即返回）。 */
    void send(ControlMessage message);

    /**
     * 请求-响应模式发送：自动在本次出站的 JSON 副本中写入自增 {@code _rid}，
     * 不改写调用方的消息。二进制附件由异步编码器直接读取，发送后应保持只读。
     * 返回的 future 在收到携带相同 _rid 的应答帧时完成；
     * 超过 {@link Protocol#REQUEST_TIMEOUT_MILLIS} 未应答则以 TimeoutException 异常完成。
     * <p>
     * 注意：不得在 MC 主线程上 join()/get() 阻塞等待，用 thenAccept 链式处理
     * 或在后台线程等待。
     */
    CompletableFuture<ControlMessage> request(ControlMessage message);

    /** 对端网络地址（日志与打洞 endpoint 交换用）。 */
    SocketAddress remoteAddress();

    /** 当前控制连接实际选用的本地地址。仅显式允许局域网协商时读取，无本地地址则跳过。 */
    default SocketAddress localAddress() { return null; }

    /**
     * 对端身份（HELLO 握手完成后由握手处理器设置；握手前为 null）。
     * 服务端用它把连接与玩家/组关联起来。
     */
    UUID peerId();

    /** 设置对端身份（仅握手处理器调用）。 */
    void setPeerId(UUID peerId);

    /** 登录前专用下载连接：没有玩家身份，限制为环境读取，不能升级成控制会话。 */
    default void restrictToEnvironment() {
        throw new UnsupportedOperationException("此连接不支持登录前环境下载");
    }

    /** 已验证的旧主在退出时重连，只允许完成退出事务和所需的世界字段核验。 */
    default void restrictToExit() {
        throw new UnsupportedOperationException("此连接不支持退出重连");
    }

    /** 只能办理退出事务的重连不会重新成为活跃玩家，也不能否决其他成员的故障接管。 */
    default boolean isExitOnly() { return false; }

    /** 连接是否仍然可用。 */
    boolean isOpen();

    /** 允许新玩家路由到这个连接。短暂探活失败只暂缓新路由，断连清理仍以通道关闭为准。 */
    default boolean isResponsive() { return isOpen(); }

    /** 关闭连接（幂等）。 */
    void close();
}
