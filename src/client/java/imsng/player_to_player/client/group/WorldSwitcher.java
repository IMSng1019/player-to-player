package imsng.player_to_player.client.group;

import imsng.player_to_player.client.session.SwitchTelemetry;
import imsng.player_to_player.group.ConnectionSwitchGuard;

import imsng.player_to_player.netproto.TerrainReadyPacket;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.Connection;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * 世界切换协调器（Phase 2）：把玩家从物理服务端的世界"搬"进组世界。
 * <p>
 * 规范流程：客户端先正常加入物理服务端（Phase 1 会话：握手/环境同步/角色申请
 * 都经这条连接完成），随后按指派角色<b>编排性断开</b>并切换 ——
 * <ul>
 *   <li>主客户端 → 打开本地存档（集成服务端接管世界演算）；</li>
 *   <li>副客户端 → 连接 127.0.0.1 隧道口（经 P2P 进入主客户端的集成服务端）。</li>
 * </ul>
 * <b>切换保护</b>：整个同步调用旁路耐久退出拦截，旧连接的 DISCONNECT 事件
 * 单独按连接身份消费。Netty 线程提前发出事件不会结束调用线程的保护，原版
 * ConnectScreen 内再次 disconnect 也不会误关刚启动的计算服务端。
 * <p>
 * <b>隧道地址登记</b>：副客户端经隧道连接时也会触发 JOIN 事件，
 * {@code WorldSession.onJoin} 以 {@link #isTunnel} 识别并跳过新会话建立。
 * <p>
 * 两个 switch 方法必须在客户端主线程调用（内部 assert）；调用方从后台线程
 * 经 {@code minecraft.execute} 投递。
 */
public final class WorldSwitcher {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/switcher");

    private static final ConnectionSwitchGuard SWITCHING = new ConnectionSwitchGuard();

    /** 只复制服务器列表中的逻辑身份。不同组服不共享可变的图标、资源包选择或服务器条目。 */
    private record Destination(String name, String address) { }
    private static volatile Destination destination;

    private WorldSwitcher() {
    }

    // ------------------------------------------------------------ 旗标与登记

    /** Fabric 回调可能在 Netty 线程到达，只消费属于旧游戏连接的事件。 */
    public static boolean consumeSwitchDisconnect(Connection connection) {
        return SWITCHING.consumeDisconnect(connection);
    }

    /** 只有真正接入本轮已登记桥的游戏连接才按远端区块到达情况控制预测。 */
    public static void bindGroupGame(Connection game) {
        SWITCHING.bindGroupGame(game);
    }

    public static boolean isGroupGame(Connection game) {
        return SWITCHING.isGroupGame(game);
    }

    /**
     * 每条真实游戏隧道只报告一次原版加载页已经关闭且落点已实际收到。不要依赖合并遥测，
     * 分离、正常换主和断主接替也会新建游戏连接。旧端缺少频道时仍沿用原版保护时长。
     */
    public static void reportTerrainReady(Minecraft client) {
        var handler = client.getConnection();
        if (handler == null || !SWITCHING.needsTerrainNotice(handler.getConnection())) return;
        var player = client.player;
        if (player == null || player.connection != handler || client.level == null || client.screen != null
                || !player.isAlive() || !handler.getConnection().isConnected() || !hasPlayerChunk(player)
                || !ClientPlayNetworking.canSend(TerrainReadyPacket.ID)
                || !SWITCHING.claimTerrainNotice(handler.getConnection())) return;
        try {
            ClientPlayNetworking.send(TerrainReadyPacket.INSTANCE);
        } catch (RuntimeException closing) {
            LOGGER.debug("组服地形回执未送达，保留原版登录保护", closing);
        }
    }

    /** 退出拦截器查询同步作用域；不能与异步断连事件共用一次性布尔值。 */
    public static boolean isSwitching() {
        return SWITCHING.isSwitching();
    }

    /** 会话结束时清除旧连接许可及隧道身份，不改变当前调用栈的作用域。 */
    public static void reset() {
        SWITCHING.clear();
        destination = null;
    }

    private static void runSwitch(Minecraft minecraft, Runnable transition) {
        if (!minecraft.isSameThread()) {
            throw new IllegalStateException("世界切换必须在客户端主线程调用");
        }
        var handler = minecraft.getConnection();
        Connection oldConnection = minecraft.level != null && handler != null ? handler.getConnection() : null;
        SWITCHING.run(oldConnection, transition);
    }

    /** 当前世界关闭与 Minecraft 清理必须在同一保护作用域内，先关连接再清理世界。 */
    private static void disconnectCurrentWorld(Minecraft minecraft) {
        if (minecraft.level != null) {
            minecraft.level.disconnect();
            minecraft.disconnect();
        }
    }

    /** 分离等待等同步调用入口；不会留下可被下次真正退出误消费的全局旗标。 */
    public static void disconnectForSwitchNow(Minecraft minecraft) {
        runSwitch(minecraft, () -> disconnectCurrentWorld(minecraft));
    }

    /** 仅在事务和控制会话仍有效时执行旧游戏断开，防止渲染队列中的迟到任务关掉下一个世界。 */
    public static java.util.concurrent.CompletableFuture<Void> disconnectForSwitch(
            Minecraft minecraft, java.util.function.BooleanSupplier current) {
        var done = new java.util.concurrent.CompletableFuture<Void>();
        minecraft.execute(() -> {
            try {
                if (!current.getAsBoolean()) throw new IllegalStateException("合并断开已失效");
                disconnectForSwitchNow(minecraft);
                done.complete(null);
            } catch (Throwable error) { done.completeExceptionally(error); }
        });
        return done;
    }

    /** 只在物理服完成预检并进入 PLAY 后保存原地址。换主时旧游戏连接可能早已断开。 */
    public static void rememberDestination(ServerData data) {
        destination = new Destination(data.name, data.ip);
    }

    public static boolean isTunnel(ServerData data) {
        return matchingTunnelPort(data) > 0;
    }

    public static int matchingTunnelPort(ServerData data) {
        return SWITCHING.bridgePort(data);
    }

    /** 只有本模组正在发起的回环连接跳过环境预检，普通重连必须重新确认对应世界。 */
    public static boolean beginConnection(ServerAddress address, ServerData data) {
        if (SWITCHING.connectingToBridge(data, address.getHost(), address.getPort())) return true;
        SWITCHING.clearBridge();
        return false;
    }

    /** ClientLevel.hasChunkAt 在本版客户端不能证明收到区块。计时、重定向和移动应看到同一份缓存。 */
    public static boolean hasPlayerChunk(net.minecraft.client.player.LocalPlayer player) {
        var pos = player.chunkPosition();
        return player.level().getChunkSource().hasChunk(pos.x, pos.z);
    }

    // ------------------------------------------------------------ 切换动作

    /**
     * 切换到本地世界（主客户端；客户端主线程）。
     * <p>
     * {@code WorldOpenFlows.checkForBackupAndLoad} 走原版"打开单人存档"的完整
     * 管线（版本备份确认、实验性设置确认、数据包校验、集成服务端启动），
     * 与原版行为最大兼容 —— 存档根用组世界文件夹下的 data/primary（而非游戏
     * 默认 saves 目录），互不污染。
     *
     * @param savesRoot 存档根目录（LevelStorageSource 的根）
     * @param saveName  存档目录名
     * @param onFail    打开失败/玩家取消确认时的回退（渲染线程调用）
     */
    public static void switchToLocalWorld(Minecraft minecraft, Path savesRoot,
                                          String saveName, Runnable onFail) {
        if (!minecraft.isSameThread()) {
            throw new IllegalStateException("switchToLocalWorld 必须在客户端主线程调用");
        }
        LOGGER.info("编排性断开物理服务端，打开本地组世界: {}/{}", savesRoot, saveName);
        SwitchTelemetry.mark("disconnect_begin");
        runSwitch(minecraft, () -> {
            disconnectCurrentWorld(minecraft);
            // 原版"选择世界界面打开存档"的同款入口（签名已 javap 核实）；
            // 失败回调里除业务回退外把玩家送回标题屏，避免卡在空屏。
            SwitchTelemetry.mark("local_load_begin");
            new WorldOpenFlows(minecraft, LevelStorageSource.createDefault(savesRoot))
                    .checkForBackupAndLoad(saveName, () -> {
                        LOGGER.error("本地组世界打开失败/被取消: {}", saveName);
                        SwitchTelemetry.finish("load_cancelled_or_failed");
                        minecraft.setScreen(new TitleScreen());
                        onFail.run();
                    });
        });
    }

    /**
     * 切换到隧道世界（副客户端；客户端主线程）：断开物理服务端，
     * 经 127.0.0.1 隧道口连接主客户端的集成服务端。
     *
     * @param port 已准备好的本机回环桥端口。网络连接始终使用这个端口。
     */
    public static void switchToTunnel(Minecraft minecraft, int port) {
        if (!minecraft.isSameThread()) {
            throw new IllegalStateException("switchToTunnel 必须在客户端主线程调用");
        }
        var logical = destination;
        if (logical == null) throw new IllegalStateException("组服切换缺少本次已预检的服务器信息");
        LOGGER.info("切换至本次组服游戏隧道，回环端口 {}", port);
        SwitchTelemetry.mark("disconnect_begin");
        runSwitch(minecraft, () -> {
            disconnectCurrentWorld(minecraft);
            // 原版用 ServerAddress 建连，用 ServerData 记录快速加入目标。地图、路径点和按服
            // 分组的客户端模组也会读 ServerData.ip。临时端口不能成为下一次启动的服务器地址。
            ServerData data = new ServerData(logical.name(), logical.address(), ServerData.Type.OTHER);
            SWITCHING.registerBridge(data, port);
            SwitchTelemetry.mark("login_begin");
            // startConnecting 内部还会无条件 disconnect；必须留在同一作用域内。
            ConnectScreen.startConnecting(new JoinMultiplayerScreen(new TitleScreen()), minecraft,
                    new ServerAddress("127.0.0.1", port), data, false);
        });
    }
}
