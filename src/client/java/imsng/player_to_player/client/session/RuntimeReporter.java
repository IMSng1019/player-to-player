package imsng.player_to_player.client.session;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.core.ClientRole;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.p2p.P2PSessions;
import imsng.player_to_player.runtime.WorkerProcess;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 每个正式中心会话单独计时，最多有一条在途采样。渲染线程只决定本轮是否到期，
 * 物理内存和网络状态在后台采集，不在每帧查询系统。断开后迟到的 ACK 仅更新旧实例。
 */
final class RuntimeReporter {
    private final ControlConnection connection;
    private final AtomicBoolean pending = new AtomicBoolean();
    private long nextReport;
    private volatile int rttMillis = -1;

    RuntimeReporter(ControlConnection connection) {
        this.connection = connection;
    }

    void tick() {
        long now = System.nanoTime();
        if (now - nextReport < 0 && nextReport != 0) return;
        NodeContext context = NodeContext.get();
        UUID group = context.groupId();
        UUID player = context.clientId();
        ClientRole role = context.clientRole();
        if (player == null || group == null || role == ClientRole.UNASSIGNED || context.computeScore() == null
                || !WorldSession.isCurrentConnection(connection) || !pending.compareAndSet(false, true)) return;
        nextReport = now + TimeUnit.SECONDS.toNanos(5);
        ThreadPools.io().execute(() -> {
            try {
                var score = context.computeScore().withCurrentMemory();
                var paths = P2PSessions.activePaths(connection);
                var worker = WorkerProcess.connection() == connection ? WorkerProcess.sample() : null;
                boolean secondary = role == ClientRole.SECONDARY;
                var mirror = WorkerProcess.standby(connection);
                boolean replication = mirror != null && (secondary ? context.config().standbyCacheMiB > 0
                        : context.config().standbyUploadKiBPerSecond > 0);
                var replicas = secondary && mirror != null ? mirror.replicaFor(group) : null;
                var load = new RuntimeLoad(worker == null ? -1 : worker.tickMicros(),
                        worker == null ? 0 : worker.pendingChunks(), rttMillis, paths.direct(), paths.relayed(),
                        secondary && WorkerProcess.hasPrewarm(connection), group,
                        secondary && WorldSession.recoveryReady(connection, group),
                        worker != null && worker.frozen(), replicas == null ? 0 : replicas.chunks(),
                        replicas == null ? 0 : replicas.bytes(), replication, worker == null ? java.util.List.of() : worker.writes());
                if (secondary && mirror != null) load = load.withPoint(mirror.reportFor(group));
                JsonObject json = score.toJson();
                json.addProperty("clientId", player.toString());
                json.add("load", load.toJson());
                if (!WorldSession.isCurrentConnection(connection) || !group.equals(context.groupId())
                        || role != context.clientRole()) {
                    pending.set(false);
                    return;
                }
                long sent = System.nanoTime();
                connection.request(ControlMessage.of(MessageType.COMPUTE_REPORT, json))
                        .whenComplete((reply, failure) -> {
                            if (failure == null && reply != null && reply.type() == MessageType.COMPUTE_REPORT
                                    && JsonUtil.getBoolean(reply.json(), "accepted", false)) {
                                int elapsed = (int) Math.min(60_000, (System.nanoTime() - sent) / 1_000_000);
                                rttMillis = rttMillis < 0 ? elapsed : (3 * rttMillis + elapsed) / 4;
                            } else rttMillis = -1;
                            pending.set(false);
                            if (mirror != null && WorldSession.isCurrentConnection(connection)
                                    && group.equals(context.groupId()) && role == context.clientRole()) {
                                boolean assigned = replication && failure == null && reply != null
                                        && reply.type() == MessageType.COMPUTE_REPORT
                                        && reply.json().has("standby") && reply.json().get("standby").isJsonObject();
                                mirror.plan(group, secondary, assigned ? reply.json().getAsJsonObject("standby") : null);
                            }
                        });
            } catch (RuntimeException error) {
                pending.set(false);
                LoggerFactory.getLogger("player_to_player/compute").debug("运行状态采样失败", error);
            }
        });
    }
}
