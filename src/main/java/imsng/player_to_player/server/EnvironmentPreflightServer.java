package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.env.EnvironmentPreflightInfo;
import imsng.player_to_player.env.EnvironmentRuntimeIdentity;
import imsng.player_to_player.env.EnvironmentSnapshot;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.config.GlobalConfig;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerLoginConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerLoginNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntSupplier;

/**
 * 登录配置/注册表同步之前发布环境描述。客户端需下载时主动关闭该 MC 登录，
 * 文件下载另走只读控制连接，因此数 GB 环境也不占用原版 600 tick 登录等待窗口。
 */
public final class EnvironmentPreflightServer {
    public static final ResourceLocation CHANNEL = new ResourceLocation("player_to_player", "environment_preflight");
    private static final Set<String> GAME_SETTINGS = imsng.player_to_player.runtime.RuntimeInstallation.WORLD_SETTINGS;
    private static volatile EnvironmentPreflightServer published;
    private static boolean registered;
    private final EnvironmentSnapshotManager snapshots;
    private final String worldName;
    private final String worldPath;
    private final Map<String, String> worldProperties;
    private final IntSupplier controlPort;
    /** 同一主机的同名世界也必须区分；登录查询与控制握手绑定同一个服务实例。 */
    private final String serverInstanceId = java.util.UUID.randomUUID().toString();
    private final GroupTable groups;
    private final GlobalConfig config;
    /** 仅在组表锁内操作，和 ROLE_REQUEST 选择版本、发布首个组共用一个事务。 */
    private EnvironmentPreflightInfo admitted;
    // 必须随准入快照固定。否则在线时发布下一版模组会让同一次分离同时看到两套规则。
    record SimulationPolicy(boolean single, boolean requiresNetworks) {
        private static final SimulationPolicy SINGLE = new SimulationPolicy(true, false);
        private static final SimulationPolicy DEFAULT = new SimulationPolicy(false, false);
    }

    private volatile SimulationPolicy pinnedPolicy = SimulationPolicy.DEFAULT;
    private volatile EnvironmentSnapshot cachedSnapshot;
    private volatile String cachedRuntimeHash = "";

    private EnvironmentPreflightServer(EnvironmentSnapshotManager snapshots, String worldName,
                                       String worldPath, Map<String, String> properties, IntSupplier controlPort,
                                       GroupTable groups, GlobalConfig config) {
        this.groups = groups;
        this.config = config;
        this.snapshots = snapshots;
        this.worldName = worldName;
        this.worldPath = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath);
        this.worldProperties = Map.copyOf(properties);
        this.controlPort = controlPort;
    }

    /** 只读取明确列出的游戏规则；端口、rcon、在线认证和管理凭据永不分发。 */
    public static Map<String, String> readGameSettings(Path serverRoot) {
        Properties source = new Properties();
        Path path = serverRoot.resolve("server.properties");
        if (Files.isRegularFile(path)) {
            try (Reader reader = Files.newBufferedReader(path)) { source.load(reader); }
            catch (IOException e) { throw new IllegalStateException("读取服务端游戏设置失败", e); }
        }
        Map<String, String> result = new TreeMap<>();
        for (String key : GAME_SETTINGS) {
            if (source.containsKey(key)) result.put(key, source.getProperty(key));
        }
        // 此入口只在已成功启动的专用服务端调用，中心已经完成 EULA 检查。
        result.put("eula", "true");
        return Map.copyOf(result);
    }

    public static synchronized void registerLogin() {
        if (registered) return;
        registered = true;
        ServerLoginNetworking.registerGlobalReceiver(CHANNEL, (server, handler, understood, buf, synchronizer, sender) -> {
            if (!understood) {
                handler.disconnect(Component.literal("此服务器需要支持环境预检的 Player to Player 模组。"));
                return;
            }
            boolean ready = buf.readBoolean();
            String runtimeHash = buf.readUtf(64);
            EnvironmentPreflightInfo info = currentInfo();
            if (!ready || info == null || !info.ready() || !info.runtimeHash().equals(runtimeHash)) {
                handler.disconnect(Component.literal("环境尚未准备完成，请等待同步后重新连接。"));
            }
        });
        ServerLoginConnectionEvents.QUERY_START.register((handler, server, sender, synchronizer) -> {
            EnvironmentPreflightInfo info = currentInfo();
            if (info == null) return;
            var buffer = PacketByteBufs.create();
            buffer.writeUtf(info.toJson().toString(), 32767);
            sender.sendPacket(CHANNEL, buffer);
        });
    }

    /** 注册独立只读握手；没有 clientId，更不会进入 ONLINE、玩家表或断线组清理。 */
    public static void install(HandlerRegistry handlers, EnvironmentSnapshotManager snapshots,
                               String worldName, String worldPath, Map<String, String> properties,
                               IntSupplier controlPort, GroupTable groups, GlobalConfig config) {
        EnvironmentPreflightServer service = new EnvironmentPreflightServer(
                snapshots, worldName, worldPath, properties, controlPort, groups, config);
        published = service;
        handlers.on(MessageType.ENV_PREFLIGHT, (connection, request) -> {
            if (connection.peerId() != null) {
                connection.send(request.reply(MessageType.ERROR, error("不能复用玩家会话进行预检"), null));
                return;
            }
            if (JsonUtil.getInt(request.json(), "version", -1) != Protocol.VERSION) {
                connection.send(request.reply(MessageType.ERROR, error("服务端与客户端协议版本不匹配"), null));
                return;
            }
            connection.restrictToEnvironment();
            // 中转同时缓存可加入版本和候选版本。标记只允许读取最新环境，不能授予新版本入组权。
            EnvironmentPreflightInfo info = JsonUtil.getBoolean(request.json(), "latestEnvironment", false)
                    ? service.latest() : service.forLogin();
            connection.send(request.reply(MessageType.ENV_PREFLIGHT, info.toJson(), null));
        });
    }

    /** HELLO、选主与中心分离复核读取同一决定。显式单组始终优先，不改写服主配置。 */
    static boolean singleComputeGroup(GlobalConfig config) {
        return simulationPolicy(config).single();
    }

    /** 设备能力和单组决策须来自同一份不可变快照，不能让在线组看到刚发布的候选规则。 */
    static SimulationPolicy simulationPolicy(GlobalConfig config) {
        if (config.singleComputeGroup) return SimulationPolicy.SINGLE;
        var current = published;
        return current != null && current.config == config ? current.pinnedPolicy : SimulationPolicy.DEFAULT;
    }

    public static EnvironmentPreflightInfo currentInfo() {
        EnvironmentPreflightServer service = published;
        return service == null || service.controlPort.getAsInt() < 1 ? null : service.forLogin();
    }

    /** 在线通知与预取始终看最新发布版本，不能被当前组持有的登录版本挡住。 */
    public static EnvironmentPreflightInfo latestInfo() {
        EnvironmentPreflightServer service = published;
        return service == null || service.controlPort.getAsInt() < 1 ? null : service.latest();
    }

    /**
     * 登录查询、只读下载和角色指派始终给出同一可加入版本。首组指派在组表写锁内重读本方法，
     * 因此发布新快照、首组并发登录、合并/分离中途的组表变动均不能令跨版本组共存。
     * 最后一组离开后，下一次查询即可选用最新快照。整个服只需额外保护一份静态清单。
     */
    private EnvironmentPreflightInfo forLogin() {
        return groups.withMutationLock(() -> {
            if (admitted != null && groups.hasGroups()) return admitted;
            // 旧组刚退出时，停服回传可能已经落盘但尚未生成快照。不能再把旧版本固定一轮。
            // 登录查询运行在网络线程，这里仅报告准备中，不能阻塞等待磁盘构建。
            if (snapshots.hasPendingUploads()) {
                return new EnvironmentPreflightInfo(controlPort.getAsInt(), PortSyncServer.publishedRelayPort(),
                        worldName, worldPath, "", "", worldProperties, serverInstanceId)
                        .withEnvironmentRelay(config.relayServerAddress, config.relayPort);
            }
            EnvironmentPreflightInfo candidate = latest();
            if (candidate.ready() && (admitted == null || !admitted.snapshotId().equals(candidate.snapshotId()))) {
                if (!snapshots.pinForAdmission(candidate.snapshotId()))
                    throw new IllegalStateException("登录环境快照已失效");
                EnvironmentSnapshot selected = snapshots.find(candidate.snapshotId());
                if (selected == null) throw new IllegalStateException("无法核验准入版本的计算角色");
                String cause = selected.simulationRestriction(config.automaticCompatibility, config.sharedWorldDocuments);
                boolean networks = selected.manifest().files()
                        .containsKey(imsng.player_to_player.env.pack.SimulationNetworks.FILE);
                pinnedPolicy = cause.isEmpty() ? new SimulationPolicy(false, networks) : SimulationPolicy.SINGLE;
                org.slf4j.LoggerFactory.getLogger("player_to_player/compatibility").info(
                        "[P2P-DIAG] event=simulation_policy runtime={} automatic={} single={} reason={}",
                        candidate.runtimeHash().substring(0, 12), config.automaticCompatibility,
                        config.singleComputeGroup || pinnedPolicy.single(),
                        config.singleComputeGroup ? "configured" : pinnedPolicy.single() ? cause : "distributed");
                admitted = candidate;
            }
            return candidate;
        });
    }

    private synchronized EnvironmentPreflightInfo latest() {
        EnvironmentSnapshot snapshot = snapshots.current();
        if (snapshot != cachedSnapshot) {
            cachedRuntimeHash = snapshot == null ? "" : snapshot.runtimeHash(worldPath, worldProperties);
            cachedSnapshot = snapshot;
        }
        return new EnvironmentPreflightInfo(controlPort.getAsInt(), PortSyncServer.publishedRelayPort(),
                worldName, worldPath, snapshot == null ? "" : snapshot.snapshotId(), cachedRuntimeHash,
                worldProperties, serverInstanceId).withEnvironmentRelay(config.relayServerAddress, config.relayPort);
    }

    public static void clear() {
        EnvironmentPreflightServer service = published;
        published = null;
        if (service != null) service.snapshots.pinForAdmission(null);
    }
    private static JsonObject error(String reason) {
        JsonObject json = new JsonObject();
        json.addProperty("message", reason);
        return json;
    }
}
