package imsng.player_to_player.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentRuntimeIdentity;
import imsng.player_to_player.env.EnvironmentPathPolicy;
import imsng.player_to_player.env.EnvironmentUploadBatch;
import imsng.player_to_player.env.WorldSavedData;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.env.EnvironmentUploadStore;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.file.Path;
import java.util.List;
import java.util.HashSet;
import java.util.UUID;

/** 服务端环境版本通知与主客户端配置回传；所有磁盘工作在后台执行。 */
public final class EnvironmentUpdateServer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env-update");
    private final AutoCloseable subscription;
    private volatile boolean closed;
    private volatile String lastRuntimeHash = "";

    private EnvironmentUpdateServer(HandlerRegistry handlers, EnvironmentSnapshotManager snapshots,
                                    Path source, GroupTable groups, GlobalConfig config, String worldPath) {
        // 与下行清单使用同一份排除规则，不能因为允许整个 config 树又重新放开管理员排除的子树。
        var policy = EnvironmentPathPolicy.create(config.nonEnvironmentPaths);
        List<String> paths = config.environmentUploadPaths == null ? List.of()
                : config.environmentUploadPaths.stream().filter(java.util.Objects::nonNull)
                    .map(policy::normalize).filter(policy::includes).distinct().toList();
        int maximum = Math.max(1, Math.min(EnvironmentUploadBatch.MAX_BYTES, config.environmentUploadMaxBytes));
        handlers.on(MessageType.ENV_CHANGED, (connection, request) -> {
            // 动态数据必须能看到刚收到 ACK 的修改；普通轮询不等待磁盘构建。
            if ("saved_data".equals(JsonUtil.getString(request.json(), "action", ""))) {
                snapshots.publishedAfterUpdates().whenComplete((snapshot, failure) -> {
                    if (failure == null && snapshot != null) sendLatest(connection, request);
                    else connection.send(request.reply(MessageType.ERROR, new JsonObject(), null));
                });
            } else sendLatest(connection, request);
        });
        handlers.on(MessageType.ENV_UPLOAD, (connection, request) -> {
            UUID client = connection.peerId();
            // 排队之前捕获这一代组，避免旧写入在同 UUID 再次晋升时变成合法请求。
            var authority = client == null ? (java.util.function.BooleanSupplier) () -> false
                    : groups.primaryAuthority(client);
            ThreadPools.io().execute(() -> {
                JsonObject reply = new JsonObject();
                String merge = JsonUtil.getString(request.json(), "mergeId", "");
                boolean tail = !merge.isEmpty();
                java.util.function.BooleanSupplier authorized = () -> !closed && (tail
                        ? groups.environmentTails.permit(connection, merge, null) : authority.getAsBoolean());
                String action = JsonUtil.getString(request.json(), "action", "");
                try {
                    if (!authorized.getAsBoolean()) {
                        reply.addProperty("status", "not_primary");
                    } else if (action.equals("policy") || action.equals("finish")) {
                        if (!HelloHandler.withCurrentSession(connection, () -> {
                            if (!authorized.getAsBoolean()) return false;
                            if (action.equals("finish")) {
                                groups.environmentTails.finish(connection, merge);
                                reply.addProperty("status", "finished");
                            } else {
                                JsonArray allowed = new JsonArray();
                                paths.forEach(allowed::add);
                                reply.add("allowedPaths", allowed);
                                reply.addProperty("maxBytes", maximum);
                                reply.addProperty("batch", true);
                                reply.addProperty("status", "policy");
                            }
                            return true;
                        })) reply.addProperty("status", "stale_session");
                    } else {
                        var changes = EnvironmentUploadBatch.decode(request, maximum);
                        // 等待上一轮构建时不持有 HELLO 会话锁；批内所有变更处理完才允许生成快照。
                        snapshots.applyFileBatch(changed -> {
                            JsonArray statuses = new JsonArray();
                            boolean current = HelloHandler.withCurrentSession(connection, () -> {
                                for (var file : changes) {
                                    String path = file.path();
                                    String status;
                                    if (!policy.includes(path) || !EnvironmentUploadStore.allowed(path, paths)
                                            || !(EnvironmentRuntimeIdentity.isRuntimePath(path, worldPath)
                                            || WorldSavedData.isManaged(path, worldPath))) {
                                        status = "forbidden";
                                    } else if (!authorized.getAsBoolean() ||
                                            (tail && !groups.environmentTails.permit(connection, merge, path))) {
                                        status = "not_primary";
                                    } else {
                                        try {
                                            status = EnvironmentUploadStore.apply(source, paths, path, file.base(), file.bytes());
                                            if (status.equals("applied")) changed.add(path);
                                        } catch (java.io.IOException failure) {
                                            LOGGER.warn("环境配置更新失败: {}", path, failure);
                                            status = "failed";
                                        }
                                    }
                                    statuses.add(status);
                                }
                                return true;
                            });
                            if (!current) reply.addProperty("status", "stale_session");
                            else if (request.json().has("files")) {
                                reply.addProperty("status", "batch");
                                reply.add("results", statuses);
                            } else reply.add("status", statuses.get(0));
                        });
                    }
                } catch (IllegalArgumentException | ClassCastException invalid) {
                    reply.addProperty("status", "forbidden");
                } catch (Exception failure) {
                    if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                    LOGGER.warn("环境配置提交失败", failure);
                    reply.addProperty("status", "failed");
                }
                connection.send(request.reply(MessageType.ENV_UPLOAD_RESULT, reply, null));
            });
        });
        subscription = snapshots.onPublished(snapshot -> {
            var info = EnvironmentPreflightServer.latestInfo();
            if (closed || info == null || !info.ready() || info.runtimeHash().equals(lastRuntimeHash)) return;
            lastRuntimeHash = info.runtimeHash();
            HashSet<UUID> notified = new HashSet<>();
            for (UUID group : groups.primariesSnapshot().keySet()) {
                for (UUID client : groups.membersOf(group)) {
                    ControlConnection connection = HelloHandler.connectionOf(client);
                    if (notified.add(client) && connection != null && connection.isOpen()) {
                        connection.send(ControlMessage.of(MessageType.ENV_CHANGED, info.toJson()));
                    }
                }
            }
        });
    }

    private void sendLatest(ControlConnection connection, ControlMessage request) {
        var info = EnvironmentPreflightServer.latestInfo();
        if (!closed && info != null) connection.send(request.reply(MessageType.ENV_CHANGED, info.toJson(), null));
    }

    public static EnvironmentUpdateServer register(HandlerRegistry handlers, EnvironmentSnapshotManager snapshots,
                                                   Path root, GroupTable groups, GlobalConfig config, String worldPath) {
        return new EnvironmentUpdateServer(handlers, snapshots, root, groups, config, worldPath);
    }

    @Override public void close() {
        closed = true;
        try { subscription.close(); }
        catch (Exception failure) { LOGGER.warn("环境更新监听关闭失败", failure); }
    }
}
