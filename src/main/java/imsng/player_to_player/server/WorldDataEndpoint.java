package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.metadata.MetadataLineage;
import imsng.player_to_player.metadata.MetadataService;
import imsng.player_to_player.metadata.MetadataSnapshot;
import imsng.player_to_player.metadata.MetadataWire;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.saveddata.WorldDataServer;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 仅供已启用共享的 v15 计算实例。复用既有环境连接，不向未协商的实例推送任何新消息。
 * 会话标识只用于阻止跨次启动复用游标；实际权限始终来自当前控制连接、组代次、世界实例和任期。
 */
final class WorldDataEndpoint implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/world-documents");
    private final MinecraftServer server;
    private final GroupTable groups;
    private final ChunkRegistry registry;
    private final String world;
    private final MetadataLineage lineage;
    private final WorldDataServer documents;
    private final UUID id = UUID.randomUUID();
    private volatile boolean closed;

    WorldDataEndpoint(MinecraftServer server, GroupTable groups, ChunkRegistry registry,
                      EnvironmentSnapshotManager snapshots, String path, MetadataSnapshot identity) {
        this.server = server;
        this.groups = groups;
        this.registry = registry;
        world = identity.worldId();
        lineage = identity.lineage();
        try { documents = new WorldDataServer(server, snapshots, path); }
        catch (IOException error) { throw new IllegalStateException("无法初始化共享世界文档", error); }
    }

    void advertise(ControlConnection connection, JsonObject response) {
        if (!closed && groups.primaryAuthority(connection.peerId()).getAsBoolean())
            response.addProperty("worldDocuments", id.toString());
    }

    void receive(ControlConnection connection, ControlMessage request) {
        UUID primary = connection.peerId();
        var authority = groups.primaryAuthority(primary);
        var header = request.json();
        long term = JsonUtil.getLong(header, "term", -1);
        if (closed || !authority.getAsBoolean() || !world.equals(JsonUtil.getString(header, "worldId", ""))
                || !id.toString().equals(JsonUtil.getString(header, "service", "")) || !lineage.matches(header)
                || header.has("path") || header.has("files") || header.has("mergeId")) {
            reject(connection, request, "forbidden");
            return;
        }
        // 在 IO 池完成有界解压；只把经过完整身份校验的请求交给所属服务器线程。
        ThreadPools.io().execute(() -> {
            try {
                var body = MetadataWire.decode(request.binary());
                server.execute(() -> {
                    try {
                        boolean accepted = HelloHandler.withCurrentSession(connection, () -> {
                            if (closed || !MetadataService.isAuthorityActive(server) || MetadataService.term() != term)
                                return false;
                            boolean tail = JsonUtil.getBoolean(header, "tail", false);
                            if ((registry.isExitFrozen(primary) && !tail) || (tail && body.getBoolean("allocate")))
                                return false;
                            CompletableFuture<byte[]> result;
                            try {
                                result = groups.commitAsPrimary(authority, () -> documents.exchange(primary, body));
                            } catch (Exception failure) {
                                LOGGER.warn("拒绝世界文档提交: {}", failure.toString());
                                return false;
                            }
                            result.whenComplete((payload, failure) -> {
                                if (failure != null || closed) {
                                    if (failure != null) LOGGER.warn("共享文档写盘失败，保留计算端待提交状态", failure);
                                    reject(connection, request, "storage_failed");
                                    return;
                                }
                                var response = new JsonObject();
                                response.addProperty("status", "shared_documents");
                                response.addProperty("service", id.toString());
                                response.addProperty("term", term);
                                lineage.putInto(response);
                                connection.send(request.reply(MessageType.ENV_UPLOAD_RESULT, response, payload));
                            });
                            return true;
                        });
                        if (!accepted) reject(connection, request, "stale_or_invalid");
                    } catch (RuntimeException failure) {
                        LOGGER.warn("共享文档处理失败", failure);
                        reject(connection, request, "failed");
                    }
                });
            } catch (IOException | RuntimeException failure) {
                reject(connection, request, "invalid_document");
            }
        });
    }

    static void reject(ControlConnection connection, ControlMessage request, String code) {
        var reply = new JsonObject();
        reply.addProperty("status", "forbidden");
        reply.addProperty("code", code);
        connection.send(request.reply(MessageType.ENV_UPLOAD_RESULT, reply, null));
    }

    @Override public void close() {
        closed = true;
        documents.close();
    }
}
