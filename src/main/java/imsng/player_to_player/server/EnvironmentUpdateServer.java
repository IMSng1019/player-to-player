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
import imsng.player_to_player.util.Sha256;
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
    private final List<String> dynamicPaths;
    private final List<String> centerPaths;
    private final List<String> uploadPaths;
    private final WorldDataEndpoint documents;
    private final SavedDataFragments fragments;
    private volatile boolean closed;
    private volatile String lastRuntimeHash = "";

    private EnvironmentUpdateServer(HandlerRegistry handlers, EnvironmentSnapshotManager snapshots,
                                    Path source, GroupTable groups, GlobalConfig config, String worldPath,
                                    WorldDataEndpoint documents) {
        this.documents = documents;
        // 与下行清单使用同一份排除规则，不能因为允许整个 config 树又重新放开管理员排除的子树。
        // 快照管理器还包含自定义世界路径的完整排除表，不能只读取总配置中的手动排除项。
        var policy = snapshots.pathPolicy();
        List<String> paths = normalized(config.environmentUploadPaths, policy);
        uploadPaths = paths;
        centerPaths = normalized(config.environmentDynamicPaths, policy);
        dynamicPaths = java.util.stream.Stream.concat(paths.stream(), centerPaths.stream()).distinct().toList();
        var writers = new EnvironmentWriters(normalized(config.environmentSingleWriterPaths, policy));
        int maximum = Math.max(1, Math.min(EnvironmentUploadBatch.MAX_BYTES, config.environmentUploadMaxBytes));
        int maximumDocument = Math.max(maximum,
                Math.min(EnvironmentUploadBatch.MAX_DOCUMENT, config.environmentUploadMaxBytes));
        fragments = maximumDocument > maximum ? new SavedDataFragments() : null;
        handlers.on(MessageType.ENV_CHANGED, (connection, request) -> {
            // 动态数据必须能看到刚收到 ACK 的修改；普通轮询不等待磁盘构建。
            if ("saved_data".equals(JsonUtil.getString(request.json(), "action", ""))) {
                // 只有当前主端准备计算服时才提前发布。普通下载、预检和中转轮询仍共用原防抖。
                var publication = groups.primaryAuthority(connection.peerId()).getAsBoolean()
                        ? snapshots.publishedForTakeover() : snapshots.publishedAfterUpdates();
                publication.whenComplete((snapshot, failure) -> {
                    if (failure == null && snapshot != null) sendLatest(connection, request);
                    else connection.send(request.reply(MessageType.ERROR, new JsonObject(), null));
                });
            } else sendLatest(connection, request);
        });
        handlers.on(MessageType.ENV_UPLOAD, (connection, request) -> {
            // 未协商的请求必须明确拒绝，不能误当成同一连接上的普通文件上传。
            if ("shared_documents".equals(JsonUtil.getString(request.json(), "action", ""))) {
                if (closed || documents == null) WorldDataEndpoint.reject(connection, request, "not_enabled");
                else documents.receive(connection, request);
                return;
            }
            UUID client = connection.peerId();
            // 排队之前捕获这一代组，避免旧写入在同 UUID 再次晋升时变成合法请求。
            var authority = client == null ? (java.util.function.BooleanSupplier) () -> false
                    : groups.primaryAuthority(client);
            ThreadPools.io().execute(() -> {
                JsonObject reply = new JsonObject();
                var installations = new java.util.ArrayList<java.util.concurrent.CompletableFuture<Void>>();
                String merge = JsonUtil.getString(request.json(), "mergeId", "");
                boolean tail = !merge.isEmpty();
                java.util.function.BooleanSupplier authorized = () -> !closed && (tail
                        ? groups.environmentTails.permit(connection, merge) : authority.getAsBoolean());
                String action = JsonUtil.getString(request.json(), "action", "");
                SavedDataFragments.Complete complete = null;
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
                                // 只下发允许树内部还需要剪枝的条目，避免泄露无关管理目录名。
                                JsonArray excluded = new JsonArray();
                                policy.exclusions().stream().filter(path -> paths.stream().anyMatch(prefix ->
                                        path.startsWith(prefix.toLowerCase(java.util.Locale.ROOT) + "/")))
                                        .forEach(excluded::add);
                                reply.add("excludedPaths", excluded);
                                reply.addProperty("maxBytes", maximum);
                                if (fragments != null) reply.addProperty("maxDocumentBytes", maximumDocument);
                                reply.addProperty("batch", true);
                                reply.addProperty("status", "policy");
                            }
                            return true;
                        })) reply.addProperty("status", "stale_session");
                    } else {
                        final List<EnvironmentUploadBatch.Change> changes;
                        if ("document_part".equals(action)) {
                            String path = JsonUtil.getString(request.json(), "path", "");
                            if (fragments == null || !policy.includes(path) || !EnvironmentUploadStore.allowed(path, paths)
                                    || !snapshots.allowsUpload(path) || !WorldSavedData.isManaged(path, worldPath)
                                    || !HelloHandler.withCurrentSession(connection, authorized))
                                throw new IllegalArgumentException("未授权的存档片段");
                            complete = fragments.receive(connection, request, maximumDocument, authorized, reply);
                            if (complete == null) {
                                connection.send(request.reply(MessageType.ENV_UPLOAD_RESULT, reply, null));
                                return;
                            }
                            changes = List.of(complete.verified());
                        } else {
                            if (!action.isEmpty()) throw new IllegalArgumentException("未识别的环境上传动作");
                            changes = EnvironmentUploadBatch.decode(request, maximum);
                        }
                        // 等待上一轮构建时不持有 HELLO 会话锁；批内所有变更处理完才允许生成快照。
                        snapshots.applyFileBatch(changed -> {
                            JsonArray statuses = new JsonArray();
                            boolean current = HelloHandler.withCurrentSession(connection, () -> {
                                for (var file : changes) {
                                    String path = file.path();
                                    String status;
                                    if (!policy.includes(path) || !EnvironmentUploadStore.allowed(path, paths)
                                            || !snapshots.allowsUpload(path)
                                            || !(EnvironmentRuntimeIdentity.isRuntimePath(path, worldPath)
                                            || WorldSavedData.isManaged(path, worldPath))) {
                                        status = "forbidden";
                                    } else if (!authorized.getAsBoolean()) {
                                        status = "not_primary";
                                    } else {
                                        if (tail) {
                                            String signature = Sha256.hex(path + "\n" + file.base() + "\n"
                                                    + (file.bytes() == null ? "delete" : Sha256.hex(file.bytes())));
                                            status = groups.environmentTails.apply(connection, merge, path, signature,
                                                    () -> writers.write(path, client, authority, true,
                                                            () -> install(source, paths, file, installations)));
                                        } else {
                                            status = writers.write(path, client, authority, false,
                                                    () -> install(source, paths, file, installations));
                                        }
                                        if (documents != null && !tail && status.equals("conflict")
                                                && WorldSavedData.isManaged(path, worldPath)
                                                && EnvironmentUploadStore.sameContent(source, path, file.bytes()))
                                            status = "unchanged";
                                        if (status.equals("applied")) changed.add(path);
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
                } finally {
                    if (complete != null) complete.close();
                }
                // 此处已释放会话及快照批锁。只有运行对象完成更新或已安全隔离，才交付文件回执。
                java.util.concurrent.CompletableFuture.allOf(installations.toArray(java.util.concurrent.CompletableFuture[]::new))
                        .thenRun(() -> connection.send(request.reply(MessageType.ENV_UPLOAD_RESULT, reply, null)));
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

    private static List<String> normalized(List<String> paths, EnvironmentPathPolicy policy) {
        if (paths == null) return List.of();
        return paths.stream().filter(java.util.Objects::nonNull).map(policy::normalize)
                .filter(policy::includes).filter(path -> EnvironmentUploadStore.allowed(path, List.of(path)))
                .distinct().toList();
    }

    private static String install(Path source, List<String> paths, EnvironmentUploadBatch.Change file,
                                  List<java.util.concurrent.CompletableFuture<Void>> installations) {
        if (!EnvironmentUploadStore.completeCompressed(file.path(), file.bytes())) return "forbidden";
        return imsng.player_to_player.saveddata.SavedDataBarrier.commit(source.resolve(file.path()), file.bytes(),
                () -> store(source, paths, file), installations);
    }

    private static String store(Path source, List<String> paths, EnvironmentUploadBatch.Change file) {
        try {
            return EnvironmentUploadStore.apply(source, paths, file.path(), file.base(), file.bytes());
        } catch (java.io.IOException failure) {
            LOGGER.warn("环境配置更新失败: {}", file.path(), failure);
            return "failed";
        }
    }

    private void sendLatest(ControlConnection connection, ControlMessage request) {
        var info = EnvironmentPreflightServer.latestInfo();
        if (!closed && info != null) {
            var json = info.toJson();
            if ("saved_data".equals(JsonUtil.getString(request.json(), "action", ""))) {
                var dynamic = new JsonArray();
                dynamicPaths.forEach(dynamic::add);
                json.add("dynamicPaths", dynamic);
                if (documents != null) documents.advertise(connection, json);
                // 旧端只认识 dynamicPaths。新端能区分中心维护的只读数据和显式允许回传的嵌套子树。
                if (!centerPaths.isEmpty()) {
                    json.add("centerDataPaths", JsonUtil.GSON.toJsonTree(centerPaths));
                    json.add("writableDataPaths", JsonUtil.GSON.toJsonTree(uploadPaths));
                }
            }
            connection.send(request.reply(MessageType.ENV_CHANGED, json, null));
        }
    }

    public static EnvironmentUpdateServer register(HandlerRegistry handlers, EnvironmentSnapshotManager snapshots,
                                                   Path root, GroupTable groups, GlobalConfig config, String worldPath) {
        return new EnvironmentUpdateServer(handlers, snapshots, root, groups, config, worldPath, null);
    }

    static EnvironmentUpdateServer register(HandlerRegistry handlers, EnvironmentSnapshotManager snapshots,
                                            Path root, GroupTable groups, GlobalConfig config, String worldPath,
                                            WorldDataEndpoint documents) {
        return new EnvironmentUpdateServer(handlers, snapshots, root, groups, config, worldPath, documents);
    }

    @Override public void close() {
        closed = true;
        try { subscription.close(); }
        catch (Exception failure) { LOGGER.warn("环境更新监听关闭失败", failure); }
        if (fragments != null) fragments.close();
        if (documents != null) documents.close();
    }
}
