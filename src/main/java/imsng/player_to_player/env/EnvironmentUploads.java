package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.env.EnvironmentManifest.Entry;
import imsng.player_to_player.env.EnvironmentUploadBatch.Change;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 每次登录持有一份不可变启动清单；每个独立计算进程只追踪自己确认过的修改。
 * 同一玩家合并后再分离会复用目录名，但文件已重新从原登录缓存安装。绝不能继承
 * 上一个 JVM 的上传基线，否则未变化的文件会被当作覆盖，新增文件则会被当作删除。
 */
public final class EnvironmentUploads {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env-upload");
    private final EnvironmentManifest installed;
    private final String world;
    private final Consumer<String> notice;
    private final Map<String, String> blocked = new HashMap<>();
    private Map<String, Entry> baseline;
    // 模组常用“删除旧文件，再写新文件”；轮询只提交连续两次看到的相同内容或删除。
    private Map<String, String> observed = new HashMap<>();
    private UUID generation;
    private List<String> allowed;
    private int maxBytes;
    private boolean batch;

    public EnvironmentUploads(EnvironmentManifest installed, String world, Consumer<String> notice) {
        this.installed = installed;
        this.world = EnvironmentRuntimeIdentity.normalizeWorldPath(world);
        this.notice = notice;
    }

    /** 仍在运行的同一进程可以采纳之前已经提交的确认，新的发送还须持有原连接与对应写权。 */
    public void flush(ControlConnection connection, UUID runtimeId, Path runtime, Path save,
                      UUID merge, BooleanSupplier current) throws Exception {
        flush(connection, runtimeId, runtime, save, merge, current, current);
    }

    /** 轮询、退出和退休收尾互斥。发送中若连接或角色变动，只有本次进程还可接收确认。 */
    public void poll(ControlConnection connection, UUID runtimeId, Path runtime, Path save,
                     BooleanSupplier sameWorker, BooleanSupplier canSend) throws Exception {
        collect(connection, runtimeId, runtime, save, null, sameWorker, canSend, false);
    }

    public void flush(ControlConnection connection, UUID runtimeId, Path runtime, Path save,
                      UUID merge, BooleanSupplier sameWorker, BooleanSupplier canSend) throws Exception {
        collect(connection, runtimeId, runtime, save, merge, sameWorker, canSend, true);
    }

    private synchronized void collect(ControlConnection connection, UUID runtimeId, Path runtime, Path save,
                                      UUID merge, BooleanSupplier sameWorker, BooleanSupplier canSend, boolean stopped) throws Exception {
        BooleanSupplier current = () -> sameWorker.getAsBoolean() && canSend.getAsBoolean();
        if (runtimeId == null || !current.getAsBoolean()) return;
        if (!runtimeId.equals(generation)) {
            var policy = request(connection, "policy", merge);
            if (!"policy".equals(JsonUtil.getString(policy, "status", ""))) {
                throw new IOException("中心未授权配置回传：" + JsonUtil.getString(policy, "status", "unknown"));
            }
            if (!current.getAsBoolean()) return;
            List<String> paths = new ArrayList<>();
            policy.getAsJsonArray("allowedPaths").forEach(p -> paths.add(p.getAsString()));
            allowed = List.copyOf(paths);
            maxBytes = Math.min(EnvironmentUploadBatch.MAX_BYTES, JsonUtil.getInt(policy, "maxBytes", 0));
            batch = JsonUtil.getBoolean(policy, "batch", false);
            var fresh = new TreeMap<String, Entry>();
            installed.files().forEach((path, entry) -> {
                if (EnvironmentRuntimeIdentity.isRuntimePath(path, world)
                        && EnvironmentUploadStore.allowed(path, allowed)) fresh.put(path, entry);
            });
            if (save != null) WorldSavedData.startupFiles(save, world).forEach((path, entry) -> {
                if (EnvironmentUploadStore.allowed(path, allowed)) fresh.put(path, entry);
            });
            baseline = fresh;
            blocked.clear();
            observed.clear();
            generation = runtimeId;
        }

        TreeSet<String> candidates = new TreeSet<>(baseline.keySet());
        for (String prefix : allowed) {
            Path start = RuntimeEnvironmentPaths.resolve(runtime, save, world, prefix);
            if (Files.notExists(start, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var walk = Files.walk(start)) {
                for (Path file : (Iterable<Path>) walk::iterator) {
                    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                        candidates.add(RuntimeEnvironmentPaths.manifestPath(runtime, save, world, file));
                }
            }
        }

        Map<String, String> previous = observed;
        observed = new HashMap<>();
        blocked.keySet().retainAll(candidates);
        List<Change> changes = new ArrayList<>();
        int pendingBytes = 0;
        for (String path : candidates) {
            if (!current.getAsBoolean()) return;
            if (!EnvironmentUploadStore.allowed(path, allowed)
                    || !(EnvironmentRuntimeIdentity.isRuntimePath(path, world) || WorldSavedData.isManaged(path, world))) continue;
            Change change;
            try {
                change = inspect(runtime, save, path);
            } catch (IOException failure) {
                // 个别模组临时独占文件时，其余配置仍应正常上传，读取失败永远不能解释为删除。
                warn(path, "unreadable", "文件暂时不可读，保留本机副本");
                continue;
            }
            if (change == null) continue;
            if (!stopped) {
                String hash = change.bytes() == null ? "" : Sha256.hex(change.bytes());
                observed.put(path, hash);
                if (!hash.equals(previous.get(path))) continue;
            }
            if (!changes.isEmpty() && (!batch || changes.size() >= EnvironmentUploadBatch.MAX_FILES
                    || pendingBytes + change.size() > EnvironmentUploadBatch.MAX_BYTES)) {
                send(connection, save, merge, current, sameWorker, changes);
                changes.clear();
                pendingBytes = 0;
            }
            changes.add(change);
            pendingBytes += change.size();
        }
        if (!changes.isEmpty()) send(connection, save, merge, current, sameWorker, changes);
        if (merge != null && current.getAsBoolean()) request(connection, "finish", merge);
    }

    private JsonObject request(ControlConnection connection, String action, UUID merge) throws Exception {
        var json = new JsonObject();
        json.addProperty("action", action);
        if (merge != null) json.addProperty("mergeId", merge.toString());
        return connection.request(ControlMessage.of(MessageType.ENV_UPLOAD, json)).get(20, TimeUnit.SECONDS).json();
    }

    private Change inspect(Path root, Path save, String path) throws IOException {
        Path file = RuntimeEnvironmentPaths.resolve(root, save, world, path);
        Entry entry = baseline.get(path);
        String base = entry == null ? "" : entry.sha256();
        BasicFileAttributes before;
        try {
            before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return base.isEmpty() || "".equals(blocked.get(path)) ? null : new Change(path, base, null);
        }
        if (!before.isRegularFile()) return null;
        if (before.size() > maxBytes || path.length() > EnvironmentUploadBatch.MAX_PATH) {
            warn(path, "limit", "超过上传限制，保留本机副本");
            return null;
        }
        // 限制流读取长度，防止扫描和打开之间文件突然增大；写入中的版本留到下一轮。
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes((int) before.size() + 1);
        }
        var after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (bytes.length != before.size() || after.size() != before.size()
                || !Objects.equals(before.fileKey(), after.fileKey())
                || !before.lastModifiedTime().equals(after.lastModifiedTime())) return null;
        String next = Sha256.hex(bytes);
        return next.equals(base) || next.equals(blocked.get(path)) ? null : new Change(path, base, bytes);
    }

    private void send(ControlConnection connection, Path save, UUID merge, BooleanSupplier current,
                      BooleanSupplier sameWorker, List<Change> changes) throws Exception {
        if (!current.getAsBoolean()) return;
        var response = connection.request(EnvironmentUploadBatch.encode(changes, merge)).get(20, TimeUnit.SECONDS);
        var json = response.json();
        var status = JsonUtil.getString(json, "status", "failed");
        boolean multi = changes.size() > 1;
        if (response.type() != MessageType.ENV_UPLOAD_RESULT || (multi && (!"batch".equals(status)
                || !json.has("results") || json.getAsJsonArray("results").size() != changes.size())))
            throw new IOException("中心未确认环境批次：" + status);
        String failed = null;
        for (int i = 0; i < changes.size(); i++) {
            if (!sameWorker.getAsBoolean()) return;
            var file = changes.get(i);
            var path = file.path();
            String result = multi ? json.getAsJsonArray("results").get(i).getAsString() : status;
            String hash = file.bytes() == null ? "" : Sha256.hex(file.bytes());
            if (result.equals("applied") || result.equals("unchanged")) {
                Entry entry = file.bytes() == null ? null : new Entry(hash, file.size());
                WorldSavedData.acknowledge(save, world, path, entry);
                if (entry == null) baseline.remove(path);
                else baseline.put(path, entry);
                blocked.remove(path);
            } else if (result.equals("conflict") || result.equals("forbidden")) {
                warn(path, hash, result.equals("conflict") ? "中心文件已变化，保留本机副本" : "中心不允许回传");
            } else {
                failed = result;
            }
        }
        if (failed != null) throw new IOException("环境回传未完成：" + failed);
    }

    private void warn(String path, String reason, String detail) {
        if (reason.equals(blocked.put(path, reason))) return;
        LOGGER.warn("环境文件未回传：{}（{}）", path, detail);
        notice.accept("环境文件未回传：" + path + "（" + detail + "）");
    }
}
