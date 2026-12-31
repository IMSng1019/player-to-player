package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import imsng.player_to_player.config.*;
import imsng.player_to_player.core.*;
import imsng.player_to_player.group.*;
import imsng.player_to_player.env.pack.SimulationNetworks;
import imsng.player_to_player.metadata.*;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.mixin.ServerConnectionListenerAccess;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.api.EnvType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * 独立 Fabric 服务端的公共入口。物理 SERVER 环境在 P2P 拓扑中仍是 CLIENT，
 * 必须在常规 P2PBootstrap 启动中心服务前分流；不发远端 HELLO、不创建第二个中心服务。
 */
public final class WorkerBootstrap {
    private static volatile boolean worker;
    private static volatile boolean simulationLinks;
    private static volatile boolean simulationNetworks;
    public static boolean simulationNetworksEnabled() { return simulationNetworks; }
    public static boolean simulationLinksEnabled() { return simulationLinks; }
    private static volatile TickFrame.Mirror shadow;
    private static final ReplicaCache.Usage SHADOW_USE = new ReplicaCache.Usage();
    private static WorkerRpc rpc;
    private static ControlClient client;
    private static final Map<MessageType, MessageHandler> FORWARDED = new ConcurrentHashMap<>();
    private static final WorkerIdentityTable IDENTITIES = new WorkerIdentityTable();
    private static final WorkerPlayerRestore RESTORE = new WorkerPlayerRestore();
    private static volatile PresyncReceiver receiver;
    private static volatile WorkerStream presyncStream;
    private static volatile String presyncId;
    private static volatile boolean stopping;
    private static volatile boolean retired;
    private static CompletableFuture<ControlMessage> stopFuture;
    private static volatile boolean remoteConnected = true;
    private static volatile long lastStandby;

    /** 父进程只随正常 IPC 应答附带复制通道状态，不为后台采样单独发网络包。 */
    public static boolean hasStandby() {
        long last = lastStandby;
        return last != 0 && System.nanoTime() - last < TimeUnit.SECONDS.toNanos(8);
    }
    private static volatile UUID adoptedExit;
    private static UUID documentSession;
    private static Path bundlePath;
    private static final CountDownLatch RELEASE = new CountDownLatch(1);
    private WorkerBootstrap() { }
    public static boolean isWorker() { return worker; }
    public static WorkerIdentityTable identities() { return IDENTITIES; }

    /** 返回 true 说明公共入口已由计算子进程完整接管，调用方必须直接 return。 */
    public static boolean initializeIfWorker() {
        String raw = System.getProperty("p2p.worker.session", "");
        if (raw.isBlank()) return false;
        if (FabricLoader.getInstance().getEnvironmentType() != EnvType.SERVER)
            throw new IllegalStateException("计算子进程必须使用Fabric服务端环境");
        imsng.player_to_player.env.FabricRuntimeMods.logStartup("worker");
        try {
            Path session = Path.of(raw).toAbsolutePath().normalize();
            // 预热子进程到达模组入口后停在父进程的匿名管道上。尚无 IPC 令牌、组号、
            // 世界访问权。允许在内存中应用已确认候选数据，父进程异常退出仍拒绝启动。
            if (Boolean.getBoolean("p2p.worker.prewarm")) {
                var logger = org.slf4j.LoggerFactory.getLogger("player_to_player/worker");
                logger.info("[P2P-DIAG] event=worker_parked");
                shadow = ShadowPipe.park(System.in);
                logger.info("[P2P-DIAG] event=worker_unparked");
            }
            JsonObject spec = JsonUtil.parseObject(Files.readString(session, StandardCharsets.UTF_8));
            worker = true;
            bundlePath = session.resolveSibling("exit-" + spec.get("runtimeId").getAsString() + ".bin");
            NodeContext context = NodeContext.get();
            P2PPaths paths = new P2PPaths(FabricLoader.getInstance().getGameDir());
            paths.ensureBaseDirs();
            context.setPaths(paths);
            context.setConfig(GlobalConfig.loadOrCreate(paths.globalConfig(), NodeMode.CLIENT));
            // 只对该计算进程生效。预热目录里旧的本机配置不能覆盖中心本次协商结果。
            context.config().automaticPrimaryRecovery = JsonUtil.getBoolean(spec, "automaticPrimaryRecovery", false);
            context.config().prestageMergeCheckpoints = JsonUtil.getBoolean(spec, "prestageMergeCheckpoints", false);
            context.config().durableTickCommits = JsonUtil.getBoolean(spec, "durableTickCommits", false);
            context.config().singleComputeGroup = JsonUtil.getBoolean(spec, "singleComputeGroup", false);
            simulationLinks = !context.config().singleComputeGroup && JsonUtil.getBoolean(spec, "simulationLinks", false);
            simulationNetworks = simulationLinks && JsonUtil.getBoolean(spec, "simulationNetworks", false);
            if (!context.config().durableTickCommits || !context.config().automaticPrimaryRecovery) shadow = null;
            if (shadow != null) {
                org.slf4j.LoggerFactory.getLogger("player_to_player/worker").info(
                        "[P2P-DIAG] event=shadow_activated source={} sequence={} chunks={} bytes={}",
                        shadow.owner(), shadow.sequence(), shadow.size(), shadow.bytes());
                // 只在晋升初期使用候选，后续载入统一由当前会话接管，避免旧副本长期占用堆。
                ThreadPools.scheduler().schedule(() -> shadow = null, 120, TimeUnit.SECONDS);
            }
            context.setMode(NodeMode.CLIENT);
            context.setClientId(UUID.fromString(spec.get("clientId").getAsString()));
            context.setGroupId(UUID.fromString(spec.get("groupId").getAsString()));
            // 计算 JVM 可能由重启助手重新创建，实际资源与渲染端或启动器不同。
            // 只记录计量数值，禁止输出带 IPC 密钥的 spec、命令行或环境变量。
            Runtime process = Runtime.getRuntime();
            org.slf4j.LoggerFactory.getLogger("player_to_player/worker").info(
                    "[P2P-DIAG] event=worker_init runtime={} group={} primary={} processors={} max_heap_mib={}",
                    spec.get("runtimeId").getAsString(), context.groupId(), context.clientId(),
                    process.availableProcessors(), process.maxMemory() >> 20);
            context.setPlayerName(spec.get("playerName").getAsString());
            context.setClientRole(ClientRole.PRIMARY);
            documentSession = spec.has("worldDocuments") ? UUID.fromString(spec.get("worldDocuments").getAsString()) : null;
            MetadataClient.initialize(MetadataWire.snapshotFromTag(MetadataWire.decode(
                    Base64.getDecoder().decode(spec.get("metadataSnapshot").getAsString()))));
            rpc = new WorkerRpc(WorkerBootstrap::handle, (connection, message) -> { });
            MetadataClient.setRestartListener(fields -> {
                JsonObject reason = new JsonObject();
                reason.addProperty("fields", String.join(", ", fields));
                rpc.emit("metadata_restart_required", reason, null);
            });
            client = new ControlClient("127.0.0.1", spec.get("ipcPort").getAsInt());
            rpc.register(client);
            client.onDisconnect(connection -> {
                rpc.disconnected();
                MetadataClient.disconnected();
                // 父进程死亡时先冻结唯一写者，不允许失联后继续生成/演算；再走原版保存停止。
                GroupRuntime.setTickFrozen(true);
                MinecraftServer server = GroupRuntime.server();
                remoteConnected = false;
                if (server == null || retired || stopping) {
                    if (server != null) server.halt(false);
                    RELEASE.countDown();
                    return;
                }
                // 突然失去父进程后无法再收到任何 release ACK。先把旧卸载快照收进本地清单，
                // 再运行原版存盘。独立 JVM 的生命周期线程等待原子落盘，不能抢先退出。
                stopping = true;
                GroupRuntime.beginLocalExit(UUID.randomUUID()).whenComplete((manifest, failure) -> {
                    server.halt(false);
                    if (failure != null) {
                        org.slf4j.LoggerFactory.getLogger("player_to_player/worker").error(
                                "[P2P-DIAG] event=orphan_capture_failed 失去父进程后无法生成本地退出清单", failure);
                        RELEASE.countDown();
                    }
                });
                // JVM 退出保险只解除本模组自己的存活屏障；世界仍在保存时不强行结束。
                ThreadPools.scheduler().schedule(RELEASE::countDown, 120, TimeUnit.SECONDS);
            });
            // HELLO 绑定后父进程即可并发转发消息。先发布处理器表，避免首帧元数据丢失。
            HandlerRegistry registry = (type, handler) -> {
                if (FORWARDED.putIfAbsent(type, handler) != null) throw new IllegalStateException("重复worker处理器");
            };
            CommandRelayClient.register(registry);
            IdleTicketClient.registerQueries(registry);
            CommandRelayClient.setServerRoutingSupported(JsonUtil.getBoolean(spec, "commandRoutingSupported", true));
            ChatRelay.register(registry);
            PearlHandoff.register(registry);
            LocalPermissions.register(registry);
            MetadataClient.register(registry);
            MetadataEvents.install(registry);
            registry.on(MessageType.CHUNK_OWNERSHIP_CHANGED, (connection, message) -> {
                var claims = GroupRuntime.claims();
                if (claims != null && message.json().has("changedGroups"))
                    for (var id : message.json().getAsJsonArray("changedGroups")) claims.wakeBlockedClaims(UUID.fromString(id.getAsString()));
            });
            ControlConnection ipc = client.connect();
            rpc.attach(ipc);
            JsonObject hello = new JsonObject();
            hello.addProperty("token", spec.get("token").getAsString());
            hello.addProperty("runtimeId", spec.get("runtimeId").getAsString());
            ControlMessage ack = ipc.request(ControlMessage.of(MessageType.HELLO, hello)).get(20, TimeUnit.SECONDS);
            if (ack.type() != MessageType.HELLO_ACK || !JsonUtil.getBoolean(ack.json(), "accepted", false))
                throw new IOException("父进程IPC身份验证失败");
            // Loader已解析全部模组容器；在arm之前核对真正加载的服务端模组，失败不得
            // 启动任何组世界tick。目录哈希与运行容器校验是两个不同的完成条件。
            var manifest = imsng.player_to_player.env.EnvironmentManifest.fromJson(spec.getAsJsonObject("primaryManifest"));
            if (!manifest.globalHash().equals(JsonUtil.getString(spec, "manifestHash", "")))
                throw new IOException("子进程环境清单版本不一致");
            var loaded = imsng.player_to_player.env.FabricRuntimeMods.capture();
            var problems = imsng.player_to_player.env.ClientEnvironmentCompatibility.check(
                    FabricLoader.getInstance().getGameDir(), manifest, loaded.mods(), "server");
            if (!problems.isEmpty()) throw new IOException("实际服务端模组不匹配: " + String.join("; ", problems));
            var devices = context.config().singleComputeGroup ? SimulationNetworks.EMPTY
                    : SimulationNetworks.installed(FabricLoader.getInstance().getGameDir(), manifest);
            if (!devices.isEmpty() && !simulationNetworks) throw new IOException("中心或客户端未协商设备网络复核");
            GroupServerHooks.register(devices);
            // 只有计算进程需要这个空回执。Fabric 类型化处理器在游戏线程回调，绑定当前玩家实例，
            // 不能通过迟到的旧连接修改同 UUID 的新实体。普通单人或中心登录不声明此频道。
            net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.registerGlobalReceiver(
                    imsng.player_to_player.netproto.TerrainReadyPacket.TYPE, (packet, player, sender) -> {
                        var server = player.server;
                        if (GroupRuntime.isManagedServer(server) && server.isSameThread()
                                && server.getPlayerList().getPlayer(player.getUUID()) == player)
                            imsng.player_to_player.group.PlayerCooldowns.terrainReady(player);
                    });
            // 采集本进程真实世界的 Tick 均值。父进程只做传输和渲染，无法代替计算服测量。
            net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> {
                if (server.getTickCount() % 40 != 0 || !GroupRuntime.isManagedServer(server)
                        || stopping || retired || !remoteConnected) return;
                var uploads = GroupRuntime.uploads();
                JsonObject sample = new JsonObject();
                sample.addProperty("tickMicros", Math.max(0L, server.getAverageTickTimeNanos() / 1000L));
                sample.addProperty("pendingChunks", uploads == null ? 0 : uploads.unacknowledgedCount());
                if (uploads != null) {
                    var keys = new JsonArray();
                    uploads.pendingSample().forEach(key -> keys.add(key.asString()));
                    sample.add("writes", keys);
                }
                sample.addProperty("frozen", !GroupRuntime.canSimulate());
                rpc.emit("load", sample, null);
            });
            net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(server ->
                    rpc.emit("server_stopped", new JsonObject(), null));
            ChatRelay.installHooks();
            // 原版服务端线程停止后最终bundle仍在后台构建；保留一条非守护生命周期线程，
            // 直到父进程完成耐久提交并显式dispose，不能被JVM自然退出截断最终数据。
            Thread lifetime = new Thread(() -> {
                try {
                    RELEASE.await();
                    // 这是专用的计算JVM，所有世界保存和最终bundle已交付后明确退出，避免
                    // 第三方模组的非守护线程继续占用JAR/世界锁。父断连且仍有世界时不跳过保存。
                    if (GroupRuntime.server() == null) System.exit(0);
                } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }, "p2p-worker-lifetime");
            lifetime.setDaemon(false);
            lifetime.start();
            MergeTriggers.setConsumer((blocking, contact) -> {
                JsonObject event = contact.toJson();
                event.addProperty("blockingGroup", blocking.toString());
                rpc.emit("merge_trigger", event, null);
            });
            GroupRuntime.setStopListener(() -> rpc.emit("stopped", new JsonObject(), null));
            GroupRuntime.setExitBundleListener(bundle -> {
                try {
                    WorkerExitBundleStore.write(bundlePath, bundle);
                    if (rpc.connection() == null) {
                        // IPC 永久断开时，原子本地文件即为可保留的最后副本；绝不补发中心提交。
                        org.slf4j.LoggerFactory.getLogger("player_to_player/worker").info(
                                "[P2P-DIAG] event=orphan_saved players={} chunks={}",
                                bundle.manifest().playerIds().size(), bundle.manifest().chunks().size());
                        RELEASE.countDown();
                        return;
                    }
                    // 收到父进程已读取并接受的确认才算发布成功；现有退出发布器会在失败时
                    // 重试，同一本机文件可幂等恢复，不能把一条未确认事件当成尾部已交付。
                    rpc.request("exit_bundle", bundle.manifest().toJson()).get();
                } catch (Exception error) { throw new IllegalStateException("退出尾部文件写入或交付失败", error); }
            });
            GroupRuntime.arm(new GroupRuntime.GroupPlan(context.groupId(), new RemoteControl(),
                    JsonUtil.getString(spec, "worldIdentity", ""),
                    JsonUtil.getInt(spec, "claimRetrySeconds", 2), server -> {
                JsonObject ready = new JsonObject(); ready.addProperty("port", boundGamePort(server));
                ready.addProperty("runtimeId", spec.get("runtimeId").getAsString());
                ready.addProperty("runtimeHash", spec.get("runtimeHash").getAsString());
                ready.addProperty("manifestHash", manifest.globalHash());
                rpc.emit("ready", ready, null);
            }));
            return true;
        } catch (Exception error) {
            throw new IllegalStateException("独立计算进程初始化失败；拒绝退回无门控服务器", error);
        }
    }

    /** 只有已绑定到本机的原版监听器才是游戏桥目标。忽略内存通道及其他接口。 */
    private static int boundGamePort(MinecraftServer server) {
        var listeners = ((ServerConnectionListenerAccess) server.getConnection()).player_to_player$listeners();
        synchronized (listeners) {
            for (var binding : listeners) {
                if (binding.isSuccess() && binding.channel().isActive()
                        && binding.channel().localAddress() instanceof java.net.InetSocketAddress address
                        && address.getAddress() != null && address.getAddress().isLoopbackAddress()
                        && address.getPort() > 0) return address.getPort();
            }
        }
        throw new IllegalStateException("计算实例未绑定本机游戏端口");
    }

    private static CompletionStage<ControlMessage> handle(ControlMessage message) {
        String op = JsonUtil.getString(message.json(), "op", "");
        try {
            switch (op) {
                case "remote_push" -> {
                    ControlMessage forwarded = WorkerEnvelope.unwrap(message);
                    MessageHandler handler = FORWARDED.get(forwarded.type());
                    if (handler == null) throw new IllegalArgumentException("未支持的运行时推送: " + forwarded.type());
                    handler.handle(new RemoteControl(), forwarded);
                    if (forwarded.type() == MessageType.PERMISSION_RELAY && forwarded.json().has("members")
                            && NodeContext.get().groupId().toString().equals(JsonUtil.getString(
                                    forwarded.json(), "groupId", ""))) {
                        Set<UUID> current = new HashSet<>();
                        for (var entry : forwarded.json().getAsJsonArray("members"))
                            current.add(UUID.fromString(entry.getAsJsonObject().get("uuid").getAsString()));
                        RESTORE.retainMembers(current);
                    }
                }
                case "authorize_socket" -> {
                    UUID player = UUID.fromString(message.json().get("playerId").getAsString());
                    var profile = PlayerProfileWire.read(player, message.json().get("playerName").getAsString(),
                            message.json().get("properties"));
                    int port = message.json().get("port").getAsInt();
                    PresyncReceiver active = receiver;
                    CompletableFuture<Void> ready = active == null
                            ? CompletableFuture.completedFuture(null) : active.awaitPlayer(player);
                    // 权限推送和预建隧道激活可先于本地发布到达。异步等待，不堵塞接收 COMMIT 的 IPC。
                    return ready.thenCompose(ignored -> {
                        // 房主在启动前已由 LocalWorldLauncher 安装，迁入成员刚刚经过提交屏障。
                        // 其他成员首次登录必须取得本组可读取的中心最新版，不能信任旧 worker 的存档。
                        if (player.equals(NodeContext.get().clientId())
                                || (active != null && active.sourceMembers().contains(player)))
                            return CompletableFuture.completedFuture(null);
                        MinecraftServer server = GroupRuntime.server();
                        if (server == null || stopping || retired)
                            throw new IllegalStateException("当前计算实例不可用");
                        return RESTORE.prepare(player, server.getWorldPath(LevelResource.PLAYER_DATA_DIR),
                                () -> PlayerDataClient.requestAuthoritative(new RemoteControl(), player), ThreadPools.io());
                    }).orTimeout(20, TimeUnit.SECONDS).thenApply(ignored -> {
                        if (stopping || retired || !remoteConnected)
                            throw new IllegalStateException("玩家授权期间计算实例已失效");
                        IDENTITIES.grant(port, profile);
                        return WorkerRpc.ok();
                    });
                }
                case "exit_begin" -> {
                    return GroupRuntime.beginExitDrain(UUID.fromString(message.json().get("shutdownId").getAsString()))
                            .thenApply(manifest -> ControlMessage.of(MessageType.WORKER_EVENT, manifest.toJson()));
                }
                case "exit_local" -> {
                    // 父进程已放弃重放本事务。单向切入本地隔离，既不提交元数据，
                    // 也不伪造中心 ACK。原版停服和最终包持久化仍走相同生命周期。
                    UUID shutdown = UUID.fromString(message.json().get("shutdownId").getAsString());
                    MinecraftServer server = GroupRuntime.server();
                    if (server == null || retired) throw new IllegalStateException("无法隔离非当前计算实例");
                    remoteConnected = false;
                    MetadataClient.disconnected();
                    GroupRuntime.setTickFrozen(true);
                    stopping = true;
                    return GroupRuntime.beginLocalExit(shutdown).thenApply(manifest -> {
                        if (!shutdown.equals(manifest.shutdownId()))
                            throw new IllegalStateException("本地退出请求与已有事务不一致");
                        return ControlMessage.of(MessageType.WORKER_EVENT, manifest.toJson());
                    });
                }
                case "exit_local_stop" -> {
                    if (remoteConnected || !stopping || !GroupRuntime.isExitDraining())
                        throw new IllegalStateException("本机退出尚未生成隔离清单");
                    var server = GroupRuntime.server();
                    if (server != null) server.halt(false);
                }
                case "exit_adopt" -> {
                    ExitManifest manifest = ExitManifest.fromJson(message.json());
                    GroupRuntime.adoptExitManifest(manifest);
                    adoptedExit = manifest.shutdownId();
                }
                case "stop" -> {
                    return stopWithMetadata(null);
                }
                case "exit_stop" -> {
                    UUID shutdown = UUID.fromString(message.json().get("shutdownId").getAsString());
                    if (!shutdown.equals(adoptedExit) || retired || !GroupRuntime.isExitDraining())
                        throw new IllegalStateException("退出重连与已确认的停服事务不匹配");
                    return stopWithMetadata(new RemoteControl(shutdown));
                }
                case "freeze" -> GroupRuntime.setTickFrozen(message.json().get("frozen").getAsBoolean());
                case "metadata_disconnect" -> { remoteConnected = false; MetadataClient.disconnected(); }
                case "metadata_sync" -> {
                    if (stopping || retired) throw new IllegalStateException("停止中的计算实例不能恢复实时网络");
                    remoteConnected = true;
                    var connection = new RemoteControl();
                    MinecraftServer server = GroupRuntime.server();
                    return MetadataClient.synchronize(server, connection).thenCompose(snapshot -> {
                        if (documentSession == null) return CompletableFuture.completedFuture(snapshot);
                        return imsng.player_to_player.saveddata.WorldDataClient.synchronize(server, connection,
                                snapshot, documentSession).thenApply(done -> snapshot);
                    }).thenApply(snapshot -> {
                        JsonObject result = new JsonObject(); result.addProperty("worldId", snapshot.worldId());
                        result.addProperty("version", snapshot.version()); result.addProperty("term", snapshot.term());
                        return ControlMessage.of(MessageType.WORKER_EVENT, result);
                    });
                }
                case "retire" -> {
                    GroupRuntime.retireAfterTransfer(UUID.fromString(message.json().get("groupId").getAsString()));
                    retired = true; // 已完成双向字段屏障并提交所有权，停服不能再以旧写者提交。
                }
                case "join_chunk" -> {
                    MinecraftServer server = GroupRuntime.server();
                    if (server == null || stopping || retired || !remoteConnected)
                        throw new IllegalStateException("准备登录时计算实例不可用");
                    ChunkKey key = ChunkKey.parse(message.json().get("chunk").getAsString());
                    // 登录前由票据驱动原版异步加载。主线程只检查一帧，不能在这里
                    // 同步取块，否则等待合并时整组无法上报元数据或安装迁移快照。
                    return server.submit(() -> {
                        if (server != GroupRuntime.server() || stopping || retired || !remoteConnected)
                            throw new IllegalStateException("准备登录时计算实例已切换");
                        JsonObject result = new JsonObject();
                        result.addProperty("ready", CommandRelayClient.prepareJoinChunk(server, key));
                        return ControlMessage.of(MessageType.WORKER_EVENT, result);
                    });
                }
                case "presync_check" -> {
                    MinecraftServer server = GroupRuntime.server();
                    if (server == null) throw new IllegalStateException("预同步计算实例未就绪");
                    return CompletableFuture.supplyAsync(() -> {
                        JsonObject result = new JsonObject();
                        result.addProperty("ready", !stopping && !retired && remoteConnected
                                && PresyncSender.preparePlayers(server));
                        return ControlMessage.of(MessageType.WORKER_EVENT, result);
                    }, GroupControlTasks.executor(server));
                }
                case "merge_contacts" -> {
                    // 跨进程只取当前仍需加载的拒绝项，绝不为复核主动加载或在主线程上等待。
                    ChunkClaimClient claims = GroupRuntime.claims();
                    if (claims == null || stopping || retired || !remoteConnected)
                        throw new IllegalStateException("计算世界已停止接收合并请求");
                    UUID target = UUID.fromString(message.json().get("groupId").getAsString());
                    JsonObject result = new JsonObject();
                    MergeContact check = simulationNetworks && message.json().get("networkCheck") instanceof JsonObject row
                            ? MergeContact.fromRequest(row) : null;
                    if (check != null && check.network() != null) {
                        MinecraftServer server = GroupRuntime.server();
                        if (server == null) throw new IllegalStateException("设备网络所属计算实例已停止");
                        // 定向复核需要读取当前 NBT。排回服务端主线程，IPC 线程不等待、不触碰世界对象。
                        return CompletableFuture.supplyAsync(() -> {
                            if (stopping || retired || !remoteConnected) throw new IllegalStateException("计算实例已退役");
                            GroupServerHooks.recheckNetwork(claims, check);
                            result.add("contacts", claims.mergeContacts(target, check));
                            return ControlMessage.of(MessageType.WORKER_EVENT, result);
                        }, server);
                    }
                    result.add("contacts", claims.mergeContacts(target, null));
                    return CompletableFuture.completedFuture(ControlMessage.of(MessageType.WORKER_EVENT, result));
                }
                case "wake" -> { if (GroupRuntime.claims() != null) GroupRuntime.claims().wakeBlockedClaims(UUID.fromString(message.json().get("groupId").getAsString())); }
                case "split_cancel" -> SplitMonitor.requestCancel(UUID.fromString(message.json().get("splitId").getAsString()));
                case "presync_cancel" -> cancelPresync(message.json().get("streamId").getAsString(),
                        JsonUtil.getBoolean(message.json(), "aborted", false));
                case "presync_commit" -> { return commitPresync(message.json()); }
                case "dispose" -> RELEASE.countDown();
                case "presync_send", "presync_receive" -> { return startPresync(message, op.equals("presync_send")); }
                default -> throw new IllegalArgumentException("未知计算进程操作: " + op);
            }
            return CompletableFuture.completedFuture(WorkerRpc.ok());
        } catch (Throwable error) { return CompletableFuture.failedFuture(error); }
    }

    /** 正常退出先冻结并确认模拟字段尾部；失败保留进程及冻结，交给已有耐久退出流程重试。 */
    public static CompletableFuture<Void> flushWorldDocuments(MinecraftServer server) {
        if (documentSession == null) return CompletableFuture.completedFuture(null);
        // 只在受管世界已经冻结时采集。文件操作沿用原版保存线程，等待回执发生在异步续体。
        // 等待结束后再提交结构化计分板与地图，交接双方使用同一实时游标追赶。
        return CompletableFuture.runAsync(() -> {
            if (!GroupRuntime.isManagedServer(server) || !GroupRuntime.isTickFrozen() || retired)
                throw new IllegalStateException("世界文档尾部要求当前写入者已经冻结");
            for (var level : server.getAllLevels()) level.getDataStorage().save();
        }, GroupControlTasks.executor(server))
                .thenCompose(ignored -> rpc.request("flush_world_documents", null))
                .thenCompose(ignored -> imsng.player_to_player.saveddata.WorldDataClient.flush(
                        server, new RemoteControl(), MetadataClient.snapshot()));
    }

    private static synchronized CompletionStage<ControlMessage> stopWithMetadata(ControlConnection exitConnection) {
        MinecraftServer server = GroupRuntime.server();
        if (server == null) return CompletableFuture.failedFuture(new IllegalStateException("计算世界尚未启动"));
        if (stopFuture != null && !stopFuture.isCompletedExceptionally()) return stopFuture;
        // 本地退出、已退休进程、退出专用重连都不再拥有普通文件的实时写入权。
        // 正常退出先等完整世界轮次，之后即使区块线程在轮询控制任务，也不会读到半次更新。
        var frozen = GroupRuntime.requestStopFreeze(server).orTimeout(10, TimeUnit.SECONDS);
        stopping = true;
        CompletableFuture<?> flush = frozen.thenCompose(ignored -> {
            if (retired) return CompletableFuture.completedFuture(null);
            return (exitConnection == null ? flushWorldDocuments(server) : CompletableFuture.<Void>completedFuture(null))
                    .thenCompose(done -> MetadataEvents.flushTransferState(server, exitConnection))
                    .thenApply(done -> (Void) null);
        });
        stopFuture = flush.thenApply(ignored -> {
            GroupRuntime.markFreezeStage("halt_request");
            // halt(false)只请求停止，真正的save/最终bundle仍由原版生命周期完成。
            server.halt(false);
            if (retired) java.util.concurrent.locks.LockSupport.unpark(server.getRunningThread());
            return WorkerRpc.ok();
        });
        stopFuture.whenComplete((ignored, failure) -> { if (failure != null) stopping = false; });
        return stopFuture;
    }

    private static synchronized CompletionStage<ControlMessage> startPresync(ControlMessage message, boolean sending) {
        if (presyncStream != null || receiver != null)
            return CompletableFuture.failedFuture(new IllegalStateException("已有预同步事务"));
        MinecraftServer server = GroupRuntime.server();
        if (server == null || stopping) return CompletableFuture.failedFuture(new IllegalStateException("计算世界未就绪"));
        String id = message.json().get("streamId").getAsString();
        boolean boundary = JsonUtil.getBoolean(message.json(), "boundarySync", false);
        Set<UUID> members = new HashSet<>();
        for (var value : message.json().getAsJsonArray("sourceMembers")) {
            if (!members.add(UUID.fromString(value.getAsString())))
                throw new IllegalArgumentException("预同步迁移名单重复");
        }
        if (members.isEmpty()) throw new IllegalArgumentException("预同步迁移名单为空");
        java.util.function.Consumer<String> progress = phase -> {
            // 区块 ACK 只代表暂存完成，不能提前穿过模拟字段屏障。
            if ("caught_up".equals(phase) || "switched".equals(phase)) return;
            JsonObject event = new JsonObject(); event.addProperty("streamId", id); event.addProperty("phase", phase);
            rpc.emit("presync_progress", event, null);
        };
        WorkerStream stream = new WorkerStream(rpc, id);
        PresyncReceiver local = sending ? null : new PresyncReceiver(stream,
                server.getWorldPath(LevelResource.PLAYER_DATA_DIR), id, members, progress);
        presyncStream = stream; presyncId = id;
        receiver = local;
        CompletableFuture<ControlMessage> future = new CompletableFuture<>();
        ThreadPools.startBlocking("worker-presync", () -> {
            try {
                // level.dat ACK 不能证明实体/内存状态可迁移。原版龙复活中间态等不能由现有
                // 快照链承接时，在冻结和传输之前拒绝本次交接，让原组保持运行。
                CompletableFuture.runAsync(() -> MetadataRuntime.assertTransferSafe(server),
                        GroupControlTasks.executor(server)).get();
                PresyncSender.Proof proof;
                if (sending) {
                    proof = new PresyncSender(stream, server, GroupRuntime.claims(), id, progress, boundary).run();
                } else {
                    if (boundary) {
                        // 先让接管端跨过主线程屏障，再读取首帧回 ACK。让出端见到 ACK 才能拍冻结尾部。
                        CompletableFuture<Void> freeze;
                        synchronized (WorkerBootstrap.class) {
                            if (stopping || presyncStream != stream || !stream.isOpen())
                                throw new IllegalStateException("边界同步已取消");
                            freeze = GroupRuntime.requestTransferFreeze(server, id);
                        }
                        freeze.get(10, TimeUnit.SECONDS);
                    }
                    local.run();
                    proof = new PresyncSender.Proof(local.tailDigest(), 0);
                }
                // 快照生成期间还可能进入不可迁移状态；源端此时已冻结，最终再检查一次。
                CompletableFuture.runAsync(() -> MetadataRuntime.assertTransferSafe(server),
                        GroupControlTasks.executor(server)).get();
                java.io.DataInputStream input = new java.io.DataInputStream(stream.inputStream());
                java.io.DataOutputStream output = new java.io.DataOutputStream(stream.outputStream());
                MetadataSnapshot applied;
                if (sending) {
                    flushWorldDocuments(server).get(30, TimeUnit.SECONDS);
                    MetadataSnapshot durable = MetadataEvents.flushTransferState(server).get(30, TimeUnit.SECONDS);
                    applied = MetadataClient.synchronize(server, new RemoteControl()).get(30, TimeUnit.SECONDS);
                    if (!MetadataTransferFence.of(durable).coveredBy(applied))
                        throw new IOException("源端未确认已耐久提交的模拟字段尾部");
                    MetadataTransferFence fence = MetadataTransferFence.of(applied);
                    fence.write(output, false);
                    MetadataTransferFence acknowledgement = MetadataTransferFence.read(input, true);
                    if (!fence.worldId().equals(acknowledgement.worldId()) || fence.term() != acknowledgement.term()
                            || acknowledgement.version() < fence.version())
                        throw new IOException("接收端没有确认本次模拟字段尾部版本");
                } else {
                    MetadataTransferFence required = MetadataTransferFence.read(input, false);
                    applied = MetadataClient.synchronize(server, new RemoteControl()).get(30, TimeUnit.SECONDS);
                    imsng.player_to_player.saveddata.WorldDataClient.flush(server, new RemoteControl(), applied)
                            .get(30, TimeUnit.SECONDS);
                    if (!required.coveredBy(applied)) throw new IOException("接收端元数据未达到源端冻结尾部屏障");
                    CompletableFuture.runAsync(() -> MetadataRuntime.assertTransferSafe(server),
                            GroupControlTasks.executor(server)).get();
                    MetadataTransferFence.of(applied).write(output, true);
                }
                stream.requireBoundary();
                JsonObject confirmed = new JsonObject();
                confirmed.addProperty("tailDigest", proof.tailDigest());
                confirmed.addProperty("checkpointChunks", proof.checkpointChunks());
                confirmed.addProperty("worldId", applied.worldId());
                confirmed.addProperty("metadataVersion", applied.version());
                confirmed.addProperty("metadataTerm", applied.term());
                // 父进程先安装这个证据再上报终结阶段，不能复用启动时的旧 metadataVersion。
                JsonObject terminal = confirmed.deepCopy();
                terminal.addProperty("streamId", id); terminal.addProperty("phase", "caught_up");
                synchronized (WorkerBootstrap.class) {
                    if (presyncStream != stream || !stream.isOpen()) throw new IOException("预同步已取消");
                    // 保留接收器直到中心服决定。此时游戏隧道接管流，不再允许取消逻辑误关它。
                    presyncStream = null;
                    if (sending) presyncId = null;
                }
                rpc.emit("presync_progress", terminal, null);
                future.complete(ControlMessage.of(MessageType.WORKER_EVENT, confirmed));
            } catch (Throwable error) {
                if (local != null) local.cancel();
                // 尚未向父进程返回完整证明，当前事务无法提交。只释放本轮持有的冻结。
                GroupRuntime.resumeTransfer(id);
                synchronized (WorkerBootstrap.class) {
                    if (presyncStream == stream || (local != null && receiver == local)) {
                        presyncStream = null;
                        presyncId = null;
                        receiver = null;
                    }
                }
                future.completeExceptionally(error);
            }
        });
        return future;
    }

    private static synchronized CompletionStage<ControlMessage> commitPresync(JsonObject json) {
        PresyncReceiver local = receiver;
        if (local == null || presyncStream != null || !json.get("streamId").getAsString().equals(presyncId))
            throw new IllegalStateException("预同步提交没有对应的已准备事务");
        Set<ChunkKey> inherited = new HashSet<>();
        for (var value : json.getAsJsonArray("inheritedChunks")) inherited.add(ChunkKey.parse(value.getAsString()));
        Set<ChunkKey> ownership = new HashSet<>(inherited);
        for (var value : json.getAsJsonArray("inheritedClaims")) {
            if (!ownership.add(ChunkKey.parse(value.getAsString())))
                throw new IllegalArgumentException("重复的继承区块占用");
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                synchronized (RESTORE) {
                    local.commit(inherited, json.get("tailDigest").getAsString(),
                            () -> GroupRuntime.claims().adoptInherited(ownership));
                    RESTORE.adopted(local.sourceMembers());
                }
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
            synchronized (WorkerBootstrap.class) {
                if (receiver == local) { receiver = null; presyncId = null; }
            }
            // 必须等继承占用、玩家文件及区块缓存同时发布。发布异常时保持门禁。
            GroupRuntime.resumeTransfer(json.get("streamId").getAsString());
            return WorkerRpc.ok();
        }, ThreadPools.io());
    }

    private static synchronized void cancelPresync(String id, boolean aborted) {
        // 源端回报完整证明后流已交给游戏隧道，只有中心明确 ABORT 才能恢复它的写权。
        if (aborted) GroupRuntime.resumeTransfer(id);
        if (!id.equals(presyncId)) return;
        if (receiver != null) receiver.cancel();
        if (presyncStream != null) presyncStream.abort();
        else { receiver = null; presyncId = null; }
    }

    /** 子进程的业务服务只认识此接口；真实远端连接及唯一玩家会话留在父进程。 */
    private static final class RemoteControl implements ControlConnection {
        private final UUID shutdown;
        RemoteControl() { this(null); }
        RemoteControl(UUID shutdown) { this.shutdown = shutdown; }
        @Override public void send(ControlMessage message) {
            if (shutdown != null) throw new IllegalStateException("退出专用连接禁止发送普通游戏事件");
            rpc.request(WorkerEnvelope.wrap("remote_send", message));
        }
        @Override public CompletableFuture<ControlMessage> request(ControlMessage message) {
            if (!isOpen()) return CompletableFuture.failedFuture(new IOException("中心控制通路已断开"));
            if (shutdown == null && shadow != null && message.type() == MessageType.CHUNK_DATA_REQUEST)
                return ShadowPipe.request(shadow, message, SHADOW_USE, this::forward);
            return forward(message);
        }
        private CompletableFuture<ControlMessage> forward(ControlMessage message) {
            if (!isOpen()) return CompletableFuture.failedFuture(new IOException("中心控制通路已断开"));
            var envelope = WorkerEnvelope.wrap(shutdown == null ? "remote_request" : "exit_metadata", message);
            if (shutdown != null) envelope.json().addProperty("shutdownId", shutdown.toString());
            return rpc.request(envelope).thenApply(reply -> {
                lastStandby = JsonUtil.getBoolean(reply.json(), "standby", false) ? System.nanoTime() : 0;
                return WorkerEnvelope.unwrap(reply);
            });
        }
        @Override public SocketAddress remoteAddress() { return rpc.connection() == null ? null : rpc.connection().remoteAddress(); }
        @Override public UUID peerId() { return NodeContext.get().clientId(); }
        @Override public void setPeerId(UUID peer) { throw new UnsupportedOperationException(); }
        @Override public boolean isOpen() {
            ControlConnection ipc = rpc.connection();
            return ipc != null && ipc.isOpen() && (shutdown == null ? remoteConnected
                    : shutdown.equals(adoptedExit) && GroupRuntime.isExitDraining());
        }
        @Override public void close() { if (rpc.connection() != null) rpc.connection().close(); }
    }
}
