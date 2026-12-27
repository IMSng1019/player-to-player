package imsng.player_to_player.proxy;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.config.ServiceAddress;
import imsng.player_to_player.env.EnvSyncClient;
import imsng.player_to_player.env.EnvSyncServerHandlers;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.env.EnvironmentPreflightInfo;
import imsng.player_to_player.env.EnvironmentPathPolicy;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 中转端环境分发服务（Phase 2；规范：中转服务端"同时可以给主客户端和副客户端
 * 分发模组文件以及配置文件使其环境相同"）。
 * <p>
 * 工作方式（DESIGN.md 路线图"中转端环境分发"）：
 * <ol>
 *   <li><b>上游同步</b>：按 {@link GlobalConfig#parentServerAddress} 连接上级
 *       服务端控制端口，只读预检后以<b>全量视图</b>
 *       （{@link EnvSyncClient#syncTo} 的 null 目标 —— 中转端要向任意目标端
 *       二次分发，必须持有全量环境）同步到 {@link P2PPaths#proxyEnvDir()}；</li>
 *   <li><b>本地清单</b>：同步完成后扫描缓存目录生成清单（volatile 发布，
 *       未就绪期间对客户端的清单请求由 EnvSyncServerHandlers 回 ERROR，
 *       客户端带退避重试）；</li>
 *   <li><b>对外分发</b>：把 {@link EnvSyncServerHandlers} 经
 *       {@link RelayCore#setExtraHandlers} 挂到中转控制端口上 —— 客户端先
 *       ENV_PREFLIGHT 确认指定版本后再发 ENV_FILE_REQUEST，
 *       目标端前缀过滤逻辑与服务端完全同款；</li>
 *   <li><b>定期校验</b>：每 {@link GlobalConfig#proxyEnvResyncMinutes} 分钟
 *       重跑一次同步（EnvSyncClient 本就是"清单→diff→零差异零下载"，
 *       上游无变化时代价只是一次目录扫描），上游更新自动跟进。</li>
 * </ol>
 * 上游不可达时按环境同步重试间隔退避重试，中转/打洞功能不受影响（分发能力
 * 独立降级）。未配置 parentServerAddress 时本服务不启动（只做纯中转）。
 */
public final class ProxyEnvService {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/proxy-env");

    /** 上游同步失败的退避重试间隔（秒）。 */
    private static final long RETRY_SECONDS = 30;

    private final GlobalConfig config;
    private final P2PPaths paths;

    /** 下游分发使用的不可变快照管理器；首次上游同步成功前不启动。 */
    private volatile EnvironmentSnapshotManager snapshots;
    private volatile String worldPath;
    /** 只保存最近握手确认的公开准入版和候选版，不按磁盘历史自动续权。 */
    private volatile java.util.Set<String> approved = java.util.Set.of();
    /** 仅同步线程修改。首次启动后即使首个快照构建失败，也须先关闭监听再重装源目录。 */
    private boolean managerStarted;
    private volatile java.util.Map<MessageType, imsng.player_to_player.netproto.MessageHandler> environmentHandlers = java.util.Map.of();

    private volatile Thread worker;
    private volatile ControlClient upstream;

    private volatile boolean running;

    public ProxyEnvService(GlobalConfig config, P2PPaths paths) {
        this.config = config;
        this.paths = paths;
    }

    /**
     * 启动环境分发：把 ENV_* 处理器挂到中转控制服务器，并开始上游同步循环。
     * <b>必须在 {@code relay.start()} 之前调用</b>（setExtraHandlers 的生效前提）。
     *
     * @return 是否启用（未配置上级服务端地址时 false）
     */
    public boolean attachAndStart(RelayCore relay) {
        String parent = config.parentServerAddress == null ? "" : config.parentServerAddress.trim();
        if (parent.isEmpty()) {
            LOGGER.info("未配置 parentServerAddress，中转端只做打洞协助与中转，不分发环境文件");
            return false;
        }
        running = true;
        // 对外分发面始终读取不可变快照；首次上游同步完成前 current=null，
        // EnvSyncServerHandlers 会明确返回 env_not_ready。
        relay.setExtraHandlers((ControlServer control) -> {
            control.on(MessageType.ENV_PREFLIGHT, this::handlePreflight);
            for (MessageType type : List.of(MessageType.ENV_MANIFEST_REQUEST, MessageType.ENV_FILE_REQUEST, MessageType.MOD_LIST_REQUEST)) {
                control.on(type, (connection, request) -> {
                    var handler = environmentHandlers.get(type);
                    if (handler != null) handler.handle(connection, request);
                    else {
                        JsonObject error = new JsonObject(); error.addProperty("code", "env_not_ready");
                        error.addProperty("message", "中转端尚未取得上游实际世界路径及环境快照");
                        connection.send(request.reply(MessageType.ERROR, error, null));
                    }
                });
            }
        });

        // 一个同步线程串行拉取，完成后才开始计算下一轮的等待时间。整合包下载超过
        // 重同步周期时不能持续堆积等待同一把锁的线程。
        worker = ThreadPools.startBlocking("proxy-env-sync", () -> syncLoop(parent));
        return true;
    }

    /** 只同意在本地仓库中确实存在的中心快照。没有玩家身份，也不会碰游戏的中转登记表。 */
    private void handlePreflight(ControlConnection connection, ControlMessage request) {
        JsonObject reply = new JsonObject();
        reply.addProperty("version", Protocol.VERSION);
        String id = JsonUtil.getString(request.json(), "snapshotId", "");
        var manager = snapshots;
        boolean available = running && manager != null && connection.peerId() == null
                && JsonUtil.getInt(request.json(), "version", -1) == Protocol.VERSION
                && id.length() == 64 && approved.contains(id) && manager.find(id) != null;
        if (available) {
            connection.restrictToEnvironment();
            reply.addProperty("snapshotId", id);
        }
        reply.addProperty("accepted", available);
        connection.send(request.reply(MessageType.ENV_PREFLIGHT, reply, null));
    }

    private void syncLoop(String parent) {
        while (running) {
            boolean ok = syncFromParent(parent);
            if (!running) break;
            try {
                if (ok) TimeUnit.MINUTES.sleep(Math.max(1, config.proxyEnvResyncMinutes));
                else TimeUnit.SECONDS.sleep(RETRY_SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /** 上游每轮重新握手，先确保登录准入版可用，再缓存在线客户端预取的待发布版。 */
    private boolean syncFromParent(String parent) {
        var endpoint = ServiceAddress.parse(parent, config.controlPort);
        ControlClient cc = new ControlClient(endpoint.host(), endpoint.port());
        upstream = cc;
        try {
            if (!running) return false;
            ControlConnection conn = cc.connect();
            EnvironmentPreflightInfo admitted = describe(conn, false);
            if (!running) return false;
            var manager = snapshots;
            if (manager == null || !admitted.worldPath().equals(worldPath)) {
                approved = java.util.Set.of();
                environmentHandlers = java.util.Map.of();
                if (manager != null) manager.stop();
                manager = new EnvironmentSnapshotManager(paths.proxyEnvDir(), paths.environmentSnapshotsDir(),
                        EnvironmentPathPolicy.worldMetadataExclusions(admitted.worldPath()), config.envSnapshotRetentionMinutes);
                snapshots = manager;
                managerStarted = false;
                worldPath = admitted.worldPath();
                java.util.Map<MessageType, imsng.player_to_player.netproto.MessageHandler> handlers = new java.util.HashMap<>();
                var active = manager;
                EnvSyncServerHandlers.register(handlers::put, manager, config,
                        id -> running && snapshots == active && approved.contains(id));
                environmentHandlers = java.util.Map.copyOf(handlers);
            }
            // 两个版本共用一份内容寻址仓库。准入版一旦发布即可固定，后续预取无需
            // 再把源目录来回切换，旧组运行时长超过保留期也仍能服务新玩家。
            approved = java.util.Set.of(admitted.snapshotId());
            boolean installed = !manager.pinForAdmission(admitted.snapshotId());
            if (installed) {
                mirror(conn, manager, admitted);
                if (!manager.pinForAdmission(admitted.snapshotId()))
                    throw new IOException("未找到已同步的准入快照");
            }
            EnvironmentPreflightInfo latest = describe(conn, true);
            if (!admitted.sameServer(latest)) throw new IOException("同步期间上游世界已切换");
            // 周期校验仍复核磁盘内容，防止仅凭快照记录长期忽略损坏的源目录。
            if (!installed || !admitted.snapshotId().equals(latest.snapshotId())) mirror(conn, manager, latest);
            approved = java.util.Set.copyOf(List.of(admitted.snapshotId(), latest.snapshotId()));
            return true;
        } catch (Exception e) {
            approved = java.util.Set.of();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (running) LOGGER.warn("中转端环境同步失败（{} 秒后重试）: {}", RETRY_SECONDS, e.toString());
            return false;
        } finally {
            cc.close();
            upstream = null;
        }
    }

    private static EnvironmentPreflightInfo describe(ControlConnection conn, boolean latest) throws Exception {
        JsonObject hello = new JsonObject();
        hello.addProperty("version", Protocol.VERSION);
        if (latest) hello.addProperty("latestEnvironment", true);
        ControlMessage ack = conn.request(ControlMessage.of(MessageType.ENV_PREFLIGHT, hello))
                .get(Protocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        if (ack.type() != MessageType.ENV_PREFLIGHT || !JsonUtil.getBoolean(ack.json(), "accepted", false))
            throw new IOException("上级服务端拒绝环境预检");
        var info = EnvironmentPreflightInfo.fromJson(ack.json());
        if (!info.ready()) throw new IOException("上级服务端尚未发布环境");
        return info;
    }

    /** 必须等异步快照真正发布，才能发起下一次目录替换。首次启动前没有 WatchService，
     * 直接安装后再启动管理器，避免 start 和 endSourceUpdate 各建一次监听。 */
    private void mirror(ControlConnection conn, EnvironmentSnapshotManager manager,
                        EnvironmentPreflightInfo info) throws Exception {
        if (!running) throw new InterruptedException();
        boolean started = managerStarted;
        if (started) manager.beginSourceUpdate();
        boolean installed = false;
        try {
            String hash = new EnvSyncClient(conn, config, info.worldPath())
                    .syncTo(paths.proxyEnvDir(), null, info.snapshotId()).get();
            if (!hash.equals(info.snapshotId())) throw new IOException("上游全量环境哈希与快照不匹配");
            if (!running) throw new InterruptedException();
            installed = true;
        } finally {
            if (started) manager.endSourceUpdate(installed);
        }
        if (!started) {
            manager.start();
            managerStarted = true;
            if (!running) { manager.stop(); throw new InterruptedException(); }
        }
        var published = manager.publishedAfterUpdates().get(5, TimeUnit.MINUTES);
        if (published == null || !info.snapshotId().equals(published.snapshotId()))
            throw new IOException("中转端未能发布上游指定快照");
        LOGGER.info("中转端上游环境快照已就绪: {}", info.snapshotId());
    }

    /** 关闭时唤醒周期等待，终止本轮回源；不阻塞游戏停服线程等待网络。 */
    public void stop() {
        running = false;
        approved = java.util.Set.of();
        environmentHandlers = java.util.Map.of();
        Thread thread = worker;
        if (thread != null) thread.interrupt();
        ControlClient cc = upstream;
        if (cc != null && cc.connection() != null) cc.close();
        EnvironmentSnapshotManager manager = snapshots;
        if (manager != null) manager.stop();
    }
}
