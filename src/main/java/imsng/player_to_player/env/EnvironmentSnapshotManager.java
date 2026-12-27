package imsng.player_to_player.env;

import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 环境快照实时管理器。
 * <p>
 * WatchService 线程只负责收事件和标记 dirty，哈希、复制与 manifest 落盘全部转交
 * IO 线程池。构建使用“dirty + building”单飞状态机：任意时刻最多一轮重活；构建
 * 期间的新变化不会丢失，合并后按最短间隔补建，避免持续写盘触发无间隔重复制。
 */
public final class EnvironmentSnapshotManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env-snapshot");

    // 普通历史版本使用双重上限。大型整合包还按文件和空目录总数收紧，避免几十万条目乘以 32。
    // 正在分发或准入中的版本不强制淘汰，下载暂停超过两分钟后才参与容量回收。
    static final int MAX_SNAPSHOTS = 32;
    static final long MAX_MANIFEST_ENTRIES = 1_000_000L;
    private static final long DOWNLOAD_WINDOW = TimeUnit.MINUTES.toMillis(2);

    private final Path sourceRoot;
    private final EnvironmentPathPolicy pathPolicy;
    private final EnvironmentSnapshotStore store;
    private final long debounceMillis;
    private final long reconciliationMillis;
    private final long retentionMillis;

    private final Object stateLock = new Object();
    private final Map<String, EnvironmentSnapshot> snapshots = new ConcurrentHashMap<>();
    /** 单独记录真实请求的访问时间。定时重建和内部 current() 查询不能为全部历史版本续期。 */
    private final Map<String, Long> downloadedAt = new HashMap<>();
    private final Map<WatchKey, Path> watchDirectories = new ConcurrentHashMap<>();
    private final List<Consumer<EnvironmentSnapshot>> publicationListeners = new CopyOnWriteArrayList<>();

    private volatile EnvironmentSnapshot current;
    private volatile boolean running;
    private boolean dirty;
    private final Set<String> changedPaths = new HashSet<>();
    private boolean verifyAll = true;
    private boolean building;
    private Thread buildThread;
    /** 只在构建线程内回收。批次或构建占用期间触发的维护不能被吞掉。 */
    private boolean maintenanceDue;
    /** 启动时校验保留的历史快照需要读取大文件，和首次构建放在同一后台线程。 */
    private boolean restoreSnapshots;
    /** 最新一轮确认写入与其后的稳定发布之间，首组登录不能重新固定旧快照。 */
    private boolean pendingUploads;
    private boolean incomplete;
    private int sourceUpdateDepth;
    /** 配置回传只修改源目录中的个别文件，批次期间保留 WatchService，禁止发布半批内容。 */
    private boolean writingFiles;
    /** 防抖窗口在写入中到期时，必须在下一批抢占写权前启动构建。 */
    private boolean buildDueAfterBatch;
    /** 同一时刻只有一份静态环境允许新玩家加入。按 ID 保留，周期重建可能替换同 ID 的对象。 */
    private String admissionSnapshotId;
    /** 已经开工和等待下一轮开工的读取屏障，按构建合并，不按请求创建后台轮询线程。 */
    private CompletableFuture<EnvironmentSnapshot> activePublication;
    private CompletableFuture<EnvironmentSnapshot> nextPublication;
    private ScheduledFuture<?> debounceTask;
    /** 接管请求只加速它正在等待的一次发布。定时器代次防止取消中的旧任务清掉新的防抖窗口。 */
    private boolean takeoverWaiting;
    private long scheduleGeneration;
    private ScheduledFuture<?> maintenanceTask;
    private WatchService watchService;
    private Thread watchThread;

    /** 生产构造：1 秒防抖、60 秒校验，旧快照保留时长由配置传入。 */
    public EnvironmentSnapshotManager(Path sourceRoot, Path repositoryRoot,
                                      List<String> extraExclusions,
                                      int retentionMinutes) {
        this(sourceRoot, repositoryRoot, extraExclusions,
                Duration.ofSeconds(1), Duration.ofSeconds(60),
                Duration.ofMinutes(Math.max(10, retentionMinutes)));
    }

    /** 仅中心服使用，分发规则不会在客户端或中转端按当地管理员配置重新解释。 */
    public EnvironmentSnapshotManager(Path sourceRoot, Path repositoryRoot, List<String> extraExclusions,
                                      int retentionMinutes, EnvironmentPublisher publisher) {
        this(sourceRoot, new EnvironmentSnapshotStore(sourceRoot, repositoryRoot, extraExclusions, publisher),
                extraExclusions, Duration.ofSeconds(1), Duration.ofSeconds(60),
                Duration.ofMinutes(Math.max(10, retentionMinutes)));
    }

    /** 按实际发布的规则再次验证。拒绝渲染端专用和仅本机可读的文件，包括尝试新建的路径。 */
    public boolean allowsUpload(String path) {
        EnvironmentSnapshot active = current;
        if (active == null || !active.allowsUpload(path)) return false;
        synchronized (stateLock) {
            EnvironmentSnapshot pinned = admissionSnapshotId == null ? null : snapshots.get(admissionSnapshotId);
            return pinned == null || pinned == active || pinned.allowsUpload(path);
        }
    }

    /** 包内构造允许测试缩短时间，不向生产调用方暴露易误配的毫秒级参数。 */
    EnvironmentSnapshotManager(Path sourceRoot, Path repositoryRoot,
                               List<String> extraExclusions,
                               Duration debounce, Duration reconciliation,
                               Duration retention) {
        this(sourceRoot, new EnvironmentSnapshotStore(sourceRoot, repositoryRoot, extraExclusions),
                extraExclusions, debounce, reconciliation, retention);
    }

    EnvironmentSnapshotManager(Path sourceRoot, EnvironmentSnapshotStore store,
                               List<String> extraExclusions, Duration debounce, Duration reconciliation, Duration retention) {
        this.sourceRoot = sourceRoot.toAbsolutePath().normalize();
        this.pathPolicy = EnvironmentPathPolicy.create(extraExclusions);
        this.store = store;
        this.debounceMillis = Math.max(0L, debounce.toMillis());
        this.reconciliationMillis = Math.max(1L, reconciliation.toMillis());
        this.retentionMillis = Math.max(1L, retention.toMillis());
    }

    /** 启动监听并异步构建首份快照；幂等。 */
    public void start() {
        synchronized (stateLock) {
            if (running) {
                return;
            }
            running = true;
            dirty = true;
            restoreSnapshots = true;
            verifyAll = true;
        }
        try {
            Files.createDirectories(sourceRoot);
            startWatcher();
            scheduleBuild(0L);
            maintenanceTask = ThreadPools.scheduler().scheduleWithFixedDelay(
                    this::runMaintenance,
                    reconciliationMillis, reconciliationMillis, TimeUnit.MILLISECONDS);
        } catch (IOException e) {
            stop();
            throw new IllegalStateException("环境快照管理器启动失败: " + sourceRoot, e);
        }
    }

    /** 和下载、监听共用同一份含实际世界路径的排除规则。 */
    public EnvironmentPathPolicy pathPolicy() { return pathPolicy; }

    /** 供登录线程非阻塞查询，无需持锁等待磁盘 IO。 */
    public boolean hasPendingUploads() {
        synchronized (stateLock) {
            return writingFiles || pendingUploads || incomplete;
        }
    }

    /** 当前已原子发布的完整快照；首轮构建完成前为 null。 */
    public EnvironmentSnapshot current() {
        EnvironmentSnapshot snapshot = current;
        if (snapshot != null) {
            snapshot.touch();
        }
        return snapshot;
    }

    /**
     * 将允许加入的快照纳入回收保护。选择和过期摘除共用一把锁，保留的是整份清单及其
     * 引用的所有 Blob。替换时刷新旧版本访问时间，让已经拿到旧票据的在途下载有时间结束。
     * 未知版本不能撤销现有保护。传 null 只释放保护。
     */
    public boolean pinForAdmission(String snapshotId) {
        synchronized (stateLock) {
            if (snapshotId != null && !snapshots.containsKey(snapshotId)) return false;
            if (admissionSnapshotId != null) {
                EnvironmentSnapshot prior = snapshots.get(admissionSnapshotId);
                if (prior != null && !admissionSnapshotId.equals(snapshotId)) rememberDownload(prior);
            }
            admissionSnapshotId = snapshotId;
            return true;
        }
    }

    /**
     * 换主时等待此前已确认的文件更新进入不可变快照。若更新发生在正在构建的一轮之后，
     * 必须等下一轮。调用方可给自己的副本设超时，不会取消其他等待者或阻塞 Netty 线程。
     */
    public CompletableFuture<EnvironmentSnapshot> publishedAfterUpdates() {
        return awaitPublication(false);
    }

    /**
     * 已经当选的计算服正在等待最新存档。只把尚未开始的防抖构建提前，不能返回旧内容或
     * 穿过批量写入、目录替换、校验重试等屏障。相同发布代次的后续请求共用原来的构建。
     */
    public CompletableFuture<EnvironmentSnapshot> publishedForTakeover() {
        return awaitPublication(true);
    }

    private CompletableFuture<EnvironmentSnapshot> awaitPublication(boolean takeover) {
        synchronized (stateLock) {
            if (!running) return CompletableFuture.failedFuture(new IOException("环境服务已停止"));
            if (dirty || writingFiles || sourceUpdateDepth > 0
                    || (!building && (verifyAll || incomplete || pendingUploads))) {
                // 失败后的首个读取必须重试校验，不能把上一次的磁盘内容当作已确认更新返回。
                dirty = true;
                if (nextPublication == null) nextPublication = new CompletableFuture<>();
                boolean expedite = takeover && !incomplete && !takeoverWaiting;
                if (expedite) takeoverWaiting = true;
                if (!building && sourceUpdateDepth == 0) {
                    if (writingFiles) {
                        if (expedite) buildDueAfterBatch = true;
                    } else if (debounceTask == null || expedite) {
                        scheduleBuildLocked(expedite ? 0L : debounceMillis);
                    }
                }
                return nextPublication.copy();
            }
            if (building) return activePublication.copy();
            return CompletableFuture.completedFuture(current());
        }
    }

    /**
     * 订阅后续发布的不同版本，不补发当前版本；调用方可先订阅再读取 current()。
     * 回调在构建 IO 线程执行，应只排队广播/更新任务；单个监听器异常不影响发布或
     * 其他监听器。关闭订阅后不再接收新一轮发布，已经执行中的回调可能仍会完成。
     */
    public AutoCloseable onPublished(Consumer<EnvironmentSnapshot> listener) {
        java.util.Objects.requireNonNull(listener, "listener");
        publicationListeners.add(listener);
        return () -> publicationListeners.remove(listener);
    }

    /** 首次请求允许不指定 ID，在锁内读取并登记，防止刚选中的版本被换出。 */
    EnvironmentSnapshot currentForDownload() {
        synchronized (stateLock) {
            if (current != null) rememberDownload(current);
            return current;
        }
    }

    /** 按 ID 查找仍在保留期内的快照。 */
    public EnvironmentSnapshot find(String snapshotId) {
        if (snapshotId == null || snapshotId.isBlank()) {
            return null;
        }
        synchronized (stateLock) {
            EnvironmentSnapshot snapshot = snapshots.get(snapshotId);
            if (snapshot != null) {
                rememberDownload(snapshot);
            }
            return snapshot;
        }
    }

    /** 调用方已持有 stateLock，同一快照的所有分页和分块只更新同一条记录。 */
    private void rememberDownload(EnvironmentSnapshot snapshot) {
        snapshot.touch();
        downloadedAt.put(snapshot.snapshotId(), snapshot.lastAccessMillis());
    }

    public EnvironmentManifest.Entry entry(EnvironmentSnapshot snapshot, String path)
            throws IOException {
        return store.entry(snapshot, path);
    }

    public byte[] readChunk(EnvironmentSnapshot snapshot, String path,
                            long offset, int maxBytes) throws IOException {
        synchronized (stateLock) {
            if (snapshot != null && snapshots.containsKey(snapshot.snapshotId())) rememberDownload(snapshot);
        }
        return store.readChunk(snapshot, path, offset, maxBytes);
    }

    /** 外部组件可主动请求刷新；多次调用会被防抖合并。 */
    public void requestRefresh() {
        requestRefresh(Set.of(), true);
    }

    private void requestRefresh(Set<String> paths, boolean fullVerification) {
        synchronized (stateLock) {
            if (!running) {
                return;
            }
            dirty = true;
            changedPaths.addAll(paths);
            verifyAll |= fullVerification;
            if (building || writingFiles || sourceUpdateDepth > 0) {
                return;
            }
            // 以首个事件为窗口起点，不因连续新事件无限推迟构建。
            if (debounceTask == null) scheduleBuildLocked(debounceMillis);
        }
    }

    /**
     * 单次客户端配置回传。写入方把真正持久化的清单路径加入传入集合；即使后续文件失败，
     * 也要在 finally 发布已提交部分。磁盘写入不占状态锁，旧快照仍能正常分块下载。
     */
    public void applyFileBatch(Consumer<Set<String>> writer) throws InterruptedException {
        Set<String> changes = new HashSet<>();
        synchronized (stateLock) {
            while (running && (building || writingFiles || sourceUpdateDepth > 0)) {
                stateLock.wait();
            }
            if (!running) throw new IllegalStateException("环境服务已停止");
            writingFiles = true;
        }
        try {
            writer.accept(changes);
        } finally {
            synchronized (stateLock) {
                writingFiles = false;
                if (running) {
                    changedPaths.addAll(changes);
                    dirty |= !changes.isEmpty();
                    pendingUploads |= !changes.isEmpty();
                    // 以首批为窗口起点，持续回传也不能无限重置防抖计时。
                    if (buildDueAfterBatch) {
                        buildDueAfterBatch = false;
                        // 接管可能发生在原定时器到期前。后续任务不能重复启动这一批。
                        if (debounceTask != null) debounceTask.cancel(false);
                        beginBuild();
                    } else if (dirty && debounceTask == null) {
                        scheduleBuildLocked(debounceMillis);
                    }
                }
                stateLock.notifyAll();
            }
        }
    }

    /**
     * 开始一轮外部批量更新（中转端从上级同步时使用）。本方法在 IO 线程调用，可等待
     * 当前构建/维护结束；门控期间 WatchService 仍记录 dirty，但不会发布中间状态。
     */
    public void beginSourceUpdate() throws InterruptedException {
        synchronized (stateLock) {
            while (running && (building || writingFiles)) {
                stateLock.wait();
            }
            sourceUpdateDepth++;
            if (debounceTask != null) {
                debounceTask.cancel(false);
                debounceTask = null;
            }
            if (sourceUpdateDepth == 1) {
                // Windows WatchService 的目录句柄会阻止根目录重命名。事务安装前必须
                // 关闭监听而不仅是取消构建；失败恢复或成功安装后都重新注册新目录。
                closeWatcher();
            }
        }
    }

    /**
     * 结束外部批量更新。
     *
     * @param publish true 表示整轮更新成功，立即构建；false 表示失败，丢弃本轮变化标记，
     *                继续提供上一份不可变快照，等待下一次完整同步
     */
    public void endSourceUpdate(boolean publish) {
        CompletableFuture<EnvironmentSnapshot> abandoned = null;
        synchronized (stateLock) {
            if (sourceUpdateDepth <= 0) {
                throw new IllegalStateException("endSourceUpdate 调用次数超过 beginSourceUpdate");
            }
            sourceUpdateDepth--;
            if (sourceUpdateDepth == 0) {
                if (running) {
                    try { startWatcher(); }
                    catch (IOException error) {
                        LOGGER.warn("重建环境目录监听失败，暂由周期校验追赶", error);
                    }
                }
                dirty = publish;
                changedPaths.clear();
                verifyAll = true; // 批量替换期间监听已关闭，无法安全定向复用。
                if (running && publish) {
                    scheduleBuildLocked(0L);
                } else {
                    abandoned = nextPublication;
                    nextPublication = null;
                    takeoverWaiting = false;
                }
                stateLock.notifyAll();
            }
        }
        if (abandoned != null) abandoned.completeExceptionally(new IOException("环境整批替换未发布"));
    }

    /** 停止监听和待执行任务；正在运行的构建结束后会因 running=false 放弃发布。 */
    public void stop() {
        WatchService watcher;
        Thread writer;
        CompletableFuture<EnvironmentSnapshot> pending;
        CompletableFuture<EnvironmentSnapshot> active;
        synchronized (stateLock) {
            if (!running && watchService == null) {
                return;
            }
            running = false;
            writer = buildThread;
            admissionSnapshotId = null;
            downloadedAt.clear();
            buildDueAfterBatch = false;
            pending = nextPublication;
            takeoverWaiting = false;
            active = activePublication;
            nextPublication = null;
            dirty = false;
            changedPaths.clear();
            if (debounceTask != null) {
                debounceTask.cancel(false);
                debounceTask = null;
            }
            if (maintenanceTask != null) {
                maintenanceTask.cancel(false);
                maintenanceTask = null;
            }
            watcher = watchService;
            watchService = null;
            stateLock.notifyAll();
        }
        if (pending != null) pending.completeExceptionally(new IOException("环境服务已停止"));
        if (active != null) active.completeExceptionally(new IOException("环境服务已停止"));
        if (watcher != null) {
            try {
                watcher.close();
            } catch (IOException e) {
                LOGGER.debug("关闭环境目录监听器失败", e);
            }
        }
        watchDirectories.clear();
        // 正常停服后目录可能立即被释放或重新安装。等待末轮磁盘操作完成，且不能在回调中等待自身。
        if (writer != null && writer != Thread.currentThread()) {
            try {
                writer.join(5000);
                if (writer.isAlive()) LOGGER.warn("环境构建仍未结束，请暂缓重用其目录");
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private void scheduleBuild(long delayMillis) {
        synchronized (stateLock) {
            if (running) {
                scheduleBuildLocked(delayMillis);
            }
        }
    }

    private void scheduleBuildLocked(long delayMillis) {
        if (debounceTask != null) {
            debounceTask.cancel(false);
        }
        long generation = ++scheduleGeneration;
        debounceTask = ThreadPools.scheduler().schedule(() -> {
            synchronized (stateLock) {
                // cancel(false) 时旧任务可能已启动并正在等同一把锁，不能消费下一批的事件。
                if (generation == scheduleGeneration && debounceTask != null) beginBuild();
            }
        }, delayMillis, TimeUnit.MILLISECONDS);
    }

    private void beginBuild() {
        Set<String> changes;
        boolean fullVerification;
        boolean maintenance;
        synchronized (stateLock) {
            debounceTask = null;
            if (running && writingFiles && dirty) buildDueAfterBatch = true;
            if (!running || building || writingFiles
                    || sourceUpdateDepth > 0 || !dirty) {
                return;
            }
            dirty = false;
            building = true;
            activePublication = nextPublication == null ? new CompletableFuture<>() : nextPublication;
            nextPublication = null;
            takeoverWaiting = false;
            changes = Set.copyOf(changedPaths);
            changedPaths.clear();
            fullVerification = verifyAll;
            verifyAll = false;
            maintenance = maintenanceDue;
            maintenanceDue = false;
            // 在释放状态锁前发布线程引用，避免 stop 在标记构建与线程启动之间漏掉末轮写入。
            buildThread = ThreadPools.startBlocking("environment-snapshot",
                    () -> buildOnce(changes, fullVerification, maintenance));
        }
    }

    private void buildOnce(Set<String> changes, boolean fullVerification, boolean maintenance) {
        CompletableFuture<EnvironmentSnapshot> publication = activePublication;
        EnvironmentSnapshot result = null;
        Exception failure = null;
        try {
            boolean initial = restoreSnapshots;
            if (initial) {
                var restored = store.loadSnapshots(MAX_SNAPSHOTS, MAX_MANIFEST_ENTRIES);
                synchronized (stateLock) {
                    if (!running) return;
                    snapshots.putAll(restored);
                    restoreSnapshots = false;
                }
            }
            if (!running) return;
            long started = System.nanoTime();
            EnvironmentSnapshot built = store.buildSnapshot(changes, fullVerification);
            if (running) {
                EnvironmentSnapshot previous = current;
                var delayed = store.deferredPaths();
                synchronized (stateLock) {
                    if (!running) return;
                    incomplete = !delayed.isEmpty();
                    if (!incomplete) pendingUploads = false;
                    snapshots.put(built.snapshotId(), built);
                    current = built;
                }
                // 普通读取仍能取得其余文件的更新，只有要求新鲜数据的接管请求需要失败重试。
                if (!delayed.isEmpty()) failure = new IOException("尚有环境文件未能稳定读取: " + delayed.iterator().next());
                result = built;
                if (initial || maintenance || previous != built) {
                    try { cleanupExpiredSnapshots(initial || maintenance); }
                    catch (IOException | RuntimeException error) {
                        LOGGER.warn("环境快照回收失败，下个周期重试", error);
                    }
                }
                if (previous == null || !previous.snapshotId().equals(built.snapshotId())) {
                    EnvironmentSnapshotStore.BuildStats stats = store.lastBuildStats();
                    LOGGER.info("环境快照已发布: id={} 文件数={} 复制文件={} 复制字节={} 复用文件={} 耗时={}ms",
                            built.snapshotId(), built.manifest().files().size(), stats.copiedFiles(),
                            stats.copiedBytes(), stats.reusedFiles(),
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    for (Consumer<EnvironmentSnapshot> listener : publicationListeners) {
                        try { listener.accept(built); }
                        catch (RuntimeException error) { LOGGER.warn("环境发布监听器执行失败", error); }
                    }
                }
            }
        } catch (Exception e) {
            failure = e;
            // 失败时绝不清空 current：已经发布的上一版仍可继续服务正在加入的客户端。
            LOGGER.error("环境快照构建失败，继续保留上一有效版本", e);
            // 已消费的事件不能在失败后丢失；下一次重试/维护扩大校验范围。
            synchronized (stateLock) { verifyAll = true; incomplete = true; }
        } finally {
            synchronized (stateLock) {
                building = false;
                buildThread = null;
                activePublication = null;
                stateLock.notifyAll();
                if (running && dirty) {
                    scheduleBuildLocked(takeoverWaiting && !incomplete ? 0L : debounceMillis);
                } else if (running && incomplete) {
                    // 文件解除独占时不一定有新事件，短暂等待后主动重试，避免打开失败时忙循环。
                    dirty = true;
                    scheduleBuildLocked(Math.max(1000L, debounceMillis));
                }
            }
            // 完成 future 可能同步触发外部回调，必须在状态锁之外且已解除构建门控后执行。
            if (failure != null) publication.completeExceptionally(failure);
            else if (result == null) publication.completeExceptionally(new IOException("环境服务已停止"));
            else publication.complete(result);
        }
    }

    /** 60 秒兜底校验 + 旧版本/孤儿 Blob 回收。 */
    private void runMaintenance() {
        synchronized (stateLock) {
            if (!running) return;
            maintenanceDue = true;
            // 只记录任务，由同一轮后台构建校验并回收。周期线程不会被磁盘遍历长时间占用。
            requestRefresh(Set.of(), true);
        }
    }

    private void cleanupExpiredSnapshots(boolean maintenance) throws IOException {
        long now = System.currentTimeMillis();
        long cutoff = now - retentionMillis;
        long downloadCutoff = now - Math.min(DOWNLOAD_WINDOW, retentionMillis);
        List<EnvironmentSnapshot> expired = new ArrayList<>();
        List<EnvironmentSnapshot> retained;
        synchronized (stateLock) {
            downloadedAt.values().removeIf(time -> time < downloadCutoff);
            long entries = snapshots.values().stream().mapToLong(EnvironmentSnapshotManager::entryCount).sum();
            if (!maintenance && snapshots.size() <= MAX_SNAPSHOTS && entries <= MAX_MANIFEST_ENTRIES) return;
            // 版本切换和读取在同一把锁内选定，磁盘清理在锁外执行。按旧到新淘汰，优先保护组和下载。
            List<EnvironmentSnapshot> oldest = new ArrayList<>(snapshots.values());
            oldest.sort(Comparator.comparingLong(EnvironmentSnapshot::lastAccessMillis)
                    .thenComparingLong(EnvironmentSnapshot::createdAtMillis));
            for (EnvironmentSnapshot snapshot : oldest) {
                String id = snapshot.snapshotId();
                if (snapshot == current || id.equals(admissionSnapshotId) || downloadedAt.containsKey(id)) continue;
                if (snapshot.lastAccessMillis() >= cutoff && snapshots.size() <= MAX_SNAPSHOTS
                        && entries <= MAX_MANIFEST_ENTRIES) continue;
                snapshots.remove(id);
                entries -= entryCount(snapshot);
                expired.add(snapshot);
            }
            retained = List.copyOf(snapshots.values());
        }
        for (EnvironmentSnapshot snapshot : expired) store.deleteSnapshotManifest(snapshot.snapshotId());
        if (maintenance) {
            store.deleteUnreferencedBlobs(retained);
            store.cleanupStaging(cutoff);
        } else if (!expired.isEmpty()) {
            store.deleteReleasedBlobs(expired, retained);
        }
        if (!expired.isEmpty()) LOGGER.info("环境快照回收完成，移除 {} 份，保留 {} 份", expired.size(), retained.size());
    }

    static long entryCount(EnvironmentSnapshot snapshot) {
        return (long) snapshot.manifest().files().size() + snapshot.manifest().emptyDirectories().size();
    }

    /** 每个监听线程只使用创建时的 watcher，避免旧线程在关闭时误接管新 watcher。 */
    private void watchLoop(WatchService watcher) {
        while (running && watcher == watchService) {
            try {
                WatchKey key = watcher.take();
                Path directory = watchDirectories.get(key);
                if (directory == null) {
                    key.reset();
                    continue;
                }
                Set<String> paths = new HashSet<>();
                boolean fullVerification = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        fullVerification = true;
                        continue;
                    }
                    Object context = event.context();
                    if (!(context instanceof Path childName)) {
                        continue;
                    }
                    Path changed = directory.resolve(childName);
                    String relative = pathPolicy.normalize(
                            sourceRoot.relativize(changed).toString());
                    if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE
                            && Files.isDirectory(changed, java.nio.file.LinkOption.NOFOLLOW_LINKS) && pathPolicy.includesDirectory(relative)) {
                        try { registerAllDirectories(changed); }
                        catch (IOException unavailable) {
                            // 子目录可能在事件出队前已被替换。始终处理本批其余事件并重置 key。
                            fullVerification = true;
                            LOGGER.debug("新增环境目录暂时不能监听: {}", relative, unavailable);
                        }
                    }
                    if (pathPolicy.includes(relative)) {
                        paths.add(relative);
                    }
                }
                if (!key.reset()) {
                    watchDirectories.remove(key);
                    fullVerification = true;
                }
                if (watcher == watchService && (!paths.isEmpty() || fullVerification)) {
                    requestRefresh(paths, fullVerification);
                }
            } catch (ClosedWatchServiceException ignored) {
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                if (running) {
                    LOGGER.warn("处理环境目录变化事件失败，将等待后续事件/周期校验", e);
                }
            }
        }
    }

    private void startWatcher() throws IOException {
        WatchService watcher = FileSystems.getDefault().newWatchService();
        watchService = watcher;
        try {
            registerAllDirectories(sourceRoot);
            watchThread = ThreadPools.namedFactory("p2p-env-watch").newThread(() -> watchLoop(watcher));
            watchThread.start();
        } catch (IOException error) {
            closeWatcher();
            throw error;
        }
    }

    private void closeWatcher() {
        WatchService watcher = watchService;
        watchService = null;
        if (watcher != null) {
            try { watcher.close(); }
            catch (IOException error) { LOGGER.warn("关闭环境目录监听器失败", error); }
        }
        watchDirectories.clear();
    }

    private void registerAllDirectories(Path start) throws IOException {
        WatchService watcher = watchService;
        if (watcher == null || !Files.isDirectory(start)) {
            return;
        }
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                String relative = pathPolicy.normalize(
                        sourceRoot.relativize(directory).toString());
                if (attributes.isSymbolicLink() || attributes.isOther() ||
                        (!relative.isEmpty() && !pathPolicy.includesDirectory(relative))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                WatchKey key = directory.register(watcher,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_DELETE);
                watchDirectories.put(key, directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
