package imsng.player_to_player.client.group;

import imsng.player_to_player.client.session.SwitchTelemetry;
import imsng.player_to_player.client.session.WorldSession;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.p2p.P2PSessions;
import imsng.player_to_player.p2p.PreparedTunnel;
import imsng.player_to_player.p2p.ReliableChannel;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.UUID;

/** 副客户端加入：先准备经对端确认的传输，再走原版断开/登录。失败保留当前世界。 */
public final class SecondaryJoiner {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/secondary");
    private SecondaryJoiner() { }

    /** 后台准备，不触碰当前 Minecraft 世界；合并可在冻结前调用。 */
    public static PreparedTunnel prepare(ControlConnection conn, UUID primary, UUID transaction) throws Exception {
        SwitchTelemetry.mark("transport_begin");
        var transport = P2PSessions.connect(conn, primary);
        if (!WorldSession.isCurrentConnection(conn)) {
            transport.close();
            throw new IllegalStateException("准备期间世界会话已经结束");
        }
        var prepared = PreparedTunnel.prepare(new ReliableChannel(transport, "join:" + transaction),
                transaction.toString());
        SwitchTelemetry.mark("transport_prepared");
        return prepared;
    }

    /** 原版断开完成后才通知旧主关闭 LAN；登录完成由独立阶段计时记录。 */
    public static void activate(Minecraft minecraft, ControlConnection conn, UUID primary,
                                PreparedTunnel prepared, Runnable disconnected) throws Exception {
        activate(minecraft, conn, primary, prepared, () -> true, disconnected);
    }

    /** 最终渲染切换可附加事务门槛；后台准备完不代表当前交接仍允许使用这条隧道。 */
    public static void activate(Minecraft minecraft, ControlConnection conn, UUID primary,
                                PreparedTunnel prepared, java.util.function.BooleanSupplier beforeSwitch,
                                Runnable disconnected) throws Exception {
        activateTracked(minecraft, conn, primary, prepared, beforeSwitch, (port, leftGroup) -> disconnected.run());
    }

    @FunctionalInterface
    interface Switching {
        void connecting(int port, boolean oldGroupClosed);
    }

    /** 返回实际监听端口及旧组游戏连接是否已关闭。新服的 JOIN 和地形到达仍需另外确认。 */
    static void activateTracked(Minecraft minecraft, ControlConnection conn, UUID primary,
                                PreparedTunnel prepared, java.util.function.BooleanSupplier beforeSwitch,
                                Switching switching) throws Exception {
        if (!WorldSession.isCurrentConnection(conn)) {
            prepared.close();
            throw new IllegalStateException("世界会话已过期");
        }
        int port = prepared.activate();
        minecraft.execute(() -> {
            if (!WorldSession.isCurrentConnection(conn)) {
                prepared.close();
                return;
            }
            try {
                if (!beforeSwitch.getAsBoolean()) {
                    prepared.close();
                    return;
                }
                // 在渲染线程捕获切换前的真实组服连接。若已无旧世界、连接身份不匹配，
                // 或原版尚未完成关闭，保守等待最终落地，绝不凭新隧道的监听口通知旧主停服。
                var old = minecraft.getConnection();
                boolean oldGroup = minecraft.level != null && old != null
                        && WorldSwitcher.isGroupGame(old.getConnection());
                WorldSwitcher.switchToTunnel(minecraft, port);
                switching.connecting(port, oldGroup && minecraft.getConnection() != old
                        && !old.getConnection().isConnected());
            } catch (RuntimeException failure) {
                prepared.close();
                SwitchTelemetry.finish("switch_failed");
                LOGGER.error("预建隧道激活后的原版切换失败", failure);
                WorldSession.transitionFailed(conn, "无法完成组世界连接，请稍后重新连接。");
            }
        });
    }

    public static void join(Minecraft minecraft, ControlConnection conn, UUID primary) {
        PreparedTunnel prepared = null;
        try {
            prepared = prepare(conn, primary, UUID.randomUUID());
            activate(minecraft, conn, primary, prepared, () -> { });
        } catch (Exception failure) {
            if (prepared != null) prepared.close();
            SwitchTelemetry.finish("transport_failed");
            LOGGER.error("加入组世界准备失败，保持当前世界连接", failure);
            WorldSession.transitionFailed(conn, "无法连接组内主客户端，请检查网络后重试。");
        }
    }
}
