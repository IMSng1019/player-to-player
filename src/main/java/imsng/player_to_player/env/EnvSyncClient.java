package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.ServiceAddress;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * 环境同步 —— 客户端侧驱动器。
 * <p>
 * 规范出处：玩家加入世界时"校验本地环境是否与服务端的环境的哈希值相同……
 * 如果不同则服务端向客户端发送新的环境文件更新环境"；
 * "主客户端和副客户端随时可以切换 所以下载环境文件时需要同时下载" ——
 * 因此客户端通过 {@link #syncPair} 分别取得主副角色清单，写入
 * primary/environment 与 secondary/environment 两套独立目录；相同内容只下载一次。
 * 中转端仍可使用 {@link #syncTo} 拉取不按角色过滤的完整环境。
 *
 * <h2>同步流程</h2>
 * <ol>
 *   <li>恢复上次中断的目录发布，再请求并验证清单和 filteredHash；</li>
 *   <li>主副视图显式绑定同一个 snapshotId；</li>
 *   <li>在空暂存目录中按清单复制已有内容或分块下载，逐文件校验 SHA-256；</li>
 *   <li>完整复验两套暂存文件集，事务替换目录；远端已删除的文件不会进入新目录；</li>
 *   <li>全部发布完成才完成 future；失败保留/恢复旧目录。</li>
 * </ol>
 *
 * <h2>线程模型</h2>
 * {@link #syncTo} 立即返回，全流程在 {@link ThreadPools#io()} 上驱动
 * （io 池现在是有界线程池 + 无界队列：在其上阻塞等待请求应答仍允许，但每个阻塞的
 * 同步流程都占住一条池内线程，故 <b>不要</b>再新增"池内任务等池内任务"的写法）；
 * 严禁在 MC 主线程 / Netty 事件循环上 join 返回的 future。
 */
public final class EnvSyncClient {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env");

    /** 单文件哈希校验失败后的重试次数（重试仍失败则整次同步失败）。 */
    private static final int HASH_RETRY = 1;

    /** 下载期间快照被回收时，重新拉取清单的最大次数。 */
    private static final int SNAPSHOT_RESTARTS = 2;

    /** 等待单次请求应答的兜底超时：略大于协议层请求超时，理论不会先于它触发。 */
    private static final long AWAIT_MILLIS = 20_000;

    /** 每次下载至多 8 个在途请求；按实际块长收缩窗口，小文件首块也计入总数。 */
    private static final int MAX_IN_FLIGHT = 8;
    private static final int SMALL_FILE_BYTES = 1024 * 1024;
    private static final int PREFETCH_BYTES = MAX_IN_FLIGHT * SMALL_FILE_BYTES;

    private final ControlConnection conn;
    private final EnvironmentPathPolicy pathPolicy;
    private final ServiceAddress environmentRelay;
    private final EnvironmentTrust trust;

    public EnvSyncClient(ControlConnection conn, GlobalConfig config) {
        this(conn, config, "world");
    }

    public EnvSyncClient(ControlConnection conn, GlobalConfig config, String worldPath) {
        this(conn, worldPath, null);
    }

    /** 登录与在线预取共用入口。中转端自身回源始终直连，避免循环下载。 */
    public static EnvSyncClient forWorld(ControlConnection center, GlobalConfig config, EnvironmentPreflightInfo info) {
        return new EnvSyncClient(center, info.worldPath(), config.envSyncViaRelay ? info.environmentRelay() : null);
    }

    private EnvSyncClient(ControlConnection conn, String worldPath, ServiceAddress environmentRelay) {
        this(conn, worldPath, environmentRelay, null);
    }

    public static EnvSyncClient forLogin(ControlConnection center, GlobalConfig config, EnvironmentPreflightInfo info,
                                         imsng.player_to_player.config.P2PPaths paths, String address) {
        return new EnvSyncClient(center, info.worldPath(), config.envSyncViaRelay ? info.environmentRelay() : null,
                EnvironmentTrust.forLogin(paths, address, config));
    }

    private EnvSyncClient(ControlConnection conn, String worldPath, ServiceAddress environmentRelay, EnvironmentTrust trust) {
        this.conn = conn;
        this.trust = trust;
        this.environmentRelay = environmentRelay;
        this.pathPolicy = EnvironmentPathPolicy.create(EnvironmentPathPolicy.worldMetadataExclusions(worldPath));
    }

    /**
     * 把本地环境目录同步到与服务端一致。
     *
     * @param targetEnvDir 本地环境目录（primary/environment 或 secondary/environment）
     * @param target       分发目标端（决定 mods/ 的前缀过滤视角）；
     *                     <b>null = 不过滤的全量视图</b>（Phase 2 中转端从上级
     *                     服务端整仓拉取用 —— 中转端要能向任意目标端二次分发，
     *                     必须持有全量环境，"宁可多发不可漏发"）
     * @return 完成时携带服务端过滤视图全局哈希（filteredHash）的 future；
     *         任何文件下载/校验失败则异常完成
     */
    public CompletableFuture<String> syncTo(Path targetEnvDir, ModPrefixResolver.Target target) {
        return syncTo(targetEnvDir, target, null);
    }

    /** 指定版本用于预检/在线更新；该版本过期时必须失败，不能悄悄改用最新版。 */
    public CompletableFuture<String> syncTo(Path targetEnvDir, ModPrefixResolver.Target target,
                                             String expectedSnapshotId) {
        return CompletableFuture.supplyAsync(() -> {
            for (int attempt = 0; ; attempt++) {
                try {
                    Path destination = targetEnvDir.toAbsolutePath().normalize();
                    EnvironmentDirectoryTransaction.validateRoot(destination);
                    EnvironmentDirectoryTransaction.recover(destination);
                    ManifestSnapshot snapshot = requestManifest(target, expectedSnapshotId);
                    EnvironmentContentReuse reuse = new EnvironmentContentReuse();
                    validateDestination(destination, snapshot.manifest());
                    if (EnvironmentDirectoryTransaction.matches(Map.of(destination, snapshot.manifest()), () -> true)) {
                        return snapshot.filteredHash();
                    }
                    reuse.indexMatching(destination, snapshot.manifest());
                    try (var transaction = new EnvironmentDirectoryTransaction(); var source = new DownloadSource()) {
                        Path staging = transaction.stage(destination, snapshot.manifest());
                        prepare(staging, snapshot, reuse, () -> true, source);
                        transaction.commit();
                    }
                    return snapshot.filteredHash();
                } catch (SnapshotNotFoundException expired) {
                    if (expectedSnapshotId != null || attempt >= SNAPSHOT_RESTARTS) {
                        throw new IllegalStateException("环境同步失败: 指定快照不存在或连续过期", expired);
                    }
                    LOGGER.info("环境快照过期，整轮重新准备（第 {} 次）", attempt + 1);
                } catch (IOException failure) {
                    throw new IllegalStateException("环境同步失败: " + failure.getMessage(), failure);
                }
            }
        }, ThreadPools.io());
    }

    /** 同一上游版本的两个角色视图；运行启动器可据此校验实际加载的模组及环境版本。 */
    public record PairResult(String primaryHash, String secondaryHash, String snapshotId,
                             EnvironmentManifest primaryManifest, EnvironmentManifest secondaryManifest) {
    }

    public CompletableFuture<PairResult> syncPair(Path primaryDir, Path secondaryDir) {
        return syncPair(primaryDir, secondaryDir, null);
    }

    /**
     * 客户端只读缓存入口。pending 为 true 时只预取更新，正式登录才允许切换缓存。
     * 返回的两份清单始终为服务端原件，磁盘去重不影响分组时的版本和权限判定。
     */
    public CompletableFuture<PairResult> syncWorld(Path folder, String snapshotId, boolean pending,
                                                   java.util.function.BooleanSupplier stillCurrent) {
        WorldEnvironmentCache cache = new WorldEnvironmentCache(folder);
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (!stillCurrent.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                var first = requestManifest(ModPrefixResolver.Target.PRIMARY_CLIENT, snapshotId, stillCurrent);
                var second = requestManifest(ModPrefixResolver.Target.SECONDARY_CLIENT, first.snapshotId(), stillCurrent);
                PairResult result = new PairResult(first.filteredHash(), second.filteredHash(), first.snapshotId(),
                        first.manifest(), second.manifest());
                cache.update(stillCurrent, () -> {
                    if (!stillCurrent.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                    if (!first.issuer().equals(second.issuer())) throw new IOException("主副清单的签名身份不一致");
                    if (!pending && trust != null) trust.accept(folder, first.issuer());
                    else EnvironmentTrust.verifyActive(folder, first.issuer());
                    validateDestination(cache.primary, first.manifest());
                    validateDestination(cache.secondary, second.manifest());
                    var secondary = ClientEnvironmentView.secondaryFiles(result);
                    if (pending) {
                        publishPair(cache.pendingPrimary, cache.pendingSecondary, result,
                                WorldEnvironmentCache.changes(cache.primary, first.manifest()),
                                WorldEnvironmentCache.changes(cache.secondary, secondary), null, stillCurrent);
                    } else {
                        publishPair(cache.primary, cache.secondary, result, first.manifest(), secondary, cache, stillCurrent);
                        if (trust != null) EnvironmentTrust.recordChanges(folder, result, first.issuer());
                        cache.discardPending();
                    }
                });
                return result;
            } catch (IOException failure) {
                throw new IllegalStateException("世界环境同步失败: " + failure.getMessage(), failure);
            }
        }, ThreadPools.io());
    }

    /**
     * 主清单先确定上游版本，再明确用该 ID 获取副清单。两份目录均在暂存区完成，
     * 所有文件通过复验后才发布；任何角色快照过期都重试整对，绝不只更新一个角色。
     * 指定 expectedSnapshotId 的调用只接受该版，供登录前检查与在线更新确认使用。
     */
    public CompletableFuture<PairResult> syncPair(Path primaryDir, Path secondaryDir,
                                                  String expectedSnapshotId) {
        return syncPair(primaryDir, secondaryDir, expectedSnapshotId, () -> true);
    }

    /**
     * 取消检查进入实际目录提交锁。若旧下载晚于新下载完成，它在同一锁内看到失效票据，
     * 无权再覆盖新目录；若旧提交已经开始，新提交只能排在它之后，最终仍以新版本为准。
     */
    public CompletableFuture<PairResult> syncPair(Path primaryDir, Path secondaryDir,
                                                  String expectedSnapshotId,
                                                  java.util.function.BooleanSupplier stillCurrent) {
        java.util.Objects.requireNonNull(stillCurrent);
        return CompletableFuture.supplyAsync(() -> {
            for (int attempt = 0; ; attempt++) {
                try {
                    if (!stillCurrent.getAsBoolean()) throw new java.util.concurrent.CancellationException("环境同步会话已取消");
                    Path primary = primaryDir.toAbsolutePath().normalize();
                    Path secondary = secondaryDir.toAbsolutePath().normalize();
                    if (primary.startsWith(secondary) || secondary.startsWith(primary)
                            || (Files.exists(primary) && Files.exists(secondary)
                            && Files.isSameFile(primary, secondary))) {
                        throw new IOException("主副环境必须使用互不重叠的独立目录");
                    }
                    EnvironmentDirectoryTransaction.validateRoot(primary);
                    EnvironmentDirectoryTransaction.validateRoot(secondary);
                    EnvironmentDirectoryTransaction.recover(primary, secondary);
                    ManifestSnapshot primarySnapshot = requestManifest(
                            ModPrefixResolver.Target.PRIMARY_CLIENT, expectedSnapshotId, stillCurrent);
                    ManifestSnapshot secondarySnapshot = requestManifest(
                            ModPrefixResolver.Target.SECONDARY_CLIENT, primarySnapshot.snapshotId(), stillCurrent);
                    PairResult result = new PairResult(primarySnapshot.filteredHash(), secondarySnapshot.filteredHash(),
                            primarySnapshot.snapshotId(), primarySnapshot.manifest(), secondarySnapshot.manifest());
                    publishPair(primary, secondary, result, result.primaryManifest(), result.secondaryManifest(),
                            null, stillCurrent);
                    return result;
                } catch (SnapshotNotFoundException expired) {
                    if (expectedSnapshotId != null || attempt >= SNAPSHOT_RESTARTS) {
                        throw new IllegalStateException("双角色环境同步失败: 指定快照不存在或连续过期", expired);
                    }
                    LOGGER.info("双角色环境快照过期，整对重新准备（第 {} 次）", attempt + 1);
                } catch (IOException failure) {
                    throw new IllegalStateException("双角色环境同步失败: " + failure.getMessage(), failure);
                }
            }
        }, ThreadPools.io());
    }

    /** 所有路径都通过同一事务发布。待安装文件只是复用候选，命中也必须验证新清单的 SHA-256。 */
    private void publishPair(Path primary, Path secondary, PairResult result, EnvironmentManifest first,
                             EnvironmentManifest second, WorldEnvironmentCache pending,
                             java.util.function.BooleanSupplier stillCurrent)
            throws IOException {
        validateDestination(primary, first);
        validateDestination(secondary, second);
        if (EnvironmentDirectoryTransaction.matches(Map.of(primary, first, secondary, second), stillCurrent)) return;
        EnvironmentContentReuse reuse = new EnvironmentContentReuse();
        if (pending != null) {
            reuse.indexMatching(pending.pendingPrimary, first);
            reuse.indexMatching(pending.pendingSecondary, second);
        }
        reuse.indexMatching(primary, first);
        reuse.indexMatching(secondary, second);
        try (var transaction = new EnvironmentDirectoryTransaction(); var source = new DownloadSource()) {
            Path primaryStage = transaction.stage(primary, first);
            Path secondaryStage = transaction.stage(secondary, second);
            prepare(primaryStage, new ManifestSnapshot(result.snapshotId(), first.globalHash(), first), reuse, stillCurrent, source);
            prepare(secondaryStage, new ManifestSnapshot(result.snapshotId(), second.globalHash(), second), reuse, stillCurrent, source);
            transaction.commit(stillCurrent);
        }
    }

    /** 先验证旧目录中的对应路径，不能通过暂存下载绕过原有的符号链接拒绝规则。 */
    private static void validateDestination(Path destination, EnvironmentManifest manifest) throws IOException {
        for (String path : manifest.emptyDirectories()) {
            EnvironmentDirectoryTransaction.validateManifestPath(destination, path);
        }
        for (String path : manifest.files().keySet()) {
            EnvironmentDirectoryTransaction.validateManifestPath(destination, path);
        }
    }

    /**
     * 仅为本轮双角色文件传输建立一条只读连接，缓存全部命中时不拨号。清单必须由中心给出，
     * 中转不能决定路径或摘要。不能复用 RELAY_REGISTER：会踢掉正在转发游戏流量的同名连接。
     */
    private final class DownloadSource implements AutoCloseable {
        private ControlClient relay;
        private ControlConnection active;

        ControlConnection open(String snapshotId, BooleanSupplier current) {
            if (active != null) return active;
            active = conn;
            if (environmentRelay == null) return active;
            EnvironmentDirectoryTransaction.requireCurrent(current);
            relay = new ControlClient(environmentRelay.host(), environmentRelay.port());
            try {
                ControlConnection candidate = relay.connect();
                EnvironmentDirectoryTransaction.requireCurrent(current);
                var hello = new JsonObject();
                hello.addProperty("version", Protocol.VERSION);
                hello.addProperty("snapshotId", snapshotId);
                ControlMessage ack = await(candidate.request(ControlMessage.of(MessageType.ENV_PREFLIGHT, hello))
                        .orTimeout(3, TimeUnit.SECONDS), current);
                if (ack.type() == MessageType.ENV_PREFLIGHT
                        && JsonUtil.getInt(ack.json(), "version", -1) == Protocol.VERSION
                        && JsonUtil.getBoolean(ack.json(), "accepted", false)
                        && snapshotId.equals(JsonUtil.getString(ack.json(), "snapshotId", ""))) {
                    active = candidate;
                    LOGGER.info("环境中转已命中中心指定快照，文件分块将从中转下载");
                } else close();
            } catch (IOException failure) {
                LOGGER.info("环境中转暂不可用，回退中心下载");
                close();
            }
            return active;
        }

        @Override public void close() {
            active = conn;
            if (relay != null) relay.close();
            relay = null;
        }
    }

    /** 空暂存目录只装入清单内容；按哈希复用旧目录及另一角色已完成的暂存文件。 */
    private void prepare(Path staging, ManifestSnapshot snapshot, EnvironmentContentReuse reuse,
                         BooleanSupplier stillCurrent, DownloadSource source) throws IOException {
        int downloaded = 0;
        int extracted = 0;
        // 清单按路径排序，.fabric/server/ 必然先于 libraries/ 和 versions/。
        // 窗口只保存控制层 future；写盘、校验及复用索引均由当前驱动线程独占，
        // 不在有界 IO 池里再启动阻塞任务等待同池任务结束。
        var pending = new ArrayDeque<PendingFile>();
        try (var bundles = new EnvironmentBundledFiles()) {
            for (var file : snapshot.manifest().files().entrySet()) {
                EnvironmentDirectoryTransaction.requireCurrent(stillCurrent);
                String path = file.getKey();
                var entry = file.getValue();
                boolean bundle = EnvironmentBundledFiles.candidate(path);
                // 同一摘要只下载一份。大文件独占窗口，避免每个文件各自开一组大分块。
                boolean exclusive = bundle || entry.size() > SMALL_FILE_BYTES;
                while (!pending.isEmpty() && (exclusive || pending.size() >= MAX_IN_FLIGHT
                        || pending.stream().anyMatch(active -> active.entry().equals(entry)))) {
                    finishFirst(pending, staging, snapshot.snapshotId(), reuse, stillCurrent, source);
                }
                if (reuse.copyTo(staging, path, entry)) {
                    reuse.remember(staging, path, entry);
                } else if (bundles.copyTo(staging, path, entry, stillCurrent)) {
                    reuse.remember(staging, path, entry);
                    extracted++;
                } else {
                    ControlConnection remote = source.open(snapshot.snapshotId(), stillCurrent);
                    var first = requestChunk(remote, snapshot.snapshotId(), path, 0, stillCurrent);
                    pending.addLast(new PendingFile(path, entry, remote, first));
                    downloaded++;
                    if (exclusive) finishFirst(pending, staging, snapshot.snapshotId(), reuse, stillCurrent, source);
                }
                if (bundle) bundles.register(staging, path);
            }
            while (!pending.isEmpty()) finishFirst(pending, staging, snapshot.snapshotId(), reuse, stillCurrent, source);
        } finally {
            pending.forEach(file -> file.first().cancel(false));
        }
        EnvironmentDirectoryTransaction.requireCurrent(stillCurrent);
        EnvironmentDirectoryTransaction.verify(staging, snapshot.manifest());
        int count = snapshot.manifest().files().size();
        LOGGER.info("环境暂存校验完成: snapshot={} 文件={} 下载={} 复用={} 包内提取={}",
                snapshot.snapshotId(), count, downloaded, count - downloaded - extracted, extracted);
    }

    private record PendingFile(String path, EnvironmentManifest.Entry entry, ControlConnection remote,
                               CompletableFuture<ControlMessage> first) { }

    private CompletableFuture<ControlMessage> requestChunk(ControlConnection remote, String snapshotId, String path, long offset,
                                                            BooleanSupplier current) {
        EnvironmentDirectoryTransaction.requireCurrent(current);
        JsonObject req = new JsonObject();
        req.addProperty("snapshotId", snapshotId);
        req.addProperty("path", path);
        req.addProperty("offset", offset);
        return remote.request(ControlMessage.of(MessageType.ENV_FILE_REQUEST, req));
    }

    /** 清单与其版本号绑定，不能在文件下载过程中改用其他清单的 snapshotId。 */
    private record ManifestSnapshot(String snapshotId, String filteredHash, EnvironmentManifest manifest, String issuer) {
        ManifestSnapshot(String snapshotId, String filteredHash, EnvironmentManifest manifest) {
            this(snapshotId, filteredHash, manifest, "");
        }
    }

    /**
     * 仅在持有计算实例目录锁的启动线程执行。在线组可能仍使用较早的静态模组清单；
     * 动态存档须等中心将上一次交接的上传批次发布后，单独取得最新清单，不能改动启动环境。
     */
    public void syncSavedData(Path environment, Path save, String worldPath, BooleanSupplier current) throws IOException {
        syncWorkerData(environment, save, worldPath, null, null, current);
    }

    /** 一次响应同时固定存档和自建目录版本，避免两个下载请求跨过一次发布。 */
    public WorkerData syncWorkerData(Path environment, Path save, String worldPath, EnvironmentManifest frozen,
                                     Path overlay, BooleanSupplier current) throws IOException {
        JsonObject query = new JsonObject();
        query.addProperty("action", "saved_data");
        EnvironmentDirectoryTransaction.requireCurrent(current);
        ControlMessage reply = await(conn.request(ControlMessage.of(MessageType.ENV_CHANGED, query)), current);
        requireType(reply, MessageType.ENV_CHANGED);
        EnvironmentPreflightInfo info = EnvironmentPreflightInfo.fromJson(reply.json());
        if (!info.ready() || !info.worldPath().equals(EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath)))
            throw new IOException("中心返回的动态存档快照未就绪或世界路径已变化");
        ManifestSnapshot snapshot = requestManifest(ModPrefixResolver.Target.PRIMARY_CLIENT, info.snapshotId(), current);
        if (environment.endsWith(Path.of("primary","environment"))) {
            Path folder = environment.toAbsolutePath().normalize().getParent().getParent();
            EnvironmentTrust.verifyActive(folder, snapshot.issuer());
        }
        WorldSavedData.Download download = (staging, changed) -> {
            EnvironmentContentReuse reuse = new EnvironmentContentReuse();
            validateDestination(environment, changed);
            reuse.indexMatching(environment, changed);
            try (var source = new DownloadSource()) {
                prepare(staging, new ManifestSnapshot(info.snapshotId(), changed.globalHash(), changed), reuse, current, source);
            }
        };
        var allowed = dataPaths(reply.json(), "dynamicPaths");
        var center = dataPaths(reply.json(), "centerDataPaths");
        var writable = dataPaths(reply.json(), "writableDataPaths");
        if (reply.json().has("centerDataPaths") != reply.json().has("writableDataPaths"))
            throw new IOException("动态数据归属表不完整");
        java.util.UUID documentSession = null;
        try {
            if (frozen != null && reply.json().has("worldDocuments"))
                documentSession = java.util.UUID.fromString(reply.json().get("worldDocuments").getAsString());
        } catch (IllegalArgumentException | IllegalStateException malformed) {
            throw new IOException("世界文档会话无效", malformed);
        }
        WorldSavedData.refresh(save, worldPath, snapshot.manifest(), current, download, center, writable, documentSession != null);
        if (frozen == null) return null;
        var data = WorkerData.prepare(frozen, snapshot.manifest(), overlay, worldPath, allowed, current, download);
        return documentSession == null ? data : data.withDocumentSession(documentSession);
    }

    private static java.util.List<String> dataPaths(JsonObject json, String key) throws IOException {
        var paths = new java.util.ArrayList<String>();
        if (!json.has(key)) return paths;
        if (!json.get(key).isJsonArray()) throw new IOException("动态数据目录格式错误 " + key);
        for (var value : json.getAsJsonArray(key)) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
                throw new IOException("动态数据目录不是字符串");
            String path = value.getAsString();
            EnvironmentDirectoryTransaction.validateRelativePath(path);
            paths.add(path);
        }
        return paths;
    }

    private ManifestSnapshot requestManifest(ModPrefixResolver.Target target, String expectedSnapshotId)
            throws IOException {
        return requestManifest(target, expectedSnapshotId, () -> true);
    }

    private ManifestSnapshot requestManifest(ModPrefixResolver.Target target, String expectedSnapshotId,
                                             BooleanSupplier current) throws IOException {
        if (expectedSnapshotId != null && expectedSnapshotId.isBlank())
            throw new IOException("指定的 snapshotId 不能为空");
        var reader = new EnvironmentManifestPages.Reader(pathPolicy, expectedSnapshotId);
        String issuer = "";
        while (true) {
            EnvironmentDirectoryTransaction.requireCurrent(current);
            JsonObject req = new JsonObject();
            if (target != null) req.addProperty("target", target.name());
            if (reader.snapshotId() != null) req.addProperty("snapshotId", reader.snapshotId());
            req.addProperty("offset", reader.offset());
            ControlMessage reply = await(conn.request(ControlMessage.of(MessageType.ENV_MANIFEST_REQUEST, req)), current);
            requireType(reply, MessageType.ENV_MANIFEST);
            if (reader.offset() == 0) issuer = EnvironmentIdentity.verify(reply.json(), target);
            if (reader.accept(reply.json())) break;
        }
        var manifest = reader.finish();
        return new ManifestSnapshot(reader.snapshotId(), manifest.globalHash(), manifest, issuer);
    }


    /** 传输或校验失败时整文件重试一次，第二次逐块请求以兼容中途改变分块大小的服务端。 */
    private void finishFirst(ArrayDeque<PendingFile> pending, Path staging, String snapshotId,
                             EnvironmentContentReuse reuse, BooleanSupplier current, DownloadSource source) throws IOException {
        PendingFile file = pending.getFirst();
        int failures = 0;
        while (true) {
            ControlConnection remote = source.open(snapshotId, current);
            try {
                // 中转断开时，已排队的其余首块也不能再拼接到中心重试的数据中。
                boolean useFirst = failures == 0 && remote == file.remote();
                if (!useFirst) file.first().cancel(false);
                var first = useFirst ? file.first() : requestChunk(remote, snapshotId, file.path(), 0, current);
                int capacity = failures == 0 ? MAX_IN_FLIGHT - pending.size() + 1 : 1;
                downloadOne(staging, snapshotId, file.path(), file.entry(), current, first, capacity, remote);
                reuse.remember(staging, file.path(), file.entry());
                pending.removeFirst();
                return;
            } catch (IOException e) {
                if (remote != conn) {
                    // 中转快照缺失、分块失配、哈希不符都只能说明中转不可用。保留已校验的
                    // 文件，当前文件从零回源。仅中心有权宣布本轮快照已经过期。
                    LOGGER.warn("环境中转分块传输或核验失败，切换到中心服务器");
                    source.close();
                    continue;
                }
                if (e instanceof SnapshotNotFoundException) throw e;
                if (++failures > HASH_RETRY) throw new IOException("环境文件重试后仍下载失败: " + file.path(), e);
                LOGGER.warn("环境文件下载失败 (第 {} 次): {} — {}", failures, file.path(), e.getMessage());
            }
        }
    }

    /**
     * 下载单文件：循环 ENV_FILE_REQUEST 收块写入 .tmp → 校验 SHA-256 → 原子 move 就位。
     * 临时文件仅存在于本次暂存目录；finally 删除半截文件，发布前的完整复验也会
     * 拒绝意外残留，不能依赖源扫描器对 .tmp 的忽略策略来隐藏不完整下载。
     */
    private void downloadOne(Path envDir, String snapshotId, String path,
                             EnvironmentManifest.Entry entry, BooleanSupplier current,
                             CompletableFuture<ControlMessage> first, int capacity, ControlConnection remote) throws IOException {
        // 清单来自网络（服务端数据也按不可信处理）：防目录穿越，落点必须在环境目录内
        Path dest = EnvironmentContentReuse.resolveDestination(envDir, path);
        Files.createDirectories(dest.getParent());
        // 唯一临时文件避免跟随预存 .p2pdl.tmp 链接；失败残留仍由扫描器忽略。
        Path tmp = Files.createTempFile(dest.getParent(), ".p2pdl-", ".tmp");

        try {
            try (OutputStream out = Files.newOutputStream(tmp)) {
                transfer(snapshotId, path, entry.size(), out, current, first, capacity, remote);
            }

            // ---- SHA-256 校验后原子就位 ----
            String actual = Sha256.hexOfFile(tmp);
            if (!actual.equals(entry.sha256())) {
                throw new IOException("SHA-256 校验失败: " + path
                        + " 期望 " + entry.sha256() + " 实际 " + actual);
            }
            try {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // 部分文件系统不支持原子移动，降级普通替换（与 JsonUtil.writeFileAtomic 同策略）
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp); // 成功时已被 move 走，此处只清理失败残留
        }
    }

    /** 同一连接共享下行带宽，窗口内各块可能排队。按首块耗时预留半个协议超时用于抖动。 */
    static int prefetchSlots(int stride, long firstMillis) {
        long slotsByTime = Protocol.REQUEST_TIMEOUT_MILLIS / 2 / Math.max(1, firstMillis);
        int slotsBySize = Math.min(MAX_IN_FLIGHT, PREFETCH_BYTES / stride);
        return Math.max(1, (int) Math.min(slotsByTime, slotsBySize));
    }

    /**
     * 首个非末块反映服务端的实际块长，不依赖本机设置。按连续 offset 提前发请求，
     * 即使服务端乱序返回，也始终按发送顺序写入，且逐块核对快照、路径、偏移、总长、末块。
     * 分块超过预取预算时仅允许单块在途，保留对旧服自定义大分块的支持。
     */
    private void transfer(String snapshotId, String path, long total, OutputStream out, BooleanSupplier current,
                          CompletableFuture<ControlMessage> first, int capacity, ControlConnection remote) throws IOException {
        var chunks = new ArrayDeque<CompletableFuture<ControlMessage>>();
        chunks.add(first);
        long written = 0;
        long requested = 0;
        int stride = 0;
        long start = System.nanoTime();
        try {
            while (!chunks.isEmpty()) {
                ControlMessage reply = await(chunks.getFirst(), current);
                chunks.removeFirst();
                requireType(reply, MessageType.ENV_FILE_DATA);
                var json = reply.json();
                if (!snapshotId.equals(JsonUtil.getString(json, "snapshotId", ""))
                        || !path.equals(JsonUtil.getString(json, "path", ""))
                        || written != JsonUtil.getLong(json, "offset", -1L)
                        || total != JsonUtil.getLong(json, "total", -1L)) {
                    throw new IOException("ENV_FILE_DATA 应答与请求不匹配: " + path + "@" + written);
                }
                byte[] chunk = reply.binary();
                long remaining = total - written;
                boolean last = JsonUtil.getBoolean(json, "last", false);
                if (chunk.length > remaining || (chunk.length == 0 && !last)
                        || last != (chunk.length == remaining)
                        || (capacity > 1 && stride != 0 && chunk.length != Math.min(remaining, stride))) {
                    throw new IOException("环境文件分块长度或结束标记不匹配: " + path + "@" + written);
                }
                out.write(chunk);
                written += chunk.length;
                if (last) return;
                if (stride == 0 || capacity == 1) {
                    stride = chunk.length;
                    requested = written;
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    capacity = Math.min(capacity, prefetchSlots(stride, elapsed));
                }
                while (requested < total && chunks.size() < capacity) {
                    chunks.addLast(requestChunk(remote, snapshotId, path, requested, current));
                    requested += Math.min(total - requested, stride);
                }
            }
        } finally {
            chunks.forEach(future -> future.cancel(false));
        }
    }

    // ------------------------------------------------------------ 工具

    /** 在 io 线程上阻塞等待请求应答，把各种失败统一包装为 IOException。 */
    private static ControlMessage await(CompletableFuture<ControlMessage> future)
            throws IOException {
        return await(future, () -> true);
    }

    /** 轮询取消票据，网络静默时也可及时释放世界下载锁。 */
    private static ControlMessage await(CompletableFuture<ControlMessage> future, BooleanSupplier current)
            throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AWAIT_MILLIS);
        try {
            while (true) {
                EnvironmentDirectoryTransaction.requireCurrent(current);
                try {
                    return future.get(100, TimeUnit.MILLISECONDS);
                } catch (TimeoutException waiting) {
                    if (System.nanoTime() >= deadline) throw waiting;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("同步被中断", e);
        } catch (TimeoutException e) {
            throw new IOException("请求应答超时", e);
        } catch (ExecutionException e) {
            throw new IOException("请求失败: " + e.getCause(), e.getCause());
        }
    }

    /** 校验应答类型；服务端以 ERROR 应答（携带 code/message）时抛出可读异常。 */
    private static void requireType(ControlMessage reply, MessageType expected)
            throws IOException {
        if (reply.type() == expected) {
            return;
        }
        if (reply.type() == MessageType.ERROR) {
            if ("snapshot_not_found".equals(JsonUtil.getString(reply.json(), "code", ""))) {
                throw new SnapshotNotFoundException(JsonUtil.getString(reply.json(), "message", "快照已过期"));
            }
            throw new IOException("服务端返回错误: "
                    + JsonUtil.getString(reply.json(), "code", "unknown") + " — "
                    + JsonUtil.getString(reply.json(), "message", ""));
        }
        throw new IOException("意外的应答类型: " + reply.type() + " 期望 " + expected);
    }

    /** 表示服务端已回收本轮绑定的旧快照，调用方必须从清单阶段重新开始。 */
    private static final class SnapshotNotFoundException extends IOException {
        private SnapshotNotFoundException(String message) {
            super(message);
        }
    }
}
