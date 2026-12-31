package imsng.player_to_player.env;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Comparator;
import java.util.Collection;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 内容寻址环境快照仓库。
 * <p>
 * 源目录可以持续变化，但一旦快照发布，后续读取只会访问
 * {@code repository/blobs/<sha256>}，绝不回读源文件。因此清单记录的大小、哈希和
 * 实际下发内容天然来自同一份不可变字节序列。
 */
public final class EnvironmentSnapshotStore {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env-snapshot");

    private static final int COPY_BUFFER_BYTES = 128 * 1024;
    private static final int MAX_STABLE_COPY_ATTEMPTS = 3;
    /** 旧清单无法证明文件来源是否经过链接。升级后按现行规则从源树重新发布，合法 Blob 仍可复用。 */
    // v4 按维度只放行扩展存档，旧版没有玩家附加目录的默认保护，历史清单一律重新投影。
    private static final int SCAN_VERSION = 4;

    private final Path sourceRoot;
    private final Path repositoryRoot;
    private final Path blobsDir;
    private final Path manifestsDir;
    private final Path stagingDir;
    private final EnvironmentPathPolicy pathPolicy;
    private final SourceReader sourceReader;
    private final EnvironmentPublisher publisher;
    /** 未取到稳定字节的文件，下次增量构建无条件重新读取，不依赖时间戳变化。 */
    private Set<String> deferred = Set.of();

    @FunctionalInterface
    interface SourceReader {
        InputStream open(Path path) throws IOException;
    }

    synchronized Set<String> deferredPaths() { return deferred; }
    /** 只缓存本进程成功构建时稳定读取的版本；重启后重新验证，不相信磁盘上的属性缓存。 */
    private Map<String, CachedFile> sourceCache = new HashMap<>();
    private EnvironmentSnapshot lastBuilt;
    private volatile BuildStats lastBuildStats = new BuildStats(0, 0, 0);

    public record BuildStats(int copiedFiles, long copiedBytes, int reusedFiles) { }

    public BuildStats lastBuildStats() { return lastBuildStats; }

    public EnvironmentSnapshotStore(Path sourceRoot, Path repositoryRoot,
                                    List<String> extraExclusions) {
        this(sourceRoot, repositoryRoot, extraExclusions, path -> Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS));
    }

    EnvironmentSnapshotStore(Path sourceRoot, Path repositoryRoot, List<String> extraExclusions, SourceReader reader) {
        this(sourceRoot, repositoryRoot, extraExclusions, reader, null);
    }

    EnvironmentSnapshotStore(Path sourceRoot, Path repositoryRoot, List<String> extraExclusions,
                             EnvironmentPublisher publisher) {
        this(sourceRoot, repositoryRoot, extraExclusions, path -> Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), publisher);
    }

    private EnvironmentSnapshotStore(Path sourceRoot, Path repositoryRoot, List<String> extraExclusions,
                                     SourceReader reader, EnvironmentPublisher publisher) {
        this.publisher = publisher;
        this.sourceReader = reader;
        this.sourceRoot = sourceRoot.toAbsolutePath().normalize();
        this.repositoryRoot = repositoryRoot.toAbsolutePath().normalize();
        this.blobsDir = this.repositoryRoot.resolve("blobs");
        this.manifestsDir = this.repositoryRoot.resolve("manifests");
        this.stagingDir = this.repositoryRoot.resolve("staging");
        this.pathPolicy = EnvironmentPathPolicy.create(extraExclusions);
    }

    /**
     * 从当前源目录构建一份完整快照。只有所有文件都成功物化为 Blob 后才返回快照，
     * 调用方可以据此原子发布。公开入口不接受含待重试文件的快照。
     */
    public synchronized EnvironmentSnapshot buildSnapshot() throws IOException {
        // 无事件上下文的调用方采用完整内容校验；相同内容仍可复用 Blob 而不写临时副本。
        EnvironmentSnapshot built = buildSnapshot(Set.of(), true);
        if (!deferredPaths().isEmpty()) throw new IOException("有环境文件尚未稳定，无法确认完整快照");
        return built;
    }

    /**
     * 事件已知时只重新校验受影响的路径树，其他条目同时核对文件版本与 Blob 是否存在。
     * verifyAll 用于启动、监听溢出和周期兜底，即使同大小/同时间戳的修改也能被识别。
     * 只有整轮成功才更换缓存，失败不会把尚未发布的部分清单变成后续构建的依据。
     */
    synchronized EnvironmentSnapshot buildSnapshot(Set<String> changedPaths, boolean verifyAll) throws IOException {
        Files.createDirectories(blobsDir);
        Files.createDirectories(manifestsDir);
        Files.createDirectories(stagingDir);

        Map<String, EnvironmentManifest.Entry> entries = new TreeMap<>();
        Map<String, CachedFile> nextCache = new HashMap<>();
        int copiedFiles = 0;
        long copiedBytes = 0;
        int reusedFiles = 0;
        var plan = publisher == null ? null : publisher.prepare(sourceRoot, pathPolicy, verifyAll, changedPaths);
        var inventory = listIncludedFiles();
        // 在写入内容寻址缓存之前过滤。中心或中转独享的 JAR、配置和空目录均不会被物化。
        EnvironmentRouting routing = plan == null ? null
                : EnvironmentRouting.project(plan, inventory.files.keySet(), inventory.emptyDirectories);
        Set<String> retry = new HashSet<>();
        Set<String> verified = new HashSet<>();
        Set<String> changed = new HashSet<>();
        changedPaths.forEach(path -> changed.add(path.toLowerCase(Locale.ROOT)));
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        for (Map.Entry<String, Path> item : inventory.files.entrySet()) {
            String relative = item.getKey();
            Path source = item.getValue();
            CachedFile cached = sourceCache.get(relative);
            boolean affected = verifyAll || deferred.contains(relative) || affected(relative, changed);
            CachedFile next;
            try {
                BasicFileAttributes observed = sourceAttributes(source);
                boolean present = cached != null && validBlob(cached.entry(), affected, verified, buffer);
                if (present && !affected && sameSourceVersion(cached.attributes(), observed)) {
                    next = cached;
                    reusedFiles++;
                } else if (present && matchesCachedContent(source, observed, cached.entry(), buffer)) {
                    next = new CachedFile(observed, cached.entry());
                    reusedFiles++;
                } else {
                    next = materializeStableBlob(relative, source, verified, buffer);
                    copiedFiles++;
                    copiedBytes += next.entry().size();
                }
            } catch (EnvironmentSecrets.PrivateConfig secret) {
                // 这是发布策略拒绝，不能按短暂读失败继续给该路径沿用旧版。
                throw secret;
            } catch (IOException failure) {
                // 已有可靠副本才允许延用。新文件、坏缓存和不完整目录绝不伪装成删除或成功。
                if (cached == null || !validBlob(cached.entry(), true, verified, buffer)) throw failure;
                next = cached;
                retry.add(relative);
                reusedFiles++;
                if (!deferred.contains(relative)) LOGGER.warn("环境文件暂无法读取，保留上次稳定内容: {} ({})",
                        relative, failure.toString());
            }
            nextCache.put(relative, next);
            entries.put(relative, next.entry());
        }
        if (plan != null) {
            EnvironmentPublisher.verify(plan, entries);
            entries.put(EnvironmentRouting.INDEX, generated(routing.encode(), verified, buffer));
            // 只发布网络所需的类型和字段选择器。其摘要进入主角色版本，安装工具不下发整份服主规则。
            if (!plan.networks().isEmpty()) {
                entries.put(imsng.player_to_player.env.pack.SimulationNetworks.FILE,
                        generated(plan.networks().encode(), verified, buffer));
            }
            var locks = EnvironmentModLocks.encode(plan);
            if (locks != null) entries.put(EnvironmentRouting.LOCKS, generated(locks, verified, buffer));
        }
        var manifest = new EnvironmentManifest(entries, inventory.emptyDirectories);
        if (routing == null) routing = readRouting(manifest);
        long created = System.currentTimeMillis();
        EnvironmentSnapshot snapshot = new EnvironmentSnapshot(manifest.globalHash(), manifest, created, created, routing, plan);
        if (lastBuilt != null && lastBuilt.snapshotId().equals(snapshot.snapshotId())
                && (publisher == null || publisher.fingerprint().equals(lastPolicy))
                && Files.isRegularFile(manifestsDir.resolve(snapshot.snapshotId() + ".json"))) {
            snapshot = lastBuilt;
            snapshot.touch();
        } else {
            if (publisher != null) publisher.verifyResources(snapshot);
            persistSnapshot(snapshot);
        }
        deferred = Set.copyOf(retry);
        sourceCache = nextCache;
        lastBuilt = snapshot;
        if (publisher != null) lastPolicy = publisher.fingerprint();
        lastBuildStats = new BuildStats(copiedFiles, copiedBytes, reusedFiles);
        return snapshot;
    }

    /** 一批目录事件只按当前文件的各级父路径查表，避免十万文件与十万事件两两比较。 */
    private static boolean affected(String path, Set<String> changes) {
        String relative = path.toLowerCase(Locale.ROOT);
        while (!changes.contains(relative)) {
            int slash = relative.lastIndexOf('/');
            if (slash < 0) return false;
            relative = relative.substring(0, slash);
        }
        return true;
    }

    private BasicFileAttributes sourceAttributes(Path source) throws IOException {
        var attributes = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ManagedPath.check(source, attributes);
        if (!attributes.isRegularFile()) throw new IOException("环境源文件类型已变化: " + source);
        return attributes;
    }

    private boolean matchesCachedContent(Path source, BasicFileAttributes before,
                                         EnvironmentManifest.Entry entry, byte[] buffer) throws IOException {
        if (before.size() != entry.size()) return false;
        CopyResult result = copyAndHash(source, OutputStream.nullOutputStream(), before.size(), buffer);
        return sameSourceVersion(before, sourceAttributes(source)) && entry.sha256().equals(result.sha256());
    }

    /** 周期校验逐摘要读取一次内容，避免一份共用依赖在每个历史版本中都被重新哈希。 */
    private boolean validBlob(EnvironmentManifest.Entry entry, boolean verify, Set<String> verified,
                              byte[] buffer) throws IOException {
        Path blob = blobPath(entry.sha256());
        if (!Files.isRegularFile(blob, LinkOption.NOFOLLOW_LINKS) || Files.size(blob) != entry.size()) return false;
        if (!verify || verified.contains(entry.sha256())) return true;
        MessageDigest digest = Sha256.newDigest();
        try (InputStream input = Files.newInputStream(blob, LinkOption.NOFOLLOW_LINKS)) {
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        if (!entry.sha256().equals(Sha256.toHex(digest.digest()))) return false;
        verified.add(entry.sha256());
        return true;
    }

    /**
     * 从磁盘恢复全部完整快照。损坏的 manifest 或缺失 Blob 只会使对应版本被跳过，
     * 不影响其他版本和服务启动；管理器随后会基于实时源目录生成新版本。
     */
    public Map<String, EnvironmentSnapshot> loadSnapshots() throws IOException {
        return loadSnapshots(Integer.MAX_VALUE, Long.MAX_VALUE);
    }

    /** 启动时先按落盘时间降序排列路径，再限量解码清单。重启后尚无准入或下载租约。 */
    Map<String, EnvironmentSnapshot> loadSnapshots(int maxCount, long maxEntries) throws IOException {
        Files.createDirectories(blobsDir);
        Files.createDirectories(manifestsDir);
        Map<String, EnvironmentSnapshot> loaded = new TreeMap<>();
        Set<String> verified = new HashSet<>();
        byte[] buffer = new byte[COPY_BUFFER_BYTES];
        int invalid = 0;
        int quarantined = 0;
        long entries = 0;
        Map<Path, Long> modified = new HashMap<>();
        try (Stream<Path> files = Files.list(manifestsDir)) {
            for (Path manifestFile : files
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .toList()) modified.put(manifestFile, Files.getLastModifiedTime(manifestFile).toMillis());
        }
        for (Path manifestFile : modified.keySet().stream()
                .sorted(Comparator.comparingLong(modified::get).reversed())
                .toList()) {
            try {
                if ((loaded.size() >= maxCount || entries >= maxEntries)
                        && manifestFile.getFileName().toString().matches("[0-9a-f]{64}\\.json")) {
                    Files.deleteIfExists(manifestFile);
                    continue;
                }
                EnvironmentSnapshot snapshot = readSnapshot(manifestFile);
                long count = EnvironmentSnapshotManager.entryCount(snapshot);
                if (!loaded.isEmpty() && entries + count > maxEntries) {
                    Files.deleteIfExists(manifestFile);
                    continue;
                }
                // 协议升级或管理员新增排除项后，旧清单不能绕过当前路径规则继续分发。
                // 不能简单删掉条目：那会改变snapshotId，因此整份旧版本必须失效。
                for (String path : snapshot.manifest().files().keySet()) {
                    if (!pathPolicy.includes(path)) throw new IOException("旧环境快照包含当前已排除的路径: " + path);
                }
                for (String path : snapshot.manifest().emptyDirectories()) {
                    if (!pathPolicy.includesDirectory(path)) throw new IOException("旧环境快照包含当前已排除的目录: " + path);
                }
                validateSnapshotBlobs(snapshot, verified, buffer);
                loaded.put(snapshot.snapshotId(), snapshot);
                entries += count;
            } catch (Exception e) {
                invalid++;
                // 只移动无效清单并保留原文，绝不删除世界或 WAL；下次启动不再逐份解析。
                try {
                    Path quarantine = repositoryRoot.resolve("quarantine");
                    Files.createDirectories(quarantine);
                    Files.move(manifestFile, quarantine.resolve(
                            manifestFile.getFileName() + "." + UUID.randomUUID()));
                    quarantined++;
                } catch (IOException moveFailure) {
                    LOGGER.warn("无法隔离无效环境清单 {}: {}", manifestFile, moveFailure.toString());
                }
                LOGGER.debug("无效环境快照: {} ({})", manifestFile, e.toString());
            }
        }
        if (invalid > 0) LOGGER.warn("已跳过 {} 份无效环境快照清单，其中 {} 份已隔离保留", invalid, quarantined);
        return loaded;
    }

    /** 读取快照中的完整文件内容；测试和少量元数据读取使用，网络分块后续走 readChunk。 */
    public byte[] readAllBytes(EnvironmentSnapshot snapshot, String relativePath)
            throws IOException {
        EnvironmentManifest.Entry entry = entry(snapshot, relativePath);
        byte[] bytes;
        try (var input = Files.newInputStream(blobPath(entry.sha256()), LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readAllBytes();
        }
        if (bytes.length != entry.size() || !Sha256.hex(bytes).equals(entry.sha256())) {
            throw new IOException("快照 Blob 与清单不一致: " + relativePath);
        }
        snapshot.touch();
        return bytes;
    }

    /**
     * 从不可变 Blob 的指定偏移读取一块数据。返回长度可能小于 maxBytes（文件尾部），
     * offset 等于文件大小时返回空数组；任何读取都不会访问实时源目录。
     */
    public byte[] readChunk(EnvironmentSnapshot snapshot, String relativePath,
                            long offset, int maxBytes) throws IOException {
        EnvironmentManifest.Entry entry = entry(snapshot, relativePath);
        if (offset < 0 || offset > entry.size()) {
            throw new IOException("offset 超出快照文件范围: " + offset);
        }
        if (maxBytes <= 0) {
            throw new IOException("maxBytes 必须大于 0");
        }
        int length = (int) Math.min(maxBytes, entry.size() - offset);
        if (length == 0) {
            snapshot.touch();
            return new byte[0];
        }

        ByteBuffer buffer = ByteBuffer.allocate(length);
        try (SeekableByteChannel channel = Files.newByteChannel(blobPath(entry.sha256()), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.position(offset);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new IOException("快照 Blob 提前结束: " + relativePath);
                }
            }
        }
        snapshot.touch();
        return buffer.array();
    }

    /** 获取快照清单条目；路径不属于该快照时抛出明确异常。 */
    public EnvironmentManifest.Entry entry(EnvironmentSnapshot snapshot,
                                           String relativePath) throws IOException {
        return requireEntry(snapshot, relativePath);
    }

    public Path blobPath(String sha256) {
        return blobsDir.resolve(sha256);
    }

    /**
     * 计算源目录轻量指纹，用于 60 秒兜底校验 WatchService 是否漏报。这里只读取
     * 路径、大小和修改时间，不重新哈希文件内容，因此可高频执行而不会持续占满磁盘。
     */
    public String sourceFingerprint() throws IOException {
        StringBuilder fingerprint = new StringBuilder();
        var inventory = listIncludedFiles();
        inventory.emptyDirectories.stream().sorted().forEach(dir -> fingerprint.append(dir).append("/\n"));
        for (Path source : inventory.files.values()) {
            BasicFileAttributes attributes = sourceAttributes(source);
            String relative = pathPolicy.normalize(sourceRoot.relativize(source).toString());
            fingerprint.append(relative).append('\0')
                    .append(attributes.size()).append('\0')
                    .append(attributes.lastModifiedTime().toMillis()).append('\n');
        }
        return Sha256.hex(fingerprint.toString());
    }

    /** 删除一个已回收快照的持久化清单；Blob 由统一引用扫描单独处理。 */
    public void deleteSnapshotManifest(String snapshotId) throws IOException {
        if (snapshotId == null || !snapshotId.matches("[0-9a-f]{64}")) {
            throw new IOException("非法 snapshotId: " + snapshotId);
        }
        Files.deleteIfExists(manifestsDir.resolve(snapshotId + ".json"));
    }

    /** 高频更新触发容量回收时只查本轮淘汰清单曾经引用的内容，避免每秒遍历整个 Blob 目录。 */
    void deleteReleasedBlobs(Collection<EnvironmentSnapshot> removed,
                             Collection<EnvironmentSnapshot> retained) throws IOException {
        Set<String> release = new HashSet<>();
        for (var old : removed) old.manifest().files().values().forEach(entry -> release.add(entry.sha256()));
        for (var live : retained) {
            if (release.isEmpty()) return;
            live.manifest().files().values().forEach(entry -> release.remove(entry.sha256()));
        }
        for (String hash : release) {
            if (hash.matches("[0-9a-f]{64}")) Files.deleteIfExists(blobPath(hash));
        }
    }

    /**
     * 删除所有未被保留快照引用的 Blob。调用方必须保证没有快照构建与本方法并发，
     * 否则刚写入但尚未发布的 Blob 可能被误判为孤儿。
     */
    public void deleteUnreferencedBlobs(Collection<EnvironmentSnapshot> retained)
            throws IOException {
        Set<String> referenced = new HashSet<>();
        for (EnvironmentSnapshot snapshot : retained) {
            for (EnvironmentManifest.Entry entry : snapshot.manifest().files().values()) {
                referenced.add(entry.sha256());
            }
        }
        if (!Files.isDirectory(blobsDir)) {
            return;
        }
        try (Stream<Path> blobs = Files.list(blobsDir)) {
            for (Path blob : blobs.filter(Files::isRegularFile).toList()) {
                if (!referenced.contains(blob.getFileName().toString())) {
                    Files.deleteIfExists(blob);
                }
            }
        }
    }

    /** 清除构建异常遗留且早于 cutoffMillis 的 staging 临时文件。 */
    public void cleanupStaging(long cutoffMillis) throws IOException {
        if (!Files.isDirectory(stagingDir)) {
            return;
        }
        try (Stream<Path> staging = Files.list(stagingDir)) {
            for (Path path : staging.toList()) {
                if (Files.getLastModifiedTime(path).toMillis() < cutoffMillis) {
                    deleteTree(path);
                }
            }
        }
    }

    private String lastPolicy;

    private EnvironmentManifest.Entry generated(byte[] data, Set<String> verified, byte[] buffer) throws IOException {
        var entry = new EnvironmentManifest.Entry(Sha256.hex(data), data.length);
        if (!validBlob(entry, true, verified, buffer)) {
            Path staged = Files.createTempFile(stagingDir, "roles-", ".blob.tmp");
            try {
                Files.write(staged, data);
                publishBlob(staged, blobPath(entry.sha256()));
                verified.add(entry.sha256());
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        return entry;
    }

    private EnvironmentRouting readRouting(EnvironmentManifest manifest) throws IOException {
        var entry = manifest.files().get(EnvironmentRouting.INDEX);
        if (entry == null) return null;
        Path blob = blobPath(entry.sha256());
        ManagedPath.check(blob);
        return EnvironmentRouting.read(blob, manifest);
    }

    private void persistSnapshot(EnvironmentSnapshot snapshot) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("scanVersion", SCAN_VERSION);
        if (publisher != null) root.addProperty("publicationPolicy", publisher.fingerprint());
        root.addProperty("snapshotId", snapshot.snapshotId());
        root.addProperty("createdAtMillis", snapshot.createdAtMillis());
        root.addProperty("lastAccessMillis", snapshot.lastAccessMillis());
        root.add("manifest", snapshot.manifest().toJson());
        JsonUtil.writeFileAtomic(
                manifestsDir.resolve(snapshot.snapshotId() + ".json"), root);
    }

    private EnvironmentSnapshot readSnapshot(Path file) throws IOException {
        JsonObject root = JsonUtil.parseObject(Files.readString(file, StandardCharsets.UTF_8));
        if (JsonUtil.getInt(root, "scanVersion", 0) != SCAN_VERSION)
            throw new IOException("环境扫描规则已变更，旧清单需重建");
        String snapshotId = JsonUtil.getString(root, "snapshotId", "");
        long createdAt = JsonUtil.getLong(root, "createdAtMillis", 0L);
        long lastAccess = JsonUtil.getLong(root, "lastAccessMillis", createdAt);
        JsonElement manifestElement = root.get("manifest");
        if (manifestElement == null || !manifestElement.isJsonObject()) {
            throw new IOException("缺少 manifest 对象");
        }
        EnvironmentManifest manifest = EnvironmentManifest.fromJson(
                manifestElement.getAsJsonObject());
        var routing = readRouting(manifest);
        var plan = publisher == null ? null : publisher.prepare(sourceRoot, pathPolicy, false, Set.of());
        if (publisher != null && (routing == null ||
                !publisher.fingerprint().equals(JsonUtil.getString(root, "publicationPolicy", ""))))
            throw new IOException("旧快照的角色分配规则已失效");
        return new EnvironmentSnapshot(snapshotId, manifest, createdAt, lastAccess, routing, plan);
    }

    private void validateSnapshotBlobs(EnvironmentSnapshot snapshot, Set<String> verified, byte[] buffer) throws IOException {
        for (Map.Entry<String, EnvironmentManifest.Entry> file
                : snapshot.manifest().files().entrySet()) {
            if (!validBlob(file.getValue(), true, verified, buffer)) {
                throw new IOException("快照引用的 Blob 缺失或损坏: " + file.getKey());
            }
        }
    }

    private EnvironmentManifest.Entry requireEntry(EnvironmentSnapshot snapshot,
                                                     String relativePath) throws IOException {
        if (snapshot == null) {
            throw new IOException("快照不存在");
        }
        String normalized = pathPolicy.normalize(relativePath);
        if (!pathPolicy.includes(normalized)) throw new IOException("路径已不属于环境同步范围: " + normalized);
        EnvironmentManifest.Entry entry = snapshot.manifest().files().get(normalized);
        if (entry == null) {
            throw new IOException("路径不在快照清单中: " + normalized);
        }
        return entry;
    }

    /** 仅记录空的末级目录。非空父目录可由子项还原，空根不对应任何相对路径。 */
    record Inventory(Map<String, Path> files, Set<String> emptyDirectories) {
        /** 离线预览和正式快照共用同一遍历规则，预览没有可沿用的稳定缓存。 */
        static Inventory scan(Path sourceRoot, EnvironmentPathPolicy pathPolicy, Set<String> cached) throws IOException {
            // 源根意外卸载或被换成链接时应保留上次发布结果，不能将故障解释成全服删除。
            ManagedPath.check(sourceRoot);
            if (!Files.isDirectory(sourceRoot, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("环境源目录暂不可用: " + sourceRoot);
            Map<String, Path> files = new TreeMap<>();
            Set<String> empty = new HashSet<>();
            Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
                private String relative(Path path) {
                    return pathPolicy.normalize(sourceRoot.relativize(path).toString());
                }

                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    String name = relative(directory);
                    if (name.isEmpty()) return FileVisitResult.CONTINUE;
                    empty.remove(relative(directory.getParent()));
                    if (attributes.isSymbolicLink() || attributes.isOther() || !pathPolicy.includesDirectory(name))
                        return FileVisitResult.SKIP_SUBTREE;
                    empty.add(name);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    String name = relative(path);
                    empty.remove(relative(path.getParent()));
                    // 遍历器未启用 FOLLOW_LINKS，必须使用其提供的属性，Files.isRegularFile 默认会跟随链接。
                    if (attributes.isRegularFile() && !attributes.isSymbolicLink() && !attributes.isOther()
                            && pathPolicy.includes(name)) files.put(name, path);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
                    if (path.equals(sourceRoot)) throw failure;
                    String name = relative(path);
                    empty.remove(relative(path.getParent()));
                    if (!pathPolicy.includes(name)) return FileVisitResult.CONTINUE;
                    // 已知普通文件的访问异常在复制阶段统一重试。目录失败会导致未枚举的子项消失，
                    // 因此不能把未知路径或目录失败当作“没有内容”。
                    if (!cached.contains(name)) throw failure;
                    files.put(name, path);
                    return FileVisitResult.CONTINUE;
                }
            });
            return new Inventory(files, empty);
        }
    }

    private Inventory listIncludedFiles() throws IOException {
        return Inventory.scan(sourceRoot, pathPolicy, sourceCache.keySet());
    }

    /**
     * 复制前后比较大小、修改时间和 fileKey，避免原子替换或写入中间态混入已发布版本。
     * 临时文件与仓库在同一文件系统。每轮共用一块缓冲区，小文件数量增大时不产生海量临时数组。
     */
    private CachedFile materializeStableBlob(String relative, Path source, Set<String> verified, byte[] buffer) throws IOException {
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_STABLE_COPY_ATTEMPTS; attempt++) {
            Path staged = stagingDir.resolve(UUID.randomUUID() + ".blob.tmp");
            try {
                BasicFileAttributes before = sourceAttributes(source);
                CopyResult copied;
                try (OutputStream output = Files.newOutputStream(staged,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    copied = copyAndHash(source, output, before.size(), buffer);
                }
                BasicFileAttributes after = sourceAttributes(source);
                if (!sameSourceVersion(before, after) || copied.size() != after.size()) {
                    lastFailure = new IOException("复制期间源文件发生变化: " + source);
                    continue;
                }
                if (publisher != null) EnvironmentSecrets.check(relative, staged);
                var entry = new EnvironmentManifest.Entry(copied.sha256(), copied.size());
                if (!validBlob(entry, true, verified, buffer)) {
                    publishBlob(staged, blobPath(copied.sha256()));
                    verified.add(entry.sha256());
                }
                return new CachedFile(after, entry);
            } catch (EnvironmentSecrets.PrivateConfig secret) {
                throw secret;
            } catch (IOException e) {
                lastFailure = e;
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        throw new IOException("无法获取稳定的环境文件: " + source, lastFailure);
    }

    private CopyResult copyAndHash(Path source, OutputStream output, long expected, byte[] buffer) throws IOException {
        MessageDigest digest = Sha256.newDigest();
        long total = 0;
        // 遍历后父目录可能被替换，读取前再次拒绝符号链接和 Windows 目录联接。
        for (Path parent = source.getParent(); parent != null && parent.startsWith(sourceRoot);
                parent = parent.getParent()) ManagedPath.check(parent);
        try (InputStream input = sourceReader.open(source)) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                // 不持续追读不断追加的文件，超过本次记录长度立即重试。
                if (total > expected) throw new IOException("读取期间环境文件变长: " + source);
                output.write(buffer, 0, read);
                digest.update(buffer, 0, read);
            }
        }
        return new CopyResult(Sha256.toHex(digest.digest()), total);
    }

    private static boolean sameSourceVersion(BasicFileAttributes before,
                                             BasicFileAttributes after) {
        return before.size() == after.size()
                && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }

    /** 同名 Blob 已确认损坏或缺失，用刚按原路径读出并计算过摘要的完整副本替换。 */
    private static void publishBlob(Path staged, Path blob) throws IOException {
        try {
            Files.move(staged, blob, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(staged, blob, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private record CopyResult(String sha256, long size) {
    }

    private record CachedFile(BasicFileAttributes attributes, EnvironmentManifest.Entry entry) { }
}
