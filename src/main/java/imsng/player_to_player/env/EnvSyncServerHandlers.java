package imsng.player_to_player.env;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 环境同步 —— 服务端侧消息处理器（Phase 1 仅挂接在服务端；规范允许中转服务端也
 * 承担环境分发 —— "同时可以给主客户端和副客户端分发模组文件以及配置文件（同步环境文件）"，
 * 该能力划入 Phase 2，届时复用本类挂到中转端的控制端口上，见 ProxyServerService）。
 * <p>
 * 规范出处：服务端"负责给主客户端和副客户端分发模组文件以及配置文件使其环境相同"。
 * 处理三类请求：
 * <ul>
 *   <li>{@link MessageType#ENV_MANIFEST_REQUEST}：按请求方目标端过滤 mods/ 下
 *       不适用前缀的条目后回 {@link MessageType#ENV_MANIFEST}；</li>
 *   <li>{@link MessageType#ENV_FILE_REQUEST}：分块下发文件内容
 *       （块大小 {@link GlobalConfig#envFileChunkBytes}）；</li>
 *   <li>{@link MessageType#MOD_LIST_REQUEST}：mods/ 目录清单 + 前缀解析结果。</li>
 * </ul>
 * <b>一致性与安全</b>：清单响应携带 {@code snapshotId}，后续每个文件请求必须指定
 * 同一 ID；文件内容只从该不可变快照的内容寻址 Blob 读取。路径仍以快照清单为白名单，
 * 请求方无法借相对路径访问源目录中的任意文件。
 * <p>
 * <b>线程</b>：handle 运行在 Netty 事件循环，磁盘读一律转 {@link ThreadPools#io()}。
 */
public final class EnvSyncServerHandlers {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env");

    /** mods 目录在环境清单中的相对路径前缀（前缀过滤只作用于该目录下的条目）。 */
    private static final String MODS_PREFIX = "mods/";

    private EnvSyncServerHandlers() {
    }

    /**
     * 注册全部环境同步处理器。
     *
     * @param reg        消息路由注册表（ControlServer）
     * @param snapshots 不可变环境快照管理器
     * @param config    总配置（分块大小等）
     */
    public static void register(HandlerRegistry reg, EnvironmentSnapshotManager snapshots,
                                GlobalConfig config) {
        register(reg, snapshots, config, id -> true);
    }

    /** 中转只转发当前上游明确确认的版本。即使文件仍在保留期内，缓存存在本身也不构成授权。 */
    public static void register(HandlerRegistry reg, EnvironmentSnapshotManager snapshots,
                                GlobalConfig config, Predicate<String> approved) {
        register(reg, snapshots, config, approved, null);
    }

    public static void register(HandlerRegistry reg, EnvironmentSnapshotManager snapshots, GlobalConfig config,
                                Predicate<String> approved, EnvironmentIdentity issuer) {
        var cache = new EnvironmentManifestPages.Cache();
        reg.on(MessageType.ENV_MANIFEST_REQUEST, (conn, msg) ->
                handleManifestRequest(conn, msg, snapshots, cache, approved, issuer));
        reg.on(MessageType.ENV_FILE_REQUEST, (conn, msg) ->
                handleFileRequest(conn, msg, snapshots, config, approved));
        reg.on(MessageType.MOD_LIST_REQUEST, (conn, msg) ->
                handleModListRequest(conn, msg, snapshots, approved));
    }

    // ------------------------------------------------------------ ENV_MANIFEST

    /**
     * ENV_MANIFEST_REQUEST（json: target, snapshotId, offset）→ ENV_MANIFEST。
     * 第一页可不指定快照，后续页必须用首个响应的 snapshotId。total 包含末级空目录。
     * <p>
     * 应答字段：
     * <ul>
     *   <li>{@code globalHash} —— 未过滤的原始全局哈希（服务端启动时算出的那一个，
     *       与 HELLO_ACK 中的 envHash 同源，客户端可先粗比对）；</li>
     *   <li>{@code filteredHash} —— 按 target 过滤 mods/ 后清单视图的全局哈希
     *       （客户端同步完成后本地环境应与它一致）；</li>
     *   <li>{@code manifest} —— 过滤后的清单 JSON。</li>
     * </ul>
     */
    private static void handleManifestRequest(ControlConnection conn, ControlMessage msg,
                                              EnvironmentSnapshotManager snapshots, EnvironmentManifestPages.Cache cache,
                                              Predicate<String> approved, EnvironmentIdentity issuer) {
        // 双角色以及预检后的正式同步必须能读取同一旧版本；不能无视请求 ID 回最新版。
        String requestedId = JsonUtil.getString(msg.json(), "snapshotId", "");
        EnvironmentSnapshot snapshot = requestedId.isBlank() ? snapshots.currentForDownload()
                : approved.test(requestedId) ? snapshots.find(requestedId) : null;
        if (snapshot == null || !approved.test(snapshot.snapshotId())) {
            conn.send(error(msg, requestedId.isBlank() ? "env_not_ready" : "snapshot_not_found",
                    requestedId.isBlank() ? "环境清单尚未就绪（扫描中或扫描失败）" : "环境快照不存在或已过期: " + requestedId));
            return;
        }
        String targetName = JsonUtil.getString(msg.json(), "target", "");
        ModPrefixResolver.Target target = parseTarget(targetName);
        if (!publicTarget(msg, target)) {
            conn.send(error(msg, "invalid_target", "不支持该环境角色"));
            return;
        }
        // 过滤要重建 TreeMap 并重算全局哈希，大清单下非零成本，转 io() 池执行
        ThreadPools.io().execute(() -> {
            try {
                int offset = msg.json().has("offset")
                        ? msg.json().get("offset").getAsBigDecimal().intValueExact() : 0;
                if (offset < 0 || (offset > 0 && requestedId.isBlank()))
                    throw new IOException("后续页必须指定原快照与有效偏移");
                JsonObject out = cache.get(snapshot, target).page(snapshot.snapshotId(), offset);
                // 首页面签名覆盖全量清单摘要。后续页必须通过同一 Reader 的版本、总数和摘要复验。
                if (offset == 0 && issuer != null) issuer.sign(out, target);
                conn.send(msg.reply(MessageType.ENV_MANIFEST, out, null));
            } catch (Exception e) {
                LOGGER.warn("处理 ENV_MANIFEST_REQUEST 失败", e);
                conn.send(error(msg, "manifest_failed", e.toString()));
            }
        });
    }

    /** 未指定目标供中转同步公开并集。缺失与格式错误严格区分，宿主角色只允许离线生成。 */
    private static boolean publicTarget(ControlMessage msg, ModPrefixResolver.Target target) {
        return !msg.json().has("target") || target == ModPrefixResolver.Target.PRIMARY_CLIENT
                || target == ModPrefixResolver.Target.SECONDARY_CLIENT;
    }

    // ------------------------------------------------------------ ENV_FILE

    /**
     * ENV_FILE_REQUEST（json: path, offset）→ ENV_FILE_DATA
     * （json: path, offset, total, last；binary: 文件内容块）。
     * <p>
     * 按 offset 读一块 {@link GlobalConfig#envFileChunkBytes}，客户端循环请求直到
     * last=true。无状态设计（每请求带 offset）：服务端不用维护每连接的传输会话，
     * 客户端断线重连后可从任意 offset 续传。
     */
    private static void handleFileRequest(ControlConnection conn, ControlMessage msg,
                                          EnvironmentSnapshotManager snapshots,
                                          GlobalConfig config, Predicate<String> approved) {
        String snapshotId = JsonUtil.getString(msg.json(), "snapshotId", "");
        String path = JsonUtil.getString(msg.json(), "path", "");
        long offset = JsonUtil.getLong(msg.json(), "offset", -1L);

        if (snapshotId.isBlank()) {
            conn.send(error(msg, "invalid_snapshot", "缺少 snapshotId"));
            return;
        }
        EnvironmentSnapshot snapshot = approved.test(snapshotId) ? snapshots.find(snapshotId) : null;
        if (snapshot == null) {
            conn.send(error(msg, "snapshot_not_found", "环境快照不存在或已过期: " + snapshotId));
            return;
        }
        EnvironmentManifest.Entry entry;
        try {
            if (!snapshot.publicPath(path)) throw new IOException("路径未公开");
            entry = snapshots.entry(snapshot, path);
        } catch (IOException e) {
            conn.send(error(msg, "not_in_manifest", "路径不在环境清单中: " + path));
            return;
        }
        if (offset < 0 || offset > entry.size()) {
            conn.send(error(msg, "invalid_offset", "offset 非法: " + offset));
            return;
        }

        // 磁盘读转 io() 池，绝不占用 Netty 事件循环
        ThreadPools.io().execute(() -> {
            try {
                int chunkBytes = Math.max(1, config.envFileChunkBytes);
                if (!approved.test(snapshotId)) {
                    conn.send(error(msg, "snapshot_not_found", "该环境版本已停用"));
                    return;
                }
                byte[] chunk = snapshots.readChunk(snapshot, path, offset, chunkBytes);
                boolean last = offset + chunk.length >= entry.size();

                JsonObject out = new JsonObject();
                out.addProperty("snapshotId", snapshot.snapshotId());
                out.addProperty("path", path);
                out.addProperty("offset", offset);
                out.addProperty("total", entry.size());
                out.addProperty("last", last);
                conn.send(msg.reply(MessageType.ENV_FILE_DATA, out, chunk));
            } catch (IOException e) {
                LOGGER.warn("环境快照文件读取失败: {}@{}", snapshotId, path, e);
                snapshots.requestRefresh();
                conn.send(error(msg, "read_failed", e.toString()));
            }
        });
    }

    // ------------------------------------------------------------ MOD_LIST

    /**
     * MOD_LIST_REQUEST（json: target）→ MOD_LIST
     * （json: mods:[{file,sha256,size,targets:[..]}]）。
     * <p>
     * 列出清单中 mods/ 目录下适用于 target 的全部 mod 文件及其前缀解析结果；
     * 仅报告公开的实际角色，不返回宿主权限表或按文件名重复推断。
     */
    private static void handleModListRequest(ControlConnection conn, ControlMessage msg,
                                             EnvironmentSnapshotManager snapshots, Predicate<String> approved) {
        EnvironmentSnapshot snapshot = snapshots.current();
        if (snapshot == null || !approved.test(snapshot.snapshotId())) {
            conn.send(error(msg, "env_not_ready", "环境清单尚未就绪（扫描中或扫描失败）"));
            return;
        }
        String targetName = JsonUtil.getString(msg.json(), "target", "");
        ModPrefixResolver.Target target = parseTarget(targetName);
        if (!publicTarget(msg, target)) {
            conn.send(error(msg, "invalid_target", "不支持该环境角色"));
            return;
        }
        ThreadPools.io().execute(() -> {
            try {
                JsonArray mods = new JsonArray();
                var primary = snapshot.view(ModPrefixResolver.Target.PRIMARY_CLIENT).files();
                var render = snapshot.view(ModPrefixResolver.Target.SECONDARY_CLIENT).files();
                var current = snapshot.view(target);
                for (Map.Entry<String, EnvironmentManifest.Entry> e
                        : current.files().entrySet()) {
                    String path = e.getKey();
                    if (!path.startsWith(MODS_PREFIX)) {
                        continue;
                    }
                    String fileName = path.substring(path.lastIndexOf('/') + 1);
                    JsonObject mod = new JsonObject();
                    mod.addProperty("file", fileName);
                    mod.addProperty("sha256", e.getValue().sha256());
                    mod.addProperty("size", e.getValue().size());
                    JsonArray targets = new JsonArray();
                    if (primary.containsKey(path)) targets.add(ModPrefixResolver.Target.PRIMARY_CLIENT.name());
                    if (render.containsKey(path)) targets.add(ModPrefixResolver.Target.SECONDARY_CLIENT.name());
                    mod.add("targets", targets);
                    mods.add(mod);
                }
                JsonObject out = new JsonObject();
                out.add("mods", mods);
                conn.send(msg.reply(MessageType.MOD_LIST, out, null));
            } catch (Exception e) {
                LOGGER.warn("处理 MOD_LIST_REQUEST 失败", e);
                conn.send(error(msg, "mod_list_failed", e.toString()));
            }
        });
    }

    // ------------------------------------------------------------ 工具

    /** 解析目标端枚举名；未知/缺失返回 null（入站不可信数据，容忍未知枚举）。 */
    private static ModPrefixResolver.Target parseTarget(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return ModPrefixResolver.Target.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 构造保留 _rid 的 ERROR 应答（json: code, message），使请求方 future 能收到失败。 */
    private static ControlMessage error(ControlMessage request, String code, String message) {
        JsonObject out = new JsonObject();
        out.addProperty("code", code);
        out.addProperty("message", message);
        return request.reply(MessageType.ERROR, out, null);
    }
}
