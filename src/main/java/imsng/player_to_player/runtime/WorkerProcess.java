package imsng.player_to_player.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.*;
import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.metadata.*;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.p2p.ReliableChannel;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * 玩家游戏进程中的独立计算服务端管理器。控制连接和 P2P 会话只在父进程保留一份，
 * 子进程的世界读写/权限/合并/退出通过认证的回环 IPC 执行，绝不回落到未接管的世界。
 */
public final class WorkerProcess {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/worker");
    private static final Set<MessageType> PUSH_TYPES = Set.of(MessageType.CHUNK_OWNERSHIP_CHANGED,
            MessageType.COMMAND_RELAY, MessageType.CHAT_RELAY, MessageType.PERMISSION_RELAY,
            MessageType.PEARL_HANDOFF, MessageType.PEARL_LANDED, MessageType.FORCELOAD_QUERY,
            MessageType.METADATA_PATCH, MessageType.METADATA_SNAPSHOT, MessageType.METADATA_EVENT);
    private static volatile Session current;
    // 预热不具有世界权限，不能通过 current 暴露给命令、上传和退出处理器。
    private static WorkerWarmup parked;
    private static CompletableFuture<Void> cooling = CompletableFuture.completedFuture(null);
    private static volatile Consumer<ControlConnection> stopListener;
    private static volatile Consumer<ExitBundle> exitBundleListener;
    private static volatile java.util.function.BiConsumer<ControlConnection, String> metadataRestartListener;
    private static volatile JsonObject permissions;
    /** 把本次 HELLO 收到的服务端策略与控制连接一起发布。换服时不能混用前后两次协商结果。 */
    public record SessionOptions(boolean recover, boolean earlyCheckpoints, boolean durableTicks,
                                 boolean singleComputeGroup, boolean simulationLinks, boolean simulationNetworks) {
        public SessionOptions {
            simulationLinks = !singleComputeGroup && simulationLinks;
            simulationNetworks = simulationLinks && simulationNetworks;
        }

        public SessionOptions(boolean recover, boolean earlyCheckpoints, boolean durableTicks,
                              boolean singleComputeGroup, boolean simulationLinks) {
            this(recover, earlyCheckpoints, durableTicks, singleComputeGroup, simulationLinks, false);
        }

        public SessionOptions(boolean recover, boolean earlyCheckpoints, boolean durableTicks, boolean singleComputeGroup) {
            this(recover, earlyCheckpoints, durableTicks, singleComputeGroup, false);
        }

        private static final SessionOptions DEFAULT = new SessionOptions(false, false, false, false);

        public static SessionOptions negotiate(imsng.player_to_player.config.GlobalConfig local, JsonObject ack) {
            return new SessionOptions(
                    local.automaticPrimaryRecovery && JsonUtil.getBoolean(ack, "automaticPrimaryRecovery", false),
                    local.prestageMergeCheckpoints && JsonUtil.getBoolean(ack, "prestageMergeCheckpoints", false),
                    JsonUtil.getBoolean(ack, "durableTickCommits", false),
                    JsonUtil.getBoolean(ack, "singleComputeGroup", false),
                    JsonUtil.getInt(ack, "simulationLinks", 0) == Protocol.SIMULATION_LINKS_VERSION,
                    JsonUtil.getInt(ack, "simulationNetworks", 0) == Protocol.SIMULATION_NETWORKS_VERSION);
        }
    }

    private record Registration(ControlConnection remote, SessionOptions options) { }
    private static final Registration EMPTY = new Registration(null, SessionOptions.DEFAULT);
    private static volatile Registration registration = EMPTY;

    static SessionOptions optionsFor(ControlConnection remote) {
        var active = registration;
        return active.remote() == remote ? active.options() : SessionOptions.DEFAULT;
    }
    private static volatile StandbyMirror standby;
    private static volatile java.util.function.Function<Path, CompletableFuture<Void>> stoppedFlush =
            path -> CompletableFuture.completedFuture(null);
    private static volatile java.util.function.Function<Path, CompletableFuture<Void>> documentFlush =
            path -> CompletableFuture.failedFuture(new IOException("计算端尚未连接存档交接服务"));
    private static final Object MEMBER_LOCK = new Object();
    private static volatile Map<UUID, GameProfile> members = Map.of();
    private WorkerProcess() { }

    private static final class Session {
        final UUID id;
        final UUID group;
        final ControlConnection remote;
        // 退出专用通路不替换运行期 remote，避免恢复一个已经失去实时写权的模拟进程。
        volatile ControlConnection exitRemote;
        volatile String worldId;
        volatile MetadataLineage lineage;
        final ControlServer listener = new ControlServer("127.0.0.1", 0);
        final CompletableFuture<Integer> ready = new CompletableFuture<>();
        final CompletableFuture<Void> stopped = new CompletableFuture<>();
        final CompletableFuture<Void> exitPrepared = new CompletableFuture<>();
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        final CompletableFuture<Void> launchFinished = new CompletableFuture<>();
        final java.util.concurrent.atomic.AtomicBoolean disposing = new java.util.concurrent.atomic.AtomicBoolean();
        final Map<String, ReliableChannel> streams = new ConcurrentHashMap<>();
        final Map<String, Consumer<String>> progress = new ConcurrentHashMap<>();
        final ExecutorService streamExecutor = Executors.newFixedThreadPool(2, ThreadPools.namedFactory("worker-stream"));
        final WorkerRpc rpc;
        final WorkerEnvelope.UploadSequences uploads = new WorkerEnvelope.UploadSequences();
        final ReplicaCache.Usage replicaUsage = new ReplicaCache.Usage();
        final String token;
        final Path sessionFile, bundleFile;
        volatile Path workingDirectory;
        volatile Path saveDirectory;
        final Path worldFolder;
        volatile Process process;
        volatile WorkerRuntimeLease lease;
        volatile boolean retired, exiting, closing, cancelled, localExit;
        volatile UUID retiredMerge;
        final RetirementFence retirement = new RetirementFence();
        volatile int gamePort;
        volatile String expectedRuntimeHash;
        volatile String expectedManifestHash;
        volatile EnvironmentManifest installedManifest;
        volatile long metadataVersion = -1;
        volatile long metadataTerm;
        volatile Sample sample;
        volatile ExitManifest exitManifest;
        boolean bundleDelivered;
        Session(UUID group, ControlConnection remote, Path runtimeRoot, UUID id) {
            this.id = id;
            this.group = group; this.remote = remote;
            this.worldFolder = runtimeRoot.getParent();
            byte[] secret = new byte[32]; new SecureRandom().nextBytes(secret); token = HexFormat.of().formatHex(secret);
            sessionFile = runtimeRoot.resolve("session-" + id + ".json");
            bundleFile = runtimeRoot.resolve("exit-" + id + ".bin");
            rpc = new WorkerRpc(message -> handle(this, message), (connection, message) -> event(this, message));
        }
    }

    /** 必须在首次 ROLE_REQUEST 前注册，权限提前到达时也缓存并在子服就绪前重放。 */
    public static void registerForwarders(ControlClient client, ControlConnection remote) {
        registerForwarders(client, remote, false);
    }

    public static void registerForwarders(ControlClient client, ControlConnection remote, boolean recover) {
        registerForwarders(client, remote, recover, false);
    }

    public static void registerForwarders(ControlClient client, ControlConnection remote, boolean recover,
                                          boolean earlyCheckpoints) {
        registerForwarders(client, remote, recover, earlyCheckpoints, false);
    }

    public static void registerForwarders(ControlClient client, ControlConnection remote, boolean recover,
                                          boolean earlyCheckpoints, boolean durableTicks) {
        registerForwarders(client, remote, new SessionOptions(recover, earlyCheckpoints, durableTicks, false));
    }

    public static void registerForwarders(ControlClient client, ControlConnection remote, SessionOptions options) {
        synchronized (MEMBER_LOCK) {
            registration = new Registration(remote, options);
            if (standby != null) standby.close();
            standby = options.recover() ? createMirror(remote) : null;
            permissions = null;
            members = Map.of();
            PlayerDirectory.SESSION.reset();
            MEMBER_LOCK.notifyAll();
        }
        client.onDisconnect(connection -> {
            if (connection == remote) clearForwarders(remote);
            Session session = current;
            if (connection == remote && session != null && session.remote == remote && session.rpc.connection() != null)
                session.rpc.request("metadata_disconnect", null).exceptionally(error -> {
                    LOGGER.error("中心连接断开后的模拟暂停未获子进程确认", error); return null;
                });
        });
        for (MessageType type : PUSH_TYPES) client.on(type, (connection, message) -> {
            if (registration.remote() != remote) return;
            if (type == MessageType.PERMISSION_RELAY && !cachePermissions(remote, message.json())) return;
            if (type == MessageType.COMMAND_RELAY && message.json().has("feedbackTo")) {
                // 换组后旧子服可能已退出。单人回执只进当前控制会话的显示队列，
                // 不能与有号 RPC 或转发执行混用，尤其不能落入新主的命令执行入口。
                synchronized (MEMBER_LOCK) {
                    if (connection == remote && registration.remote() == remote && !message.hasRid()
                            && !message.json().has("execute") && !message.json().has("command"))
                        SessionMessages.SESSION.commandFeedback(message.json(), NodeContext.get().clientId());
                }
                return;
            }
            if (type == MessageType.CHAT_RELAY && JsonUtil.getBoolean(message.json(), "directChat", false)) {
                // 直达本玩家的公聊不能再转给子服。与控制会话切换共用锁，防旧世界迟到的消息串服。
                synchronized (MEMBER_LOCK) {
                    if (registration.remote() == remote && !message.json().has("privateTo")) {
                        SessionMessages.SESSION.chat(message.json());
                    }
                }
                return;
            }
            Session session = current;
            var ipc = session != null && session.remote == remote && !session.retired ? session.rpc.connection() : null;
            if (type == MessageType.COMMAND_RELAY && (ipc == null || !ipc.isOpen()
                    || session.closing || session.cancelled || session.stopped.isDone())) {
                // 中心可能刚公布分离/接替结果，而新主还在启动。只有确定没有下发给子进程时，
                // 才能告知中心“尚未执行”。一旦进入 IPC，即使回执丢失也不能据此重发传送。
                CommandRelayClient.replyWhileSwitching(connection, message);
                return;
            }
            if (ipc != null) {
                session.rpc.request(WorkerEnvelope.wrap("remote_push", message))
                        .exceptionally(error -> { LOGGER.error("子服控制消息执行失败: {}", type, error); return null; });
            }
        });
    }

    /** 只撤销对应控制会话。迟到的断开通知不能终止新连接预热中的进程或备用流。 */
    static void clearForwarders(ControlConnection remote) {
        if (remote == null) return;
        cancelPrewarm(remote);
        synchronized (MEMBER_LOCK) {
            if (registration.remote() != remote) return;
            registration = EMPTY;
            if (standby != null) standby.close();
            standby = null;
            permissions = null;
            members = Map.of();
            PlayerDirectory.SESSION.reset();
            MEMBER_LOCK.notifyAll();
        }
    }

    private static StandbyMirror createMirror(ControlConnection remote) {
        var context = NodeContext.get();
        var config = context.config();
        return new StandbyMirror(context.clientId(), config.standbyCacheMiB * 1024L * 1024L,
                config.standbyUploadKiBPerSecond * 1024L, peer -> new ReliableChannel(
                imsng.player_to_player.p2p.P2PSessions.connect(remote, peer), "standby"),
                peer -> {
                    // 两端都复查中心下发的本组名单。退组、撤销当前进程或换服会使在途流失效。
                    var permission = permissions;
                    UUID group = context.groupId();
                    if (remote != registration.remote() || !remote.isOpen() || group == null || permission == null
                            || !group.toString().equals(JsonUtil.getString(permission, "groupId", ""))
                            || !members.containsKey(peer)) return false;
                    if (group.equals(context.clientId())) {
                        return config.standbyUploadKiBPerSecond > 0 && isManagedWorld() && connection() == remote;
                    }
                    return group.equals(peer) && config.standbyCacheMiB > 0;
                }, optionsFor(remote).durableTicks() ? () -> shadowFor(remote) : null);
    }

    public static StandbyMirror standby(ControlConnection connection) {
        synchronized (MEMBER_LOCK) {
            return connection != null && registration.remote() == connection ? standby : null;
        }
    }

    private static boolean cachePermissions(ControlConnection expectedRemote, JsonObject json) {
        Map<UUID, GameProfile> next = new HashMap<>();
        if (json.has("members")) for (var value : json.getAsJsonArray("members")) {
            JsonObject member = value.getAsJsonObject();
            UUID playerId = UUID.fromString(member.get("uuid").getAsString());
            next.put(playerId, PlayerProfileWire.read(playerId, member.get("name").getAsString(), member.get("properties")));
        }
        synchronized (MEMBER_LOCK) {
            // 解析期间可能已经换服/断线，提交必须与注册及清理共用同一把锁再核对一次。
            // expectedRemote=null 仅供本机显式更新入口，不用于远端消息分发。
            if (expectedRemote != null && registration.remote() != expectedRemote) return false;
            permissions = json.deepCopy();
            members = Map.copyOf(next);
            PlayerDirectory.SESSION.update(json);
            MEMBER_LOCK.notifyAll();
            return true;
        }
    }
    public static void updatePermissions(JsonObject json) {
        cachePermissions(null, json);
        Session session = current;
        if (session != null && session.rpc.connection() != null)
            session.rpc.request(WorkerEnvelope.wrap("remote_push", ControlMessage.of(MessageType.PERMISSION_RELAY, json)));
    }
    public static void setStopListener(Runnable listener) { stopListener = connection -> listener.run(); }
    public static void setStopListener(Consumer<ControlConnection> listener) { stopListener = listener; }
    public static void setExitBundleListener(Consumer<ExitBundle> listener) { exitBundleListener = listener; }
    public static void setMetadataRestartListener(java.util.function.BiConsumer<ControlConnection, String> listener) {
        metadataRestartListener = listener;
    }
    public static void setStoppedFlush(java.util.function.Function<Path, CompletableFuture<Void>> flush) { stoppedFlush = flush; }
    public static void setDocumentFlush(java.util.function.Function<Path, CompletableFuture<Void>> flush) {
        documentFlush = java.util.Objects.requireNonNull(flush);
    }
    public static Path currentDirectory() { Session session = current; return session == null ? null : session.workingDirectory; }
    public static Path currentWorldFolder() { Session session = current; return session == null ? null : session.worldFolder; }
    public static Path currentSaveDirectory() { Session session = current; return session == null ? null : session.saveDirectory; }
    /** 安装路径会复用；只有进程代次才能隔离同一次登录里的多次升主。 */
    public static UUID currentRuntimeId() { Session session = current; return session == null ? null : session.id; }
    /** 上传必须以实际安装的动态文件为起点，沿用登录清单会令刚刷新的文件被当成新修改。 */
    public static EnvironmentManifest installedManifest() {
        Session session = current;
        return session == null ? null : session.installedManifest;
    }
    public static UUID retiredMerge() { Session session = current; return session == null ? null : session.retiredMerge; }
    public static ControlConnection uploadConnection() {
        Session session = current;
        if (session == null || session.localExit) return null;
        return session.exitRemote == null ? session.remote : session.exitRemote;
    }
    public static boolean isRunning() { return current != null; }

    /** current 在进程回收完毕前仍存在。只有这次控制连接已确认退休且本次停服失败才可走失败清场。 */
    public static boolean retirementFailed(ControlConnection connection, UUID transaction) {
        var session = current;
        return session != null && session.remote == connection && session.retired
                && session.retirement.failed(transaction);
    }

    /** 只供改写本机玩家文件或存档元数据前等待。副端接入远程游戏无需访问本地旧世界。 */
    public static synchronized CompletableFuture<Void> directoryReady() {
        if (current != null)
            return CompletableFuture.failedFuture(new IOException("运行中的本地世界不能改写"));
        return cooling.copy();
    }

    /** 仅发布当前仍在服务的子进程近况，不将上一轮任期的测量带入下一次晋升。 */
    public record Sample(int tickMicros, int pendingChunks, boolean frozen, long receivedNanos, List<ChunkKey> writes) { }

    public static Sample sample() {
        Session session = current;
        Sample stats = session == null ? null : session.sample;
        return stats == null || session.retired || session.closing
                || System.nanoTime() - stats.receivedNanos() > TimeUnit.SECONDS.toNanos(10) ? null : stats;
    }

    public static synchronized boolean hasPrewarm(ControlConnection connection) {
        if (parked == null || parked.remote != connection || !parked.launched.isDone()) return false;
        Process process = parked.process;
        return process != null && process.isAlive();
    }

    static synchronized ShadowPipe shadowFor(ControlConnection remote) {
        return parked != null && parked.remote == remote && parked.launched.isDone() ? parked.shadow : null;
    }

    public static synchronized void prewarm(Path folder, Path environment, String worldPath,
                                            Path savesRoot, String saveName, ControlConnection remote,
                                            Map<String, String> properties, EnvironmentManifest manifest,
                                            String runtimeHash) {
        if (current != null || parked != null || !remote.isOpen() || runtimeHash.isBlank()) return;
        var key = new WorkerWarmup.Key(folder, environment, worldPath, savesRoot, saveName,
                NodeContext.get().clientId(), runtimeHash, manifest.globalHash(), properties);
        parked = new WorkerWarmup(key, remote);
        var options = optionsFor(remote);
        long replicaBytes = options.durableTicks() && options.recover()
                ? NodeContext.get().config().standbyCacheMiB * 1024L * 1024L : 0;
        parked.begin(manifest, cooling, replicaBytes);
    }

    private static synchronized void cancelPrewarm(ControlConnection remote) {
        if (parked == null || (remote != null && parked.remote != remote)) return;
        // 取消预热不可替换上一代仍在回收的 JVM 屏障，尤其不能吞掉一次清理失败。
        cooling = CompletableFuture.allOf(cooling, parked.cancel());
        parked = null;
    }
    public static boolean isStarting() {
        Session session = current;
        return session != null && session.gamePort <= 0 && !session.closing;
    }
    public static boolean isManagedWorld() {
        Session session = current;
        return session != null && session.gamePort > 0 && !session.retired && !session.closing;
    }
    public static UUID activeGroupId() { Session session = current; return session == null ? null : session.group; }
    public static ControlConnection connection() { Session session = current; return session == null ? null : session.remote; }
    public static int currentPort() { Session session = current; return session == null || session.retired ? 0 : session.gamePort; }

    /** 后台调用，只有真实 SERVER_STARTED + 权限重放成功之后才返回实际接待端口。 */
    public static int start(Path worldFolder, Path environment, String worldPath, Path savesRoot,
                            String saveName, String identity, UUID group, ControlConnection remote,
                            Map<String, String> properties, EnvironmentManifest primaryManifest,
                            String runtimeHash) throws Exception {
        return start(worldFolder, environment, worldPath, savesRoot, saveName, identity, null, group, remote,
                properties, primaryManifest, runtimeHash, phase -> { });
    }

    /** 启动阶段进度交给宿主显示；公共运行层不引用任何客户端界面类。 */
    public static int start(Path worldFolder, Path environment, String worldPath, Path savesRoot,
                            String saveName, String identity, MetadataLineage prepared, UUID group, ControlConnection remote,
                            Map<String, String> properties, EnvironmentManifest primaryManifest,
                            String runtimeHash, Consumer<String> progress) throws Exception {
        Path runtimeRoot = worldFolder.resolve("runtime");
        Session session;
        WorkerWarmup candidate;
        CompletableFuture<Void> previous;
        synchronized (WorkerProcess.class) {
            if (current != null) throw new IllegalStateException("旧计算进程尚未结束，拒绝并发打开同一世界");
            if (!remote.isOpen() || (parked != null && parked.remote != remote))
                throw new IOException("启动请求来自已失效的控制会话");
            if (parked != null && (!Objects.equals(group, NodeContext.get().clientId())
                    || primaryManifest == null || !parked.key.equals(new WorkerWarmup.Key(worldFolder,
                    environment, worldPath, savesRoot, saveName, group, runtimeHash,
                    primaryManifest.globalHash(), properties)))) cancelPrewarm(null);
            candidate = parked;
            parked = null;
            previous = cooling;
            session = new Session(group, remote, runtimeRoot, candidate == null ? UUID.randomUUID() : candidate.id);
            session.saveDirectory = savesRoot.resolve(saveName).toAbsolutePath().normalize();
            current = session;
        }
        var startup = new imsng.player_to_player.util.WorkflowTrace("worker_start", session.id.toString());
        try {
            previous.join();
            if (candidate != null) {
                candidate.launched.join();
                // 不持有新的游戏会话锁等待副本写入。候选只能读到最后一个完整交付的版本。
                candidate.shadow.close();
                if (candidate.process != null && candidate.process.isAlive()) {
                    // 进程和目录锁成对转交。即使玩家此刻取消，也统一由本次会话清理。
                    session.process = candidate.process;
                    session.lease = candidate.lease;
                    session.workingDirectory = candidate.working;
                } else candidate.release();
            }
            requireStarting(session);
            if (session.lease == null) session.lease = WorkerRuntimeLease.acquire(runtimeRoot);
            session.rpc.register(session.listener);
            session.listener.on(MessageType.HELLO, (connection, message) -> {
                boolean valid = connection.remoteAddress() instanceof InetSocketAddress inet
                        && inet.getAddress().isLoopbackAddress()
                        && session.id.toString().equals(JsonUtil.getString(message.json(), "runtimeId", ""))
                        && MessageDigest.isEqual(session.token.getBytes(StandardCharsets.US_ASCII),
                        JsonUtil.getString(message.json(), "token", "").getBytes(StandardCharsets.US_ASCII));
                synchronized (session) {
                    valid &= session.rpc.connection() == null && current == session && !session.closing
                            && !session.cancelled && remote.isOpen();
                    if (valid) { connection.setPeerId(session.id); session.rpc.attach(connection); }
                }
                JsonObject ack = new JsonObject(); ack.addProperty("accepted", valid);
                connection.send(message.reply(MessageType.HELLO_ACK, ack, null));
                if (!valid) connection.close();
            });
            session.listener.onDisconnect(connection -> {
                if (session.rpc.connection() != connection) return;
                if (!session.closing && !session.cancelled)
                    LOGGER.warn("[P2P-DIAG] event=worker_ipc_lost runtime={} group={} exiting={} retired={}",
                            session.id, session.group, session.exiting, session.retired);
                session.rpc.disconnected();
                IOException failure = new IOException("独立计算进程连接中断");
                session.ready.completeExceptionally(failure);
                if (!recoverExitBundle(session)) session.stopped.completeExceptionally(failure);
                if (!session.closing && !session.exiting && !session.retired) {
                    Consumer<ControlConnection> callback = stopListener;
                    if (callback != null) ThreadPools.io().execute(() -> callback.accept(session.remote));
                }
            });
            session.listener.start();
            requireStarting(session);
            startupPhase(startup, progress, "worker_metadata_begin");
            Map<String, String> localProperties = new HashMap<>(properties);
            // 安装之后、真正打开世界之前再获取一次，避免环境预检/角色选举期间的元数据变化
            // 被旧启动参数覆盖。若已安装玩家，禁止跨世界或跨恢复代次启动。Time 取最新快照。
            MetadataSnapshot metadata = MetadataClient.requestSnapshot(remote, identity).get(20, TimeUnit.SECONDS);
            session.worldId = metadata.worldId();
            session.lineage = metadata.lineage();
            startup.mark("snapshot_received");
            MetadataFiles.prepareSave(environment.resolve(worldPath), session.saveDirectory, metadata,
                    System.currentTimeMillis(), prepared);
            startup.mark("save_metadata_prepared");
            // 正式登录或接管传入的世界代次已复核。此时持有跨进程目录锁，且预热子服尚未
            // 打开世界，才能把此次中心发布的模组数据更新到真实存档，避免副端准备时抢写。
            imsng.player_to_player.env.WorkerData refreshed = null;
            if (prepared != null) {
                refreshed = new imsng.player_to_player.env.EnvSyncClient(remote, NodeContext.get().config(), worldPath)
                        .syncWorkerData(environment, session.saveDirectory, worldPath, primaryManifest,
                                runtimeRoot.resolve("dynamic-data"), () ->
                                current == session && !session.cancelled && !session.closing && remote.isOpen());
            }
            EnvironmentManifest effective = refreshed == null ? primaryManifest : refreshed.manifest();
            applyMetadataProperties(localProperties, metadata);
            // JVM 冷启动期间临时探测的端口可能被其他连接占用。由系统在原版实际
            // bind 时分配并保留端口，通过已认证的本机 IPC 报回真实监听地址。
            localProperties.put("p2p.local-port", "0");
            startupPhase(startup, progress, "worker_install_begin");
            Path working = session.workingDirectory;
            if (working != null) {
                try {
                    // 已预热的模组可能在入口前读取过自建目录，切勿直接在运行中的 JVM 下替换这些字节。
                    if (refreshed != null && refreshed.changed()) throw new IOException("动态文件更新，需要重新启动");
                    // 预热时还没有最新的游戏模式与难度。子服放行前以中心快照重写启动属性。
                    RuntimeInstallation.writeSettings(working, localProperties);
                    WorkerStartupConfigs.restoreFormatting(environment, working, effective);
                    WorkerEnvironmentProof.verifyInstalled(working, session.saveDirectory, worldPath, effective);
                    if (!session.process.isAlive()) throw new IOException("预热进程已退出");
                } catch (IOException invalid) {
                    // 其他模组在初始化时可能提前改写配置。拒绝放行旧副本，等进程退出后，
                    // 持有同一目录锁重新安装；冷启动依然需要完成全量校验。
                    LOGGER.warn("[P2P-DIAG] event=worker_prewarm_fallback runtime={} cause={}",
                            session.id, invalid.getClass().getSimpleName());
                    session.process.destroyForcibly().onExit().join();
                    session.lease.clearExited(session.process);
                    session.process = null;
                    session.workingDirectory = working = null;
                    requireStarting(session);
                }
            }
            if (working == null) {
                working = RuntimeInstallation.install(environment, session.lease.installation(), worldPath,
                        localProperties, runtimeHash, primaryManifest, refreshed);
            }
            requireStarting(session);
            session.workingDirectory = working;
            startupPhase(startup, progress, "worker_verify_begin");
            if (session.process == null)
                WorkerEnvironmentProof.verifyInstalled(working, session.saveDirectory, worldPath, effective);
            if (runtimeHash == null || runtimeHash.isBlank()) throw new IOException("缺少环境运行版本");
            session.expectedRuntimeHash = runtimeHash;
            session.installedManifest = effective;
            session.expectedManifestHash = effective.globalHash();
            JsonObject spec = new JsonObject();
            spec.addProperty("ipcPort", session.listener.boundPort()); spec.addProperty("token", session.token);
            spec.addProperty("runtimeId", session.id.toString()); spec.addProperty("clientId", NodeContext.get().clientId().toString());
            spec.addProperty("playerName", NodeContext.get().playerName()); spec.addProperty("groupId", group.toString());
            spec.addProperty("worldIdentity", identity); spec.addProperty("claimRetrySeconds", NodeContext.get().config().chunkClaimRetrySeconds);
            spec.addProperty("commandRoutingSupported", true);
            var options = optionsFor(remote);
            spec.addProperty("automaticPrimaryRecovery", options.recover());
            spec.addProperty("prestageMergeCheckpoints", options.earlyCheckpoints());
            spec.addProperty("durableTickCommits", options.durableTicks());
            spec.addProperty("singleComputeGroup", options.singleComputeGroup());
            spec.addProperty("simulationLinks", options.simulationLinks());
            spec.addProperty("simulationNetworks", options.simulationNetworks());
            spec.addProperty("runtimeHash", runtimeHash);
            if (refreshed != null && refreshed.documentSession() != null)
                spec.addProperty("worldDocuments", refreshed.documentSession().toString());
            spec.addProperty("manifestHash", effective.globalHash());
            spec.add("primaryManifest", effective.toJson());
            spec.addProperty("metadataSnapshot", Base64.getEncoder().encodeToString(
                    MetadataWire.encode(MetadataWire.snapshotToTag(metadata))));
            JsonUtil.writeFileAtomic(session.sessionFile, spec);
            // ProcessBuilder 不经过 shell；环境中任何脚本/JVM 参数均不能借此执行。
            synchronized (session) {
                // 与dispose标记互斥：安装IO结束期间玩家可能已退出，不能在监听器被清理后
                // 又创建一个失去管理的JVM，也不能把取消前的READY当成新会话的启动完成。
                requireStarting(session);
                if (session.process == null) {
                    session.process = WorkerWarmup.spawn(working, savesRoot, saveName, session.sessionFile, false);
                    session.lease.register(session.process);
                } else {
                    var signal = session.process.getOutputStream();
                    signal.write(WorkerWarmup.ACTIVATE);
                    signal.flush();
                    LOGGER.info("[P2P-DIAG] event=worker_prewarm_hit runtime={} pid={}",
                            session.id, session.process.pid());
                }
            }
            // 工作者的控制台追加写入独立文件。这里把父进程的启动计时和子 JVM 的 PID 连起来，
            // 即使 Fabric 初始化前就失败，也能定位到本次启动及其退出码。
            LOGGER.info("[P2P-DIAG] event=worker_spawn runtime={} group={} pid={} term={} version={} log=runtime/worker-console.log",
                    session.id, group, session.process.pid(), metadata.term(), metadata.version());
            session.process.onExit().thenAccept(process -> {
                LOGGER.info("[P2P-DIAG] event=worker_exit runtime={} group={} pid={} exit_code={} closing={} cancelled={} exiting={} retired={}",
                        session.id, group, process.pid(), process.exitValue(), session.closing, session.cancelled, session.exiting, session.retired);
                IOException error = new IOException("计算进程退出，exitCode=" + process.exitValue());
                session.ready.completeExceptionally(error);
                if (!session.stopped.isDone() && !recoverExitBundle(session)) session.stopped.completeExceptionally(error);
            });
            startupPhase(startup, progress, "worker_jvm_started");
            int port = session.ready.get(180, TimeUnit.SECONDS);
            requireStarting(session);
            if (port <= 0 || port > 65535) throw new IOException("计算进程报告了无效的游戏端口");
            // 冷启动和较早唤醒的候选都可能在加载 Mixin 时改写说明。只在开始监测回传前处理一次。
            WorkerStartupConfigs.restoreFormatting(environment, working, effective);
            startupPhase(startup, progress, "worker_server_ready");
            JsonObject cached = permissions;
            if (cached != null) session.rpc.request(WorkerEnvelope.wrap("remote_push",
                    ControlMessage.of(MessageType.PERMISSION_RELAY, cached))).get(20, TimeUnit.SECONDS);
            // READY仅证明服务端已启动；还需通过运行时RPC补齐启动期间的变化并取得中心ACK。
            synchronizeMetadata().get(30, TimeUnit.SECONDS);
            synchronized (session) { requireStarting(session); session.gamePort = port; }
            startup.mark("metadata_acknowledged");
            // 回收上一代文件不参与上线屏障。使用独立线程，防止关停时 IO 线程池在等待其队尾任务。
            try {
                session.lease.markReady(working, runtimeHash,
                        task -> ThreadPools.startBlocking("worker-cache-reclaim", task));
            } catch (IOException cacheFailure) {
                // 缓存只用于下次加速；标记失败按冷启动回退，不能拒绝已安全就绪的世界。
                LOGGER.warn("本机 Loader 缓存未获复用标记，下次启动将重新生成", cacheFailure);
            }
            startupPhase(startup, progress, "worker_ready");
            UUID player = NodeContext.get().clientId();
            ThreadPools.startBlocking("worker-reclaim", () -> WorkerExitBundleStore.retryCommitted(
                    runtimeRoot, player, session.bundleFile, remote,
                    () -> current == session && !session.closing && !session.exiting));
            startup.finish("ready");
            LOGGER.info("[P2P-DIAG] event=worker_ready runtime={} group={} term={} version={} elapsed_ms={}",
                    session.id, group, session.metadataTerm, session.metadataVersion, startup.elapsedMillis());
            return port;
        } catch (Exception error) {
            startup.finish(session.cancelled ? "cancelled" : "failed");
            if (!session.cancelled) LOGGER.warn("[P2P-DIAG] event=worker_start_failed runtime={} group={} cause={} elapsed_ms={}",
                    session.id, group, error.getClass().getSimpleName(), startup.elapsedMillis());
            session.launchFinished.complete(null);
            closeFailed(session);
            throw error;
        } finally { session.launchFinished.complete(null); }
    }

    private static void startupPhase(imsng.player_to_player.util.WorkflowTrace trace,
                                     Consumer<String> progress, String phase) {
        trace.mark(phase);
        // 界面只是观察者；显示回调异常不得跳过或破坏实际安装、校验与就绪屏障。
        try { progress.accept(phase); }
        catch (RuntimeException error) { LOGGER.debug("计算服务端启动进度显示失败: {}", phase, error); }
    }

    /** 与 level.dat 重叠的原版启动参数始终取自本次快照，其余运行参数继续用环境预检值。 */
    static void applyMetadataProperties(Map<String, String> properties, MetadataSnapshot snapshot) {
        var data = snapshot.data();
        if (data.contains("Difficulty", net.minecraft.nbt.Tag.TAG_ANY_NUMERIC)) {
            properties.put("difficulty", switch (data.getByte("Difficulty")) {
                case 0 -> "peaceful"; case 1 -> "easy"; case 3 -> "hard"; default -> "normal";
            });
        }
        if (data.contains("GameType", net.minecraft.nbt.Tag.TAG_ANY_NUMERIC)) {
            properties.put("gamemode", switch (data.getInt("GameType")) {
                case 1 -> "creative"; case 2 -> "adventure"; case 3 -> "spectator"; default -> "survival";
            });
        }
        if (data.contains("hardcore")) properties.put("hardcore", Boolean.toString(data.getBoolean("hardcore")));
    }

    /** 运行中的接管屏障：只发送RPC，不触碰世界目录中的任何文件。 */
    public static CompletableFuture<ControlMessage> synchronizeMetadata() {
        Session session = requireSession();
        return session.rpc.request("metadata_sync", null).orTimeout(30, TimeUnit.SECONDS).thenApply(reply -> {
            if (current != session || session.closing) throw new CompletionException(new IOException("元数据确认所属计算进程已过期"));
            session.metadataVersion = reply.json().get("version").getAsLong();
            session.metadataTerm = reply.json().get("term").getAsLong();
            return reply;
        });
    }
    public static long metadataVersion() { Session session = current; return session == null ? -1 : session.metadataVersion; }
    public static long metadataTerm() { Session session = current; return session == null ? 0 : session.metadataTerm; }

    private static CompletionStage<ControlMessage> handle(Session session, ControlMessage message) {
        String op = JsonUtil.getString(message.json(), "op", "");
        try {
            if (current != session || session.closing) throw new IOException("计算进程代次已过期");
            if (session.localExit && (op.equals("remote_request") || op.equals("remote_send") || op.equals("exit_metadata")))
                throw new IOException("本地隔离退出期间禁止写入中心");
            switch (op) {
                case "flush_world_documents" -> {
                    // 父进程选取此会话自己的目录和回传器；子服不能传入任意路径或换一条控制连接。
                    if (session.localExit || session.retired || session.workingDirectory == null || !session.remote.isOpen())
                        throw new IOException("计算服已经失去世界文档写入权");
                    return documentFlush.apply(session.workingDirectory).thenApply(done -> WorkerRpc.ok());
                }
                case "remote_request" -> {
                    ControlMessage nested = session.uploads.forCenter(message);
                    if (nested.type() == MessageType.SIMULATION_LINKS && (session.retired || session.closing
                            || current != session || !optionsFor(session.remote).simulationLinks()))
                        throw new IOException("旧计算实例或未协商的连接不能报告计算依赖");
                    if (session.retired && (nested.type() == MessageType.PLAYER_DATA_UPLOAD
                            || nested.type() == MessageType.TICK_COMMIT))
                        throw new IOException("已交接的子进程不能继续上传玩家");
                    StandbyMirror mirror = standby(session.remote);
                    // 已预热的子服会自行提议摘要，父进程只在子服没有副本时补充本地缓存。
                    var offered = mirror == null || nested.json().has("cachedSha256")
                            ? null : mirror.cache().offer(nested);
                    var result = ShadowPipe.request(mirror == null ? null : mirror.localShadow(),
                            nested, session.replicaUsage, session.remote::request);
                    // 区块时间可能需要解压和重新编码，只占用本地有界 IO 池，不阻塞中心连接的 Netty 线程。
                    if (offered != null) result = result.thenApplyAsync(
                            reply -> session.replicaUsage.restore(offered, reply), ThreadPools.io());
                    return result.thenApply(effective -> {
                        // 只旁路已确认的压缩区块，队列丢弃、撤销或不可用不改变权威应答。
                        boolean refresh = mirror != null && current == session && !session.retired
                                && !session.closing && mirror.confirmed(nested, effective);
                        var envelope = WorkerEnvelope.wrap("remote_reply", effective);
                        if (refresh) envelope.json().getAsJsonObject("message").addProperty("forceBaseline", true);
                        if (mirror != null && mirror.sending()) envelope.json().addProperty("standby", true);
                        return envelope;
                    });
                }
                case "exit_metadata" -> {
                    ControlMessage nested = WorkerEnvelope.unwrap(message);
                    ControlConnection remote = session.exitRemote;
                    ExitManifest manifest = session.exitManifest;
                    if (!session.exiting || session.retired || manifest == null || remote == null || !remote.isOpen()
                            || !manifest.shutdownId().toString().equals(JsonUtil.getString(message.json(), "shutdownId", ""))
                            || !(nested.type() == MessageType.METADATA_SNAPSHOT_REQUEST
                                || (nested.type() == MessageType.METADATA_CHANGE
                                    && "fields".equals(JsonUtil.getString(nested.json(), "action", "")))))
                        throw new IOException("拒绝退出核对之外的重连请求");
                    return remote.request(nested).thenApply(reply -> WorkerEnvelope.wrap("remote_reply", reply));
                }
                case "remote_send" -> session.remote.send(WorkerEnvelope.unwrap(message));
                case "exit_bundle" -> {
                    return CompletableFuture.supplyAsync(() -> {
                        try { deliverExitBundle(session); return WorkerRpc.ok(); }
                        catch (IOException error) { throw new CompletionException(error); }
                    }, ThreadPools.io());
                }
                case "stream_read", "stream_write", "stream_abort" -> {
                    String id = message.json().get("streamId").getAsString();
                    ReliableChannel channel = session.streams.get(id);
                    if (channel == null) throw new IOException("预同步通道已移交或取消");
                    if (op.equals("stream_abort")) { channel.abort(); return CompletableFuture.completedFuture(WorkerRpc.ok()); }
                    return CompletableFuture.supplyAsync(() -> {
                        try {
                            if (op.equals("stream_write")) {
                                if (message.binary().length > 65536) throw new IOException("IPC流写入超限");
                                channel.outputStream().write(message.binary()); channel.outputStream().flush(); return WorkerRpc.ok();
                            }
                            int length = message.json().get("length").getAsInt();
                            if (length <= 0 || length > 65536) throw new IOException("IPC流读取超限");
                            // 子进程只请求当前帧的确定长度。在独立流执行器中组装，避免每片 UDP
                            // 都产生一次 IPC 往返，绝不扩大到下一帧或下一个游戏协议阶段。
                            byte[] bytes = new byte[length];
                            new java.io.DataInputStream(channel.inputStream()).readFully(bytes);
                            return ControlMessage.of(MessageType.WORKER_EVENT, new JsonObject(), bytes);
                        } catch (IOException error) { throw new CompletionException(error); }
                    }, session.streamExecutor);
                }
                default -> throw new IOException("未知父进程操作: " + op);
            }
            return CompletableFuture.completedFuture(WorkerRpc.ok());
        } catch (Throwable error) { return CompletableFuture.failedFuture(error); }
    }

    private static void event(Session session, ControlMessage message) {
        if (current != session) return;
        switch (JsonUtil.getString(message.json(), "op", "")) {
            case "ready" -> {
                if (!session.id.toString().equals(JsonUtil.getString(message.json(), "runtimeId", ""))
                        || !session.expectedRuntimeHash.equals(JsonUtil.getString(message.json(), "runtimeHash", ""))
                        || !session.expectedManifestHash.equals(JsonUtil.getString(message.json(), "manifestHash", "")))
                    session.ready.completeExceptionally(new IOException("计算进程启动证明与冻结环境版本不一致"));
                else session.ready.complete(message.json().get("port").getAsInt());
            }
            case "server_stopped" -> session.stopped.complete(null);
            case "load" -> session.sample = new Sample(JsonUtil.getInt(message.json(), "tickMicros", -1),
                    JsonUtil.getInt(message.json(), "pendingChunks", 0),
                    JsonUtil.getBoolean(message.json(), "frozen", false), System.nanoTime(),
                    imsng.player_to_player.compute.RuntimeLoad.readWrites(message.json()));
            case "metadata_restart_required" -> {
                var callback = metadataRestartListener;
                if (callback != null && !session.retired && !session.closing)
                    callback.accept(session.remote, JsonUtil.getString(message.json(), "fields", "启动设置"));
            }
            case "stopped" -> {
                Consumer<ControlConnection> callback = stopListener;
                if (!session.exiting && !session.retired && !session.closing && callback != null)
                    ThreadPools.io().execute(() -> callback.accept(session.remote));
            }
            case "merge_trigger" -> {
                if (!session.exiting && !session.closing && !session.retired) {
                    MergeTriggers.trigger(UUID.fromString(message.json().get("blockingGroup").getAsString()),
                            MergeContact.fromRequest(message.json()));
                }
            }
            case "presync_progress" -> {
                if (message.json().has("metadataVersion")) {
                    session.metadataVersion = message.json().get("metadataVersion").getAsLong();
                    session.metadataTerm = message.json().get("metadataTerm").getAsLong();
                }
                Consumer<String> progress = session.progress.get(message.json().get("streamId").getAsString());
                if (progress != null) progress.accept(message.json().get("phase").getAsString());
            }
            default -> LOGGER.warn("未知计算进程事件: {}", JsonUtil.getString(message.json(), "op", ""));
        }
    }

    public static CompletableFuture<ExitManifest> beginExitDrain(UUID shutdown) {
        Session session = requireSession(); session.exiting = true;
        JsonObject json = new JsonObject(); json.addProperty("shutdownId", shutdown.toString());
        return session.rpc.request("exit_begin", json).thenApply(reply -> {
            ExitManifest manifest = ExitManifest.fromJson(reply.json()); session.exitManifest = manifest; return manifest;
        });
    }
    public static void adoptExitManifest(ExitManifest manifest) {
        Session session = requireSession();
        session.rpc.request("exit_adopt", manifest.toJson()).orTimeout(15, TimeUnit.SECONDS).join();
        session.exitManifest = manifest;
    }
    /** 仅由退出后台线程在新 HELLO 成功后调用。先于 EXIT_BEGIN 和最终包重放核对身份，
     * 避免把另一个同种子世界、同一世界的回档或更旧的中心误认为本轮退出目标。 */
    public static void verifyExitConnection(ControlConnection remote, UUID playerId) throws Exception {
        Session session = requireSession();
        if (!session.exiting || session.retired || session.exitManifest == null
                || !session.group.equals(playerId) || !session.exitManifest.clientId().equals(playerId))
            throw new IOException("退出重连身份与计算实例不符");
        var latest = MetadataClient.requestSnapshot(remote, session.worldId).get(20, TimeUnit.SECONDS);
        if (current != session || session.closing || !remote.isOpen()
                || !session.lineage.equals(latest.lineage()) || latest.version() < session.metadataVersion
                || latest.term() < session.metadataTerm)
            throw new IOException("退出重连的存档身份、版本或连接已失效");
        session.exitRemote = remote;
        LOGGER.info("退出专用通路已核验: shutdownId={} term={} version={}",
                session.exitManifest.shutdownId(), latest.term(), latest.version());
    }
    /**
     * 离线退出只允许当前实例调用。隔离后禁止上传实时数据或停服环境变更，
     * 不触发任何服务端授权；保存使用与正常退出相同的原子文件写入和清单核验。
     */
    public static CompletableFuture<Void> stopForLocalExit(UUID shutdown) {
        Session session = requireSession();
        if (!session.exiting || session.retired)
            return CompletableFuture.failedFuture(new IOException("计算实例不能转入本地退出"));
        session.localExit = true;
        if (session.stopped.isDone()) {
            // 原版崩溃也会触发 SERVER_STOPPED。detach 时尚无清单就没有后台发布者，
            // 此时返回成功会让图形端再等满一分钟，仍拿不到本地包。已有本次清单时则
            // 必须保留对异步发布的等待，停服事件本身不能替代最终包的身份和内容核验。
            var manifest = session.exitManifest;
            if (!session.stopped.isCompletedExceptionally()
                    && (manifest == null || !manifest.shutdownId().equals(shutdown)))
                return CompletableFuture.failedFuture(new IOException("计算服已停止，缺少本次退出清单，无法确认本地退出包"));
            return session.stopped;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("shutdownId", shutdown.toString());
        return session.rpc.request("exit_local", payload).thenCompose(reply -> {
            ExitManifest manifest = ExitManifest.fromJson(reply.json());
            if (current != session || !manifest.shutdownId().equals(shutdown)
                    || !manifest.groupId().equals(session.group) || !manifest.clientId().equals(session.group))
                return CompletableFuture.failedFuture(new IOException("本地退出清单不属于当前进程"));
            session.exitManifest = manifest;
            return session.rpc.request("exit_local_stop", payload).thenCompose(ignored -> session.stopped);
        });
    }

    /** 绑定本次退出所属的进程、文件和清单。迟到的旧进程通知不能结束新会话的存档等待。 */
    public static CompletableFuture<ExitBundle> awaitExitBundle(UUID shutdown, CompletableFuture<ExitBundle> announced) {
        Session session = requireSession();
        ExitManifest expected = session.exitManifest;
        if (!session.exiting || expected == null || !expected.shutdownId().equals(shutdown)
                || session.process == null || !session.group.equals(expected.groupId()))
            return CompletableFuture.failedFuture(new IOException("缺少当前计算实例的退出清单"));
        return WorkerExitBundleStore.publication(session.bundleFile, expected, announced, session.process.onExit());
    }

    public static CompletableFuture<Void> stopForExit() {
        Session session = requireSession();
        JsonObject request = new JsonObject();
        if (session.exitRemote != null) request.addProperty("shutdownId", session.exitManifest.shutdownId().toString());
        return session.rpc.request(request.has("shutdownId") ? "exit_stop" : "stop", request)
                .thenCompose(reply -> session.stopped)
                .thenCompose(ignored -> flushStopped(session));
    }

    /** 仅在中心耐久接收本次完整提交后调用，拒绝跨会话回收其他退出包。 */
    public static void discardCommittedExit(ExitManifest committed) {
        Session session = current;
        if (session == null || !session.exiting || !committed.equals(session.exitManifest)) return;
        WorkerExitBundleStore.discardCommitted(session.bundleFile, committed);
    }
    public static void freeze(boolean frozen) {
        Session session = current;
        if (session == null) return;
        JsonObject json = new JsonObject(); json.addProperty("frozen", frozen);
        session.rpc.request("freeze", json).exceptionally(error -> { LOGGER.error("计算世界冻结操作失败", error); return null; });
    }
    /** 提交回调可异步等待此 ACK；收到之前绝不让出旧世界、也不宣布退休成功。 */
    public static CompletableFuture<Void> retireAfterTransfer(ControlConnection remote, UUID group, UUID transaction) {
        Session session = requireSession();
        if (session.remote != remote || !session.group.equals(group) || session.closing || session.exiting)
            throw new IllegalStateException("旧计算进程已切换，拒绝退休");
        JsonObject json = new JsonObject(); json.addProperty("groupId", group.toString());
        return session.rpc.request("retire", json).thenAccept(reply -> {
            session.retirement.confirm(transaction);
            session.retired = true;
        });
    }
    /** 仅由启动后台线程调用。续票与等待分开，避免占用工作服、网络或渲染线程。 */
    public static void awaitJoinChunk(ControlConnection conn, ChunkKey key) throws Exception {
        Session session = requireSession();
        JsonObject json = new JsonObject();
        json.addProperty("chunk", key.asString());
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (current != session || session.remote != conn || session.closing || session.exiting || session.retired)
                throw new IllegalStateException("登录等待期间计算实例已切换");
            ControlMessage reply = session.rpc.request("join_chunk", json).get(10, TimeUnit.SECONDS);
            // 检查期间可能收到退役、退出或跨世界切换，旧答复不能放行另一场登录。
            if (current != session || session.closing || session.exiting || session.retired)
                throw new IllegalStateException("登录区块就绪前计算实例已失效");
            if (JsonUtil.getBoolean(reply.json(), "ready", false)) return;
            Thread.sleep(250);
        }
        throw new TimeoutException("等待登录区块授权或加载超时: " + key.asString());
    }

    /** 只信任本次运行的子服。复查期间进程被替换或退役，旧答复不能继续触发冻结。 */
    public static CompletableFuture<JsonArray> mergeContacts(ControlConnection conn, UUID group) {
        return mergeContacts(conn, group, null);
    }

    public static CompletableFuture<JsonArray> mergeContacts(ControlConnection conn, UUID group, JsonObject networkCheck) {
        Session session = current;
        if (session == null || session.remote != conn || session.exiting || session.closing || session.retired)
            return CompletableFuture.failedFuture(new IllegalStateException("原计算进程已失效"));
        JsonObject json = new JsonObject();
        json.addProperty("groupId", group.toString());
        if (networkCheck != null && optionsFor(conn).simulationNetworks()) json.add("networkCheck", networkCheck.deepCopy());
        return session.rpc.request("merge_contacts", json).orTimeout(5, TimeUnit.SECONDS).thenApply(reply -> {
            if (current != session || session.exiting || session.closing || session.retired)
                throw new IllegalStateException("复核区块需求时计算进程已切换");
            return reply.json().getAsJsonArray("contacts");
        });
    }

    public static void wakeBlockedClaims(UUID group) {
        Session session = current; if (session == null) return;
        JsonObject json = new JsonObject(); json.addProperty("groupId", group.toString()); session.rpc.request("wake", json);
    }
    public static void cancelSplit(UUID split) {
        Session session = current; if (session == null) return;
        JsonObject json = new JsonObject(); json.addProperty("splitId", split.toString()); session.rpc.request("split_cancel", json);
    }
    /** 在合并准备线程查询，旧进程和旧会话的应答都不能放行新主。 */
    public static boolean prepareTransfer(ControlConnection conn) throws Exception {
        Session session = requireSession();
        if (session.remote != conn) return false;
        var reply = session.rpc.request("presync_check", null).get(5, TimeUnit.SECONDS);
        return current == session && session.remote == conn && !session.closing && !session.exiting
                && !session.retired && JsonUtil.getBoolean(reply.json(), "ready", false);
    }

    /** 所有终结消息都携带原事务号，迟到的 ABORT 不得清空下一笔预同步。 */
    public static void cancelPresync(UUID id, boolean aborted) {
        Session session = current;
        if (session == null) return;
        JsonObject json = new JsonObject();
        json.addProperty("streamId", id.toString());
        json.addProperty("aborted", aborted);
        session.rpc.request("presync_cancel", json);
    }

    public static CompletableFuture<Void> commitPresync(UUID id, JsonArray inheritedChunks,
                                                        JsonArray inheritedClaims, String tailDigest) {
        JsonObject json = new JsonObject();
        json.addProperty("streamId", id.toString());
        json.add("inheritedChunks", Objects.requireNonNull(inheritedChunks, "缺少中心服继承区块清单"));
        json.add("inheritedClaims", Objects.requireNonNull(inheritedClaims, "缺少中心服继承占用清单"));
        json.addProperty("tailDigest", tailDigest);
        return requireSession().rpc.request("presync_commit", json).thenApply(ignored -> null);
    }

    public static PresyncSender.Proof runPresync(ReliableChannel channel, String id, boolean sending,
                                  boolean boundarySync, JsonArray sourceMembers, Consumer<String> progress) throws Exception {
        Session session = requireSession();
        if (session.streams.putIfAbsent(id, channel) != null) throw new IllegalStateException("重复预同步通道");
        session.progress.put(id, progress);
        try {
            JsonObject json = new JsonObject(); json.addProperty("streamId", id);
            json.add("sourceMembers", sourceMembers);
            json.addProperty("boundarySync", boundarySync);
            synchronizeMetadata().get();
            if (!channel.isOpen() || session != current) throw new IOException("预同步通道或计算实例已失效");
            ControlMessage confirmed = session.rpc.request(sending ? "presync_send" : "presync_receive", json).get();
            session.metadataVersion = confirmed.json().get("metadataVersion").getAsLong();
            session.metadataTerm = confirmed.json().get("metadataTerm").getAsLong();
            return new PresyncSender.Proof(confirmed.json().get("tailDigest").getAsString(),
                    confirmed.json().get("checkpointChunks").getAsInt());
        } finally { session.streams.remove(id); session.progress.remove(id); }
    }

    /** 在首个MC字节前，以已认证P2P peer UUID绑定该TCP连接；禁止名字猜测回退。 */
    public static void authorizeGameSocket(Socket socket, UUID playerId) throws IOException {
        Session session = requireSession();
        if (!socket.getInetAddress().isLoopbackAddress() || socket.getPort() != session.gamePort)
            throw new IOException("游戏连接目标不属于当前计算进程");
        GameProfile profile;
        // ROLE_ASSIGN/MERGE_COMMIT先于下一server tick的权限名单推送。房主本人也必须
        // 等待本组资料；否则新主可能带着空profile先登录，后来补到的皮肤再也进不了登录包。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        synchronized (MEMBER_LOCK) {
            while (true) {
                if (current != session || session.retired || session.closing)
                    throw new IOException("等待授权期间计算进程已切换");
                JsonObject cached = permissions;
                boolean sameGroup = cached != null && session.group.toString().equals(JsonUtil.getString(cached, "groupId", ""));
                profile = sameGroup ? members.get(playerId) : null;
                if (profile != null) break;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new IOException("等待服务端组成员授权超时: " + playerId);
                try { TimeUnit.NANOSECONDS.timedWait(MEMBER_LOCK, remaining); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException("等待玩家授权被中断", error); }
            }
        }
        JsonObject json = new JsonObject(); json.addProperty("port", socket.getLocalPort());
        json.addProperty("playerId", playerId.toString()); json.addProperty("playerName", profile.getName());
        // 纹理值和签名来自中心服原版登录资料，与端口授权一起传递，不能仅传 UUID/name。
        json.add("properties", PlayerProfileWire.properties(profile));
        // 冷启动首次授权还会由子服向中心核对权威玩家数据，必须覆盖远端请求的完整超时。
        try { session.rpc.request("authorize_socket", json).get(25, TimeUnit.SECONDS); }
        catch (Exception error) { throw new IOException("游戏连接身份登记失败", error); }
    }

    /** 只记进程内累计数。登录和释放两行按同一 runtime 查看，不可相加。 */
    private static void logReplicaUsage(Session session, String phase) {
        var reused = session.replicaUsage.snapshot();
        if (reused.replies() > 0) {
            LOGGER.info("[P2P-DIAG] event=standby_reuse runtime={} phase={} replies={} hits={} clock_hits={} payload_bytes={}",
                    session.id, phase, reused.replies(), reused.hits(), reused.clockHits(), reused.bytes());
        }
    }

    /** 房主也通过父进程桥接，确保和副客户端使用完全相同的权威UUID登录路径。 */
    public static int openLocalPlayerBridge() throws IOException {
        Session session = requireSession();
        logReplicaUsage(session, "login");
        ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        listener.setSoTimeout(60000);
        ThreadPools.startBlocking("worker-local-login", () -> {
            try (listener) {
                Socket game = listener.accept();
                Socket server = new Socket();
                try {
                    server.connect(new InetSocketAddress("127.0.0.1", session.gamePort), 10000);
                    authorizeGameSocket(server, NodeContext.get().clientId());
                    pumpSockets(game, server);
                } catch (Exception error) { game.close(); server.close(); throw error; }
            } catch (Exception error) { LOGGER.error("本地主玩家登录桥失败", error); }
        });
        return listener.getLocalPort();
    }
    private static void pumpSockets(Socket game, Socket server) throws IOException {
        game.setTcpNoDelay(true); server.setTcpNoDelay(true);
        Runnable close = () -> { try { game.close(); } catch (IOException ignored) { } try { server.close(); } catch (IOException ignored) { } };
        ThreadPools.startBlocking("worker-game-up", () -> pump(game, server, close));
        ThreadPools.startBlocking("worker-game-down", () -> pump(server, game, close));
    }
    private static void pump(Socket from, Socket to, Runnable close) {
        try { from.getInputStream().transferTo(to.getOutputStream()); } catch (IOException ignored) { } finally { close.run(); }
    }

    /** 合并退休后停止旧进程；已收到COMMIT，关闭旧子服不能触发世界会话拆除。 */
    public static void stopRetired(ControlConnection remote, UUID merge,
                                   java.util.function.Supplier<CompletableFuture<Void>> disconnect) throws Exception {
        Session session = requireSession();
        if (!session.retired || session.remote != remote || session.closing)
            throw new IllegalStateException("旧计算进程尚未退休或已失效");
        // 在渲染线程清空世界前保留 current，即使本地连接先被原版关闭，DISCONNECT 也不拆控制会话。
        session.retirement.stop(merge, disconnect, () ->
                session.rpc.request("stop", null).thenCompose(ignored -> session.stopped)).get();
        if (current != session || session.closing) throw new IllegalStateException("退休等待期间会话已结束");
        session.retiredMerge = java.util.Objects.requireNonNull(merge);
        long start = System.nanoTime();
        flushStopped(session).get();
        LOGGER.info("[P2P-DIAG] event=retired_environment_done elapsed_ms={}", (System.nanoTime() - start) / 1_000_000);
        dispose(session, merge);
    }
    public static void closeSession() {
        cancelPrewarm(null);
        Session session = current;
        if (session == null) return;
        boolean starting;
        synchronized (session) {
            starting = session.gamePort <= 0;
            if (starting) {
                session.cancelled = true;
                session.ready.completeExceptionally(new CancellationException("玩家已离开，计算进程启动取消"));
            }
        }
        ThreadPools.startBlocking("worker-session-close", () -> {
            try {
                if (starting) {
                    synchronized (session) { if (session.process != null && session.process.isAlive()) session.process.destroy(); }
                    return;
                }
                if (!session.stopped.isDone() && session.rpc.connection() != null) {
                    if (!session.localExit) session.rpc.request("stop", null).get(30, TimeUnit.SECONDS);
                    session.stopped.get(60, TimeUnit.SECONDS);
                }
                if (!session.localExit && session.workingDirectory != null) flushStopped(session).get();
            } catch (Exception error) { LOGGER.warn("计算进程停止异常，保存日志供恢复", error); }
            finally { dispose(session); }
        });
    }
    private static void dispose(Session session) { dispose(session, null); }

    private static void dispose(Session session, UUID retiredMerge) {
        if (!session.disposing.compareAndSet(false, true)) { session.closed.join(); return; }
        synchronized (session) { session.closing = true; }
        try {
            // 安装可能仍在复制环境。即便尚无子JVM，也必须等本代安装任务退出，才允许
            // 新会话复用运行目录；否则旧安装的rename会覆盖新实例刚安装的文件。
            session.launchFinished.join();
            if (session.rpc.connection() != null) {
                try { session.rpc.request("dispose", null).get(5, TimeUnit.SECONDS); }
                catch (Exception error) { LOGGER.debug("子服释放确认未到达，将等待进程实际退出", error); }
            }
            session.listener.stop();
            session.rpc.disconnected();
            session.streamExecutor.shutdownNow();
            if (retiredMerge != null && retiredMerge.equals(session.retiredMerge)) {
                // 此处已经过中心 COMMIT、组员排空、原版 SERVER_STOPPED、旧画面清空、
                // 环境尾部和 IPC 关闭。渲染端可以接入远程主机，目录锁仍随实际旧进程存活。
                synchronized (WorkerProcess.class) {
                    if (current != session) throw new IllegalStateException("旧计算实例已经被替换");
                    cooling = session.retirement.directoryFence(retiredMerge, cooling, session.closed);
                    current = null;
                }
                try {
                    ThreadPools.startBlocking("retired-reclaim", () -> releaseProcess(session));
                    return;
                } catch (RuntimeException rejected) {
                    LOGGER.warn("无法创建退休清理线程，改在本次交接线程等候旧进程退出", rejected);
                }
            }
            releaseProcess(session);
        } catch (Throwable failure) {
            session.closed.completeExceptionally(failure);
            LOGGER.error("计算进程停止失败，保留运行目录占用", failure);
        }
    }

    private static void releaseProcess(Session session) {
        long start = System.nanoTime();
        try {
            Process process = session.process;
            if (process != null && process.isAlive()) {
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    LOGGER.warn("[P2P-DIAG] event=worker_stop_timeout runtime={} pid={} action=destroy", session.id, process.pid());
                    process.destroy();
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        LOGGER.warn("[P2P-DIAG] event=worker_stop_timeout runtime={} pid={} action=force", session.id, process.pid());
                        process.destroyForcibly();
                        if (!process.waitFor(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("旧计算进程无法退出，保留实例占用防止并发写世界");
                    }
                }
            }
            // 只有操作系统确认旧JVM退出后才能允许下次安装/启动，Windows JAR锁和世界锁
            // 都属于进程生命周期，SERVER_STOPPED 或 RPC 断开本身不足以证明资源已释放。
            try { Files.deleteIfExists(session.sessionFile); } catch (IOException error) { LOGGER.warn("移除子进程会话文件失败", error); }
            // 删除进程标记或释放目录锁失败也属于清理失败。不能通知下一次安装已经安全。
            if (session.lease != null) session.lease.close();
            if (session.retiredMerge != null)
                LOGGER.info("[P2P-DIAG] event=retired_cleanup_done elapsed_ms={}", (System.nanoTime() - start) / 1_000_000);
            logReplicaUsage(session, "closed");
            synchronized (WorkerProcess.class) { if (current == session) current = null; }
            session.closed.complete(null);
        } catch (Throwable failure) {
            session.closed.completeExceptionally(failure);
            LOGGER.error("计算进程清理失败，禁止复用尚未释放的运行目录", failure);
        }
    }
    private static CompletableFuture<Void> flushStopped(Session session) {
        try {
            return stoppedFlush.apply(session.workingDirectory).orTimeout(100, TimeUnit.SECONDS)
                    .exceptionally(error -> {
                        // 环境配置冲突/断网不允许覆盖服务端，也不把已经耐久的世界退出永久卡住；
                        // 完整运行目录保留，下次会话/人工解决可重试这些修改。
                        LOGGER.warn("停服环境变更未上传，已保留本地运行目录: {}", session.workingDirectory, error);
                        return null;
                    });
        } catch (RuntimeException error) {
            LOGGER.warn("停服环境变更检查失败，保留本地运行目录", error);
            return CompletableFuture.completedFuture(null);
        }
    }
    private static void deliverExitBundle(Session session) throws IOException {
        ExitBundle bundle = WorkerExitBundleStore.read(session.bundleFile);
        ExitManifest expected = session.exitManifest;
        if (expected == null || !expected.equals(bundle.manifest()))
            throw new IOException("子进程最终尾部与已确认的退出清单不一致");
        synchronized (session) {
            if (session.bundleDelivered) return;
            Consumer<ExitBundle> callback = exitBundleListener;
            if (callback == null) throw new IOException("退出协调器未订阅计算进程尾部");
            callback.accept(bundle);
            session.bundleDelivered = true;
            LOGGER.info("[P2P-DIAG] event=worker_bundle_delivered runtime={} group={} tx={} owned={} players={}",
                    session.id, session.group, expected.shutdownId(), expected.chunks().size(), expected.playerIds().size());
        }
    }
    private static boolean recoverExitBundle(Session session) {
        if (!session.exiting || session.exitManifest == null || !Files.isRegularFile(session.bundleFile)) return false;
        // 文件只会在SERVER_STOPPED之后原子发布。回环事件丢失时可以恢复交付，
        // 但必须先完整解析和核对清单，不能仅凭文件名存在宣布停服/数据成功。
        ThreadPools.io().execute(() -> {
            try { deliverExitBundle(session); session.stopped.complete(null); }
            catch (Exception error) { session.stopped.completeExceptionally(error); LOGGER.error("退出尾部恢复失败", error); }
        });
        return true;
    }
    private static void closeFailed(Session session) {
        if (session.process != null && session.process.isAlive()) session.process.destroy();
        dispose(session);
    }
    private static Session requireSession() {
        Session session = current;
        if (session == null || session.closing) throw new IllegalStateException("没有可用的独立计算进程"); return session;
    }
    private static void requireStarting(Session session) throws IOException {
        if (current != session || session.cancelled || session.closing || !session.remote.isOpen())
            throw new IOException("计算进程启动所属世界会话已取消");
    }
}
