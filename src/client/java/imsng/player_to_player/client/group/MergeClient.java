package imsng.player_to_player.client.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.client.session.SwitchTelemetry;
import imsng.player_to_player.client.session.WorldSession;
import imsng.player_to_player.core.ClientRole;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.*;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.p2p.*;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import imsng.player_to_player.runtime.WorkerProcess;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * v6 合并编排：旧组所有迁移成员先预建隧道，B 先挂接接收器；服务端确认齐备
 * 后才允许 A 预同步。A 确认尾部后仍保留旧角色，收到权威 COMMIT 才降级。
 * 连接准备失败不碰当前世界。实际切换继续完整执行原版断开、登录和模组握手。
 */
public final class MergeClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/merge-client");
    private static volatile ActiveMerge active;
    /** 对同一目标组只留一个未决请求。不同组的首个真实冲突不再相互阻塞 15 秒。 */
    private static final Set<UUID> requesting = new HashSet<>();

    private static final class ActiveMerge {
        final UUID id, target, source;
        final JsonArray sourceMembers;
        final boolean yielding, receiving;
        final AtomicBoolean aborted = new AtomicBoolean();
        final AtomicBoolean started = new AtomicBoolean();
        /** 新中心复核后同时放行双方。旧中心只向 A 发 START，B 保持原有接收时序。 */
        final CompletableFuture<Void> receiveAllowed = new CompletableFuture<>();
        final CompletableFuture<Void> committed = new CompletableFuture<>();
        final CompletableFuture<Void> drained = new CompletableFuture<>();
        final MergeLanding landing = new MergeLanding();
        ControlConnection redirectConnection;
        boolean retried;
        volatile PreparedTunnel tunnel;
        volatile ReliableChannel sync;
        volatile boolean commitReceived;
        volatile boolean boundarySync;
        volatile boolean detachedLogin;
        volatile boolean reportDeparture;
        volatile PresyncSender.Proof proof;

        ActiveMerge(UUID id, UUID target, UUID source, UUID self, JsonArray sourceMembers) {
            this.id = id; this.target = target; this.source = source;
            this.sourceMembers = sourceMembers;
            yielding = source.equals(self);
            receiving = target.equals(self);
        }

        void cancel(boolean authoritativeAbort) {
            aborted.set(true);
            receiveAllowed.completeExceptionally(new IllegalStateException("预建传输已撤销"));
            if (tunnel != null) tunnel.close();
            if (sync != null) sync.abort();
            if (!commitReceived && (yielding || receiving)) WorkerProcess.cancelPresync(id, authoritativeAbort);
            committed.completeExceptionally(new IllegalStateException("合并已取消"));
            drained.completeExceptionally(new IllegalStateException("合并已取消"));
        }
    }

    private MergeClient() { }

    public static void register(ControlClient client, ControlConnection conn) {
        client.on(MessageType.MERGE_PLAN, (c, msg) -> handlePlan(conn, msg));
        client.on(MessageType.MERGE_PROGRESS, (c, msg) -> checkContact(conn, msg));
        client.on(MessageType.MERGE_START, (c, msg) -> {
            ActiveMerge merge = matching(msg);
            if (merge == null || merge.aborted.get() || merge.commitReceived) return;
            merge.boundarySync = JsonUtil.getBoolean(msg.json(), "boundarySync", false);
            if (merge != null && merge.receiving) merge.receiveAllowed.complete(null);
            if (merge != null && merge.yielding && merge.sync != null
                    && merge.started.compareAndSet(false, true))
                ThreadPools.startBlocking("merge-yield", () -> runYield(conn, merge));
        });
        client.on(MessageType.MERGE_ABORT, (c, msg) -> handleAbort(msg));
        client.on(MessageType.MERGE_COMMIT, (c, msg) -> handleCommit(conn, msg));
        client.on(MessageType.MERGE_DRAINED, (c, msg) -> {
            ActiveMerge merge = matching(msg);
            if (merge != null) merge.drained.complete(null);
        });
        MergeTriggers.setConsumer((blocking, key) -> requestMerge(conn, blocking, key));
    }

    public static synchronized void reset() {
        ActiveMerge previous = active;
        active = null;
        if (previous != null) previous.cancel(false);
        MergeTriggers.setConsumer(null);
        GroupHost.setPresyncHandler(null);
        requesting.clear();
    }

    private static synchronized void requestMerge(ControlConnection conn, UUID blocking, MergeContact contact) {
        if (NodeContext.get().clientRole() != ClientRole.PRIMARY || active != null
                || !WorldSession.isCurrentConnection(conn) || !requesting.add(blocking)) return;
        JsonObject request = contact.toJson();
        request.addProperty("targetGroupId", blocking.toString());
        request.addProperty("reason", contact.dependencyFrom() == null ? "chunk_blocked" : "simulation_link");
        request.addProperty("recheckContact", true);
        try {
            conn.request(ControlMessage.of(MessageType.MERGE_REQUEST, request)).whenComplete((reply, error) -> {
                synchronized (MergeClient.class) {
                    if (!WorldSession.isCurrentConnection(conn)) return;
                    requesting.remove(blocking);
                    if (error == null && reply != null && reply.type() == MessageType.MERGE_PLAN)
                        handlePlan(conn, reply);
                }
            });
        } catch (RuntimeException error) {
            requesting.remove(blocking);
            throw error;
        }
    }

    /** 当所有传输都已准备好时才向子服询问最新需求。请求者也可能是接管方，
     * 此时接收流已在等首帧，仍不能用“流已打开”推断原版还需要这个区块。 */
    private static void checkContact(ControlConnection conn, ControlMessage msg) {
        ActiveMerge merge = matching(msg);
        if (merge == null || merge.commitReceived || merge.aborted.get()
                || !"check_contact".equals(JsonUtil.getString(msg.json(), "phase", ""))
                || !WorldSession.isCurrentConnection(conn) || !(merge.yielding || merge.receiving)) return;
        UUID other = merge.yielding ? merge.target : merge.source;
        JsonObject check = msg.json().get("networkCheck") instanceof JsonObject data ? data : null;
        WorkerProcess.mergeContacts(conn, other, check).whenComplete((contacts, error) -> {
            if (active != merge || merge.aborted.get() || merge.commitReceived
                    || !WorldSession.isCurrentConnection(conn)) return;
            JsonObject reply = new JsonObject();
            reply.addProperty("mergeId", merge.id.toString());
            reply.addProperty("phase", "contact_checked");
            reply.addProperty("success", error == null && contacts != null);
            if (contacts != null) reply.add("contacts", contacts);
            conn.send(ControlMessage.of(MessageType.MERGE_PROGRESS, reply));
        });
    }

    private static synchronized void handlePlan(ControlConnection conn, ControlMessage msg) {
        UUID id = uuid(msg.json(), "mergeId"), target = uuid(msg.json(), "newPrimaryClientId"),
                source = uuid(msg.json(), "oldPrimaryClientId"), self = NodeContext.get().clientId();
        if (id == null || target == null || source == null || self == null
                || !WorldSession.isCurrentConnection(conn) || active != null) return;
        JsonArray sourceMembers = msg.json().getAsJsonArray("sourceMembers");
        if (sourceMembers == null || sourceMembers.isEmpty()) return;
        ActiveMerge merge = new ActiveMerge(id, target, source, self, sourceMembers);
        if (!JsonUtil.getBoolean(msg.json(), "startReceiver", false)) merge.receiveAllowed.complete(null);
        active = merge;
        SwitchTelemetry.begin("merge", id.toString());
        LOGGER.info("[P2P-DIAG] event=client_merge_plan tx={} client={} source={} primary={} members={}",
                id, self, source, target, sourceMembers.size());
        if (merge.receiving) {
            armReceiver(conn, merge);
            progress(conn, merge, "transport_ready", true);
        } else {
            ThreadPools.startBlocking("merge-prepare", () -> {
                try {
                    if (merge.yielding) {
                        prepareSource(conn, merge);
                        return;
                    }
                    PreparedTunnel tunnel = SecondaryJoiner.prepare(conn, target, id);
                    synchronized (MergeClient.class) {
                        if (active != merge || merge.aborted.get()) {
                            tunnel.close();
                            return;
                        }
                        merge.tunnel = tunnel;
                    }
                    progress(conn, merge, "transport_ready", true);
                } catch (Exception error) {
                    LOGGER.warn("合并 {} 隧道准备失败，保留当前世界连接", id, error);
                    progress(conn, merge, "failed", false);
                }
            });
        }
    }

    /** A 的单条传输先预同步、后游戏，避免第二条握手使用过期的 NAT 端点。 */
    private static void prepareSource(ControlConnection conn, ActiveMerge merge) throws Exception {
        if (!WorkerProcess.prepareTransfer(conn)) {
            // 活人所在区块未就绪时，保留原组继续加载。此阶段尚未启动预同步，不能升级为双端冻结。
            if (active == merge && !merge.aborted.get()) progress(conn, merge, "failed", false);
            return;
        }
        if (active != merge || merge.aborted.get()) return;
        var transport = P2PSessions.connect(conn, merge.target);
        var channel = new ReliableChannel(transport, "merge:" + merge.id);
        synchronized (MergeClient.class) {
            if (active != merge || merge.aborted.get() || !WorldSession.isCurrentConnection(conn)) {
                channel.abort();
                return;
            }
            merge.sync = channel;
        }
        JsonObject header = new JsonObject();
        header.addProperty("op", "presync");
        header.addProperty("mergeId", merge.id.toString());
        header.addProperty("clientId", NodeContext.get().clientId().toString());
        TcpTunnel.writeHeader(channel, header.toString());
        JsonObject ready = JsonUtil.parseObject(TcpTunnel.readHeader(channel, 15));
        if (!"presync_ready".equals(JsonUtil.getString(ready, "op", ""))
                || !merge.id.equals(uuid(ready, "mergeId")))
            throw new java.io.IOException("预同步准备确认不匹配");
        if (merge.aborted.get()) return;
        SwitchTelemetry.mark("transport_prepared");
        progress(conn, merge, "transport_ready", true);
    }

    private static void runYield(ControlConnection conn, ActiveMerge merge) {
        try {
            ReliableChannel channel = merge.sync;
            if (merge.aborted.get() || channel == null || !channel.isOpen())
                throw new IllegalStateException("预建传输已失效");
            if (!WorkerProcess.isManagedWorld() || merge.aborted.get())
                throw new IllegalStateException("原组运行时已失效");
            merge.proof = WorkerProcess.runPresync(channel, merge.id.toString(), true, merge.boundarySync, merge.sourceMembers,
                    phase -> progress(conn, merge, phase, true));
            if (merge.aborted.get()) return;
            // 接收器已读完区块尾部及双向元数据版本屏障，同一流随后只交给游戏隧道准备协议。
            PreparedTunnel tunnel = PreparedTunnel.prepare(channel, merge.id.toString());
            synchronized (MergeClient.class) {
                if (merge.aborted.get() || active != merge) {
                    tunnel.close();
                    return;
                }
                merge.tunnel = tunnel;
                merge.sync = null; // 所有权已移交，finally 不得关闭游戏流。
            }
            SwitchTelemetry.mark("tail_confirmed");
            progress(conn, merge, "switched", true);
            // 网络超时不能等同“服务端已取消”：提交结果未明确前保持冻结，防两端都写。
            merge.committed.join();
            merge.drained.join();
            SwitchTelemetry.mark("source_drained");
            // 写权和成员均已交还。并行清空渲染世界和停止旧子服，两者完成后再切换角色。
            WorkerProcess.stopRetired(conn, merge.id, () -> WorldSwitcher.disconnectForSwitch(
                    Minecraft.getInstance(), () -> active == merge && !merge.aborted.get()
                            && WorldSession.isCurrentConnection(conn)));
            if (active != merge || !WorldSession.isCurrentConnection(conn)) return;
            NodeContext.get().setGroupId(merge.target);
            NodeContext.get().setClientRole(ClientRole.SECONDARY);
            GroupHost.reset();
            redirect(conn, merge);
        } catch (Exception error) {
            LOGGER.error("合并 {} 让出流程失败（已提交={}）", merge.id, merge.commitReceived, error);
            // 提交后不恢复旧写者；提交前若已报告 switched，也等权威 ABORT 再解冻。
            if (!merge.commitReceived) progress(conn, merge, "failed", false);
            else if (!WorkerProcess.isRunning() || WorkerProcess.retirementFailed(conn, merge.id))
                failRedirect(conn, merge);
        } finally {
            if (merge.sync != null) merge.sync.close();
        }
    }

    private static void armReceiver(ControlConnection conn, ActiveMerge merge) {
        GroupHost.setPresyncHandler((header, channel, terminated) -> {
            synchronized (MergeClient.class) {
                if (active != merge || !merge.id.equals(uuid(header, "mergeId")) || merge.aborted.get()
                        || !merge.source.equals(uuid(header, "_peerClientId"))
                        || !WorldSession.isCurrentConnection(conn)
                        || !merge.started.compareAndSet(false, true)) {
                    channel.abort();
                    terminated.run();
                    return;
                }
                merge.sync = channel;
                if (!WorkerProcess.isManagedWorld()) {
                    channel.abort();
                    terminated.run();
                    return;
                }
            }
            ThreadPools.startBlocking("presync-receive", () -> {
                boolean handedOff = false;
                try {
                    if (!WorkerProcess.isManagedWorld() || merge.aborted.get()) throw new IllegalStateException("接管组运行时已停止");
                    JsonObject ready = new JsonObject();
                    ready.addProperty("op", "presync_ready");
                    ready.addProperty("mergeId", merge.id.toString());
                    TcpTunnel.writeHeader(channel, ready.toString());
                    // 已建立的通道可等待复核。尚未收到 START 时不刷新元数据、不挂起新主的玩家登录。
                    // 这里是独立接收线程，取消/断开会唤醒它，不能在 Netty 或游戏主线程等待。
                    merge.receiveAllowed.join();
                    if (merge.aborted.get() || active != merge || !WorldSession.isCurrentConnection(conn)) return;
                    merge.proof = WorkerProcess.runPresync(channel, merge.id.toString(), false, merge.boundarySync,
                            merge.sourceMembers, phase -> { });
                    if (merge.aborted.get()) return;
                    progress(conn, merge, "caught_up", true);
                    JsonObject tunnelHeader = JsonUtil.parseObject(TcpTunnel.readHeader(channel, 15));
                    if (!"tunnel_prepare".equals(JsonUtil.getString(tunnelHeader, "op", ""))
                            || !merge.id.equals(uuid(tunnelHeader, "transactionId")))
                        throw new java.io.IOException("预同步后的隧道事务不匹配");
                    handedOff = true;
                    PreparedTunnel.accept(channel, tunnelHeader, GroupHost::currentPort, terminated,
                            socket -> WorkerProcess.authorizeGameSocket(socket, merge.source));
                } catch (Exception error) {
                    if (merge.aborted.get()) return;
                    LOGGER.error("合并 {} 预同步接收失败", merge.id, error);
                    progress(conn, merge, "failed", false);
                } finally {
                    if (!handedOff) {
                        channel.close();
                        terminated.run();
                    }
                    synchronized (MergeClient.class) {
                        if (active == merge) GroupHost.setPresyncHandler(null);
                    }
                }
            });
        });
    }

    private static synchronized void handleAbort(ControlMessage msg) {
        ActiveMerge merge = matching(msg);
        if (merge == null || merge.commitReceived) return;
        merge.cancel(true);
        GroupHost.setPresyncHandler(null);
        active = null;
        if (JsonUtil.getBoolean(msg.json(), "contactEnded", false) && (merge.yielding || merge.receiving))
            WorkerProcess.wakeBlockedClaims(merge.yielding ? merge.target : merge.source);
        SwitchTelemetry.finish("merge_aborted");
    }

    private static synchronized void handleCommit(ControlConnection conn, ControlMessage msg) {
        ActiveMerge merge = matching(msg);
        if (merge == null || merge.aborted.get() || merge.commitReceived) return;
        UUID group = uuid(msg.json(), "groupId"), primary = uuid(msg.json(), "primaryClientId");
        if (!merge.target.equals(group) || !merge.target.equals(primary)) return;
        merge.detachedLogin = JsonUtil.getBoolean(msg.json(), "detachedLogin", false);
        merge.reportDeparture = !merge.yielding && !merge.receiving
                && JsonUtil.getBoolean(msg.json(), "reportDeparture", false);
        merge.commitReceived = true;
        SwitchTelemetry.mark("ownership_committed");
        if (merge.yielding) {
            try {
                // COMMIT 才是写权限终止点。不能等成员排空，更不能等 SERVER_STOPPED
                // 才终结旧 claim：Saving worlds 正在依赖这些加载 future 收束。
                WorkerProcess.retireAfterTransfer(conn, merge.source, merge.id).whenComplete((ignored, error) -> {
                    if (error != null) {
                        merge.committed.completeExceptionally(error);
                        LOGGER.error("合并提交后旧计算进程退休失败，保持冻结", error);
                    } else merge.committed.complete(null);
                });
            } catch (RuntimeException retirementFailure) {
                merge.committed.completeExceptionally(retirementFailure);
                LOGGER.error("合并 {} 已提交，但旧运行时退休失败；保持冻结避免旧主继续写入",
                        merge.id, retirementFailure);
                return;
            }
        }
        if (!merge.yielding && !merge.receiving) merge.committed.complete(null);
        if (merge.receiving) {
            NodeContext.get().setGroupId(group);
            GroupHost.setPresyncHandler(null);
            // 新主先原子发布已提交的继承清单，再放行区块读取与迁移成员登录。
            try {
                WorkerProcess.commitPresync(merge.id, msg.json().getAsJsonArray("inheritedChunks"),
                                msg.json().getAsJsonArray("inheritedClaims"),
                                JsonUtil.getString(msg.json(), "tailDigest", ""))
                        .whenComplete((ignored, error) -> {
                            synchronized (MergeClient.class) {
                                if (active != merge) return;
                                if (error != null) {
                                    merge.committed.completeExceptionally(error);
                                    LOGGER.error("合并 {} 已提交但发布继承数据失败，保持加载和登录门禁", merge.id, error);
                                    return;
                                }
                                merge.committed.complete(null);
                                WorkerProcess.wakeBlockedClaims(merge.source);
                                SwitchTelemetry.finish("merge_received");
                                clearIfCurrent(merge);
                            }
                        });
            } catch (RuntimeException error) {
                merge.committed.completeExceptionally(error);
                LOGGER.error("合并 {} 无法发布继承数据，保持加载和登录门禁", merge.id, error);
            }
        } else if (!merge.yielding) {
            NodeContext.get().setGroupId(group);
            NodeContext.get().setClientRole(ClientRole.SECONDARY);
            ThreadPools.startBlocking("merge-activate", () -> {
                try {
                    redirect(conn, merge);
                } catch (Exception error) {
                    LOGGER.error("合并 {} 已提交但成员重定向失败", merge.id, error);
                    failRedirect(conn, merge);
                }
            });
        }
    }

    private static void redirect(ControlConnection conn, ActiveMerge merge) throws Exception {
        SecondaryJoiner.activateTracked(Minecraft.getInstance(), conn, merge.target, merge.tunnel,
                () -> active == merge && !merge.aborted.get(), (port, oldGroupClosed) -> {
                    merge.redirectConnection = conn;
                    merge.landing.listen(port);
                    // 只为确实离开原组的副端提前报告。重试隧道不代表刚刚关闭了原组连接。
                    // 该通知只准许旧主开始停服，不能消费 landing 或提前结束本次事务。
                    if (oldGroupClosed && merge.reportDeparture && !merge.retried && active == merge
                            && merge.commitReceived && !merge.aborted.get()) {
                        progress(conn, merge, "source_left", true);
                    }
                });
    }

    /** 只有当前事务预建的监听端口能登记登录。旧连接的断开/新连接的启动均不代表落地。 */
    public static void joined(int port) {
        ActiveMerge merge = active;
        if (merge != null) merge.landing.joined(port);
    }

    /** 渲染线程检查。进入新世界且脚下已有地形后才允许中心回收事务、发起下一次合并。 */
    public static void tickRedirect(Minecraft client) {
        ActiveMerge merge = active;
        if (merge == null || merge.redirectConnection == null) return;
        ControlConnection conn = merge.redirectConnection;
        if (!WorldSession.isCurrentConnection(conn)) return;
        if (client.screen instanceof net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen
                || client.screen instanceof net.minecraft.client.gui.screens.TitleScreen) {
            WorldSession.teardownSession(conn);
            return;
        }
        if (merge.landing.expired(System.nanoTime())) {
            failRedirect(conn, merge);
            return;
        }
        if (!merge.landing.pending()) return;
        var server = client.getCurrentServer();
        int port = server == null ? 0 : WorldSwitcher.matchingTunnelPort(server);
        // 中心从本次耐久检查点确认的离世玩家没有旧坐标地形。等匹配隧道 JOIN 即可释放合并，
        // 否则若落点还需与第三组合并，等待脚下地形和等待上一笔合并结束会互相阻塞。
        boolean ready = client.level != null && client.player != null
                && client.getConnection() != null && client.getConnection().getConnection().isConnected()
                && (merge.detachedLogin || (client.screen == null && WorldSwitcher.hasPlayerChunk(client.player)));
        if (merge.landing.confirm(port, ready)) {
            clearIfCurrent(merge);
            progress(conn, merge, "redirected", true);
            SwitchTelemetry.finish(merge.detachedLogin ? "joined_pending_respawn" : "playable");
        } else if (client.screen instanceof net.minecraft.client.gui.screens.DisconnectedScreen screen) {
            // 已提交的合并不能回滚旧写权。仅为仍停留在该失败页的玩家重建一次游戏隧道。
            merge.landing.cancel();
            if (merge.retried) {
                failRedirect(conn, merge);
                return;
            }
            merge.retried = true;
            ThreadPools.startBlocking("merge-reconnect", () -> {
                try {
                    merge.tunnel.close();
                    PreparedTunnel next = SecondaryJoiner.prepare(conn, merge.target, merge.id);
                    client.execute(() -> {
                        if (active != merge || client.screen != screen || !WorldSession.isCurrentConnection(conn)) {
                            next.close();
                            if (active == merge) WorldSession.teardownSession(conn);
                            return;
                        }
                        merge.tunnel = next;
                        try {
                            redirect(conn, merge);
                        } catch (Exception failure) {
                            failRedirect(conn, merge);
                        }
                    });
                } catch (Exception failure) {
                    LOGGER.warn("合并 {} 已提交，重建目标隧道失败", merge.id, failure);
                    client.execute(() -> {
                        if (client.screen == screen) failRedirect(conn, merge);
                        else if (active == merge) WorldSession.teardownSession(conn);
                    });
                }
            });
        }
    }

    private static void failRedirect(ControlConnection conn, ActiveMerge merge) {
        Minecraft.getInstance().execute(() -> {
            if (active != merge || !WorldSession.isCurrentConnection(conn)) return;
            SwitchTelemetry.finish("redirect_failed");
            // 权威交接已提交，旧组场景即便还可见也必须退出，不能继续停留或回滚。
            WorldSession.committedRedirectFailed(conn, merge.id);
        });
    }

    private static synchronized void clearIfCurrent(ActiveMerge merge) {
        if (active == merge) active = null;
    }

    private static ActiveMerge matching(ControlMessage msg) {
        ActiveMerge merge = active;
        return merge != null && merge.id.equals(uuid(msg.json(), "mergeId")) ? merge : null;
    }

    private static UUID uuid(JsonObject json, String field) {
        try { return UUID.fromString(JsonUtil.getString(json, field, "")); }
        catch (IllegalArgumentException error) { return null; }
    }

    private static void progress(ControlConnection conn, ActiveMerge merge, String phase, boolean success) {
        if (!WorldSession.isCurrentConnection(conn)) return;
        JsonObject report = new JsonObject();
        report.addProperty("mergeId", merge.id.toString());
        report.addProperty("phase", phase);
        report.addProperty("success", success);
        if ("transport_ready".equals(phase) && (merge.yielding || merge.receiving)) {
            report.addProperty("recheckContact", true);
            report.addProperty("boundarySync", true);
        }
        if (merge.proof != null) {
            report.addProperty("tailDigest", merge.proof.tailDigest());
            if (merge.yielding) report.addProperty("checkpointChunks", merge.proof.checkpointChunks());
        }
        // 这些值来自计算进程实际应用并获得中心ACK的RPC结果；环境缓存版本或本地下载
        // 完成不构成迁移屏障。版本仅证明元数据，区块/玩家尾部仍由既有预同步屏障负责。
        if (merge.yielding || merge.receiving) {
            report.addProperty("metadataVersion", WorkerProcess.metadataVersion());
            report.addProperty("metadataTerm", WorkerProcess.metadataTerm());
        }
        conn.send(ControlMessage.of(MessageType.MERGE_PROGRESS, report));
    }
}
