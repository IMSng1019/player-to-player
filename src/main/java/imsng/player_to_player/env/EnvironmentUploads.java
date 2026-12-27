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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 每个独立计算进程从自己实际安装的清单追踪已确认修改。
 * 同一玩家合并后再分离会复用目录名，但文件可能来自刚更新的快照。绝不能继承
 * 上一个 JVM 的上传基线，否则未变化的文件会被当作覆盖，新增文件则会被当作删除。
 */
public final class EnvironmentUploads {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env-upload");
    private final Supplier<EnvironmentManifest> installed;
    private final String world;
    private final Consumer<String> notice;
    private final Map<String, String> blocked = new HashMap<>();
    private Map<String, Entry> baseline;
    // 模组常用“删除旧文件，再写新文件”；轮询只提交连续两次看到的相同内容或删除。
    private Map<String, String> observed = new HashMap<>();
    private UUID generation;
    private List<String> allowed;
    private EnvironmentPathPolicy policy;
    private int maxBytes;
    private boolean batch;

    public EnvironmentUploads(EnvironmentManifest installed, String world, Consumer<String> notice) {
        this(() -> installed, world, notice);
    }

    public EnvironmentUploads(Supplier<EnvironmentManifest> installed, String world, Consumer<String> notice) {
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
            var policy = request(connection, "policy", merge, current);
            if (!"policy".equals(JsonUtil.getString(policy, "status", ""))) {
                throw new IOException("中心未授权配置回传：" + JsonUtil.getString(policy, "status", "unknown"));
            }
            if (!current.getAsBoolean()) return;
            // 协议 13 要求两份表均存在，缺少排除表不得按“允许整个目录”降级。
            List<String> paths = readPaths(policy, "allowedPaths");
            this.policy = EnvironmentPathPolicy.create(readPaths(policy, "excludedPaths"));
            allowed = paths.stream().filter(this.policy::includes)
                    .filter(path -> EnvironmentUploadStore.allowed(path, paths)).distinct().toList();
            maxBytes = Math.min(EnvironmentUploadBatch.MAX_BYTES, JsonUtil.getInt(policy, "maxBytes", 0));
            if (maxBytes <= 0) throw new IOException("环境回传大小上限无效");
            batch = JsonUtil.getBoolean(policy, "batch", false);
            var fresh = new TreeMap<String, Entry>();
            EnvironmentManifest active = installed.get();
            if (active == null) throw new IOException("计算进程尚未安装环境，无法回传");
            active.files().forEach((path, entry) -> {
                if (EnvironmentRuntimeIdentity.isRuntimePath(path, world) && included(path)) fresh.put(path, entry);
            });
            if (save != null) WorldSavedData.startupFiles(save, world).forEach((path, entry) -> {
                if (included(path)) fresh.put(path, entry);
            });
            if (!current.getAsBoolean()) return;
            baseline = fresh;
            blocked.clear();
            observed.clear();
            generation = runtimeId;
        }

        // 运行目录整体消失代表实例失效，不代表模组要求删除所有配置。
        if (!Files.isDirectory(runtime, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("计算进程目录不可用，已停止回传");
        TreeSet<String> candidates = new TreeSet<>(baseline.keySet());
        Set<String> skipped = new HashSet<>();
        for (String prefix : allowed) {
            if (!current.getAsBoolean()) return;
            scan(runtime, save, prefix, candidates, skipped, current);
        }

        Map<String, String> previous = observed;
        observed = new HashMap<>();
        blocked.keySet().removeIf(path -> !candidates.contains(path) && !skipped.contains(path));
        List<Change> changes = new ArrayList<>();
        int pendingBytes = 0;
        for (String path : candidates) {
            if (!current.getAsBoolean()) return;
            if (underSkipped(path, skipped) || !included(path)
                    || !(EnvironmentRuntimeIdentity.isRuntimePath(path, world) || WorldSavedData.isManaged(path, world))) continue;
            Change change;
            try {
                change = inspect(runtime, save, path);
            } catch (IOException | InvalidPathException | SecurityException failure) {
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
                send(connection, runtime, save, merge, current, sameWorker, changes);
                changes.clear();
                pendingBytes = 0;
            }
            changes.add(change);
            pendingBytes += change.size();
        }
        if (!changes.isEmpty()) send(connection, runtime, save, merge, current, sameWorker, changes);
        if (merge != null && current.getAsBoolean()) request(connection, "finish", merge, current);
    }

    private static List<String> readPaths(JsonObject policy, String key) throws IOException {
        if (!policy.has(key) || !policy.get(key).isJsonArray())
            throw new IOException("中心未提供完整环境回传规则：" + key);
        var result = new ArrayList<String>();
        for (var path : policy.getAsJsonArray(key)) {
            if (!path.isJsonPrimitive() || !path.getAsJsonPrimitive().isString() || path.getAsString().isBlank())
                throw new IOException("中心环境回传路径无效：" + key);
            result.add(path.getAsString());
        }
        return result;
    }

    private boolean included(String path) {
        return policy.includes(path) && EnvironmentUploadStore.allowed(path, allowed);
    }

    /** 目录异常仅隔离对应子树。遍历与基线补删都要跳过它，不能把读取失败当成删除。 */
    private static boolean underSkipped(String path, Set<String> skipped) {
        if (skipped.isEmpty()) return false;
        for (int end = path.length(); end > 0; end = path.lastIndexOf('/', end - 1)) {
            if (skipped.contains(path.substring(0, end))) return true;
        }
        return false;
    }

    private void scan(Path runtime, Path save, String prefix, Set<String> candidates, Set<String> skipped,
                      BooleanSupplier current) {
        try {
            boolean worldFile = prefix.equals(world) || prefix.startsWith(world + "/");
            if (worldFile && (save == null || !Files.isDirectory(save, LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("存档不可用");
            Path start = RuntimeEnvironmentPaths.resolve(runtime, save, world, prefix);
            if (Files.notExists(start, LinkOption.NOFOLLOW_LINKS)) return;
            Files.walkFileTree(start, new SimpleFileVisitor<>() {
                private String path(Path file) throws IOException {
                    return RuntimeEnvironmentPaths.manifestPath(runtime, save, world, file);
                }

                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (!current.getAsBoolean()) return FileVisitResult.TERMINATE;
                    String child = path(dir);
                    // 白名单是父目录时，管理员排除的子树和链接都不能成为读取候选。
                    if (!policy.includes(child) || attrs.isSymbolicLink() || attrs.isOther()) {
                        skipped.add(child);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!current.getAsBoolean()) return FileVisitResult.TERMINATE;
                    if (attrs.isRegularFile() && !attrs.isSymbolicLink() && !attrs.isOther()) {
                        String child = path(file);
                        if (included(child)) candidates.add(child);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                    String child = path(file);
                    skipped.add(child);
                    if (!(failure instanceof NoSuchFileException) && policy.includes(child))
                        warn(child, "walk", "访问失败，本轮跳过该路径");
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                    return failure == null ? FileVisitResult.CONTINUE : visitFileFailed(dir, failure);
                }
            });
        } catch (IOException | InvalidPathException | SecurityException failure) {
            skipped.add(prefix);
            warn(prefix, "walk", "回传目录不可读，本轮保留本地与中心数据");
        }
    }

    private JsonObject request(ControlConnection connection, String action, UUID merge,
                               BooleanSupplier current) throws Exception {
        // 停服前可能从未发生轮询。策略应答丢失时重试，仍须拿到完整策略才能发送文件。
        for (int attempt = 0; ; attempt++) {
            if (attempt != 0) Thread.sleep(150L * attempt);
            if (!current.getAsBoolean()) throw new IOException("环境回传会话已结束");
            var json = new JsonObject();
            json.addProperty("action", action);
            if (merge != null) json.addProperty("mergeId", merge.toString());
            try {
                ControlMessage response = connection.request(ControlMessage.of(MessageType.ENV_UPLOAD, json))
                        .get(20, TimeUnit.SECONDS);
                if (response.type() != MessageType.ENV_UPLOAD_RESULT) throw new IOException("环境回传响应类型错误");
                return response.json();
            } catch (ExecutionException | TimeoutException failure) {
                if (attempt >= 2 || !connection.isOpen()) throw failure;
            }
        }
    }

    private Change inspect(Path root, Path save, String path) throws IOException {
        if (path.length() > EnvironmentUploadBatch.MAX_PATH) {
            warn(path, "limit", "路径过长，保留本机副本");
            return null;
        }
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
        if (before.size() > maxBytes) {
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
        // 普通配置也可能在运行中被模组写入认证信息。发送之前停止，服务器还会独立复检。
        if (EnvironmentSecrets.rejected(path, bytes)) {
            warn(path, "private", "可能包含凭据，已跳过回传");
            return null;
        }
        String next = Sha256.hex(bytes);
        return next.equals(base) || next.equals(blocked.get(path)) ? null : new Change(path, base, bytes);
    }

    private void send(ControlConnection connection, Path runtime, Path save, UUID merge, BooleanSupplier current,
                      BooleanSupplier sameWorker, List<Change> changes) throws Exception {
        // 重试只使用原先读取的不可变字节和基础哈希，不切换到另一个进程的目录。
        // 收到部分成功时只重发临时失败项，已确认的项绝不重新进入下一批。
        List<Change> pending = changes;
        for (int attempt = 0; !pending.isEmpty(); attempt++) {
            if (attempt != 0) Thread.sleep(150L * attempt);
            if (!current.getAsBoolean()) return;
            try {
                ControlMessage response = connection.request(EnvironmentUploadBatch.encode(pending, merge))
                        .get(20, TimeUnit.SECONDS);
                pending = acknowledge(runtime, save, sameWorker, pending, response);
                if (attempt >= 2 && !pending.isEmpty()) {
                    // 单项持续被占用不能饿死后续批次。保留原基线，在线时下一轮仍会重试。
                    for (Change file : pending) warn(file.path(), "busy", "中心持续写入失败，保留本地修改");
                    return;
                }
            } catch (ExecutionException | TimeoutException failure) {
                if (attempt >= 2 || !connection.isOpen()) throw failure;
            }
        }
    }

    private List<Change> acknowledge(Path runtime, Path save, BooleanSupplier sameWorker,
                                     List<Change> changes, ControlMessage response) throws IOException {
        var json = response.json();
        var status = JsonUtil.getString(json, "status", "failed");
        boolean multi = changes.size() > 1;
        if (response.type() != MessageType.ENV_UPLOAD_RESULT || (multi && (!"batch".equals(status)
                || !json.has("results") || json.getAsJsonArray("results").size() != changes.size())))
            throw new IOException("中心未确认环境批次：" + status);
        var committed = new HashMap<String, Entry>();
        var retry = new ArrayList<Change>();
        String failed = null;
        for (int i = 0; i < changes.size(); i++) {
            if (!sameWorker.getAsBoolean()) return List.of();
            var file = changes.get(i);
            var path = file.path();
            String result = multi ? json.getAsJsonArray("results").get(i).getAsString() : status;
            String hash = file.bytes() == null ? "" : Sha256.hex(file.bytes());
            if (result.equals("applied") || result.equals("unchanged")) {
                committed.put(path, file.bytes() == null ? null : new Entry(hash, file.size()));
            } else if (result.equals("conflict")) {
                try {
                    preserveConflict(runtime, file);
                    warn(path, hash, "中心文件已变化，本机冲突已保存到 runtime/environment-conflicts");
                } catch (IOException failure) {
                    // 保存失败不能阻止处理同批其它回执，也不能屏蔽下轮重试。
                    warn(path, "backup", "本地冲突副本保存失败，请保留当前运行目录");
                    LOGGER.warn("保存冲突文件失败: {}", path, failure);
                }
            } else if (result.equals("forbidden")) {
                warn(path, hash, "中心不允许回传");
            } else if (result.equals("failed")) {
                retry.add(file);
            } else {
                failed = result;
            }
        }
        if (!sameWorker.getAsBoolean()) return List.of();
        WorldSavedData.acknowledgeBatch(save, world, committed);
        committed.forEach((path, entry) -> {
            if (entry == null) baseline.remove(path);
            else baseline.put(path, entry);
            blocked.remove(path);
        });
        if (failed != null) throw new IOException("环境回传未完成：" + failed);
        return retry;
    }

    /**
     * 运行副本重装前保留发生冲突的确切字节。删除也有独立记录，否则目录一被替换，
     * 玩家无法知道自己原本要求删掉哪个版本。按相对路径保存最新一份，避免反复保存导致磁盘无限增长。
     */
    private static void preserveConflict(Path runtime, Change change) throws IOException {
        Path parent = runtime.toAbsolutePath().normalize().getParent();
        String relative = "environment-conflicts/" + (change.bytes() == null ? "deletions/" : "files/") + change.path();
        Path target = EnvironmentContentReuse.resolveDestination(parent, relative);
        Files.createDirectories(target.getParent());
        EnvironmentContentReuse.resolveDestination(parent, relative);
        Path staging = Files.createTempFile(target.getParent(), ".conflict-", ".tmp");
        try {
            if (change.bytes() == null) Files.writeString(staging, change.base());
            else Files.write(staging, change.bytes());
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    private void warn(String path, String reason, String detail) {
        if (reason.equals(blocked.put(path, reason))) return;
        LOGGER.warn("环境文件未回传：{}（{}）", path, detail);
        notice.accept("环境文件未回传：" + path + "（" + detail + "）");
    }
}
