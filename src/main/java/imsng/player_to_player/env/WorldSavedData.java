package imsng.player_to_player.env;

import imsng.player_to_player.env.EnvironmentManifest.Entry;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * 子服重新打开世界前，按文件核对上次中心版本、本地磁盘和本次中心版本。
 * 不直接替换 data 目录，它还包含强制加载票、地图、原版全局状态和模组私有文件。
 * 数据文件只在独占运行目录、世界尚未打开时安装。运行期间只根据中心回执推进基线。
 */
public final class WorldSavedData {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/saved-data");
    public static final String INDEX = ".p2p-saved-data.json";
    public static final String CONFLICTS = ".p2p-saved-data-conflicts";

    private WorldSavedData() { }

    /** 识别实际维度 data 下的扩展存档及自建数据目录。此判定不授予上传权限。 */
    public static boolean isManaged(String path, String worldPath) {
        String prefix = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath) + "/";
        return path != null && path.startsWith(prefix) && managedRelative(path.substring(prefix.length()));
    }

    // 原版专用目录由各自的持久化通道处理。规则按完整目录名判断，
    // 避免用 "data" 之类的字符串前缀误伤 data_extra 等模组目录。
    private static final Set<String> RESERVED = Set.of("playerdata", "players", "stats", "advancements",
            "datapacks", "serverconfig", "region", "entities", "poi", "dimensions", "dimension",
            "generated", "config", "logs", "backups", "mods", "libraries", "resources");
    private static final EnvironmentPathPolicy POLICY = EnvironmentPathPolicy.create(List.of());

    private static boolean customDirectory(String folder) {
        String name = folder.toLowerCase(Locale.ROOT);
        return !name.startsWith(".") && !RESERVED.contains(name) && !name.matches("dim-?\\d*");
    }

    private static boolean managedRelative(String relative) {
        int slash = relative.indexOf('/');
        // 生电模组常把规则放在存档根目录；只接纳常见配置/数据后缀，绝不接管 level.dat 等原版文件。
        if (slash < 0) {
            String name = relative.toLowerCase(Locale.ROOT);
            return !name.startsWith(".") && !name.contains("\\") && !name.contains(":")
                    && SavedDataPaths.configFile(name)
                    && POLICY.includes("world/" + name);
        }
        if (slash == 0 || relative.contains("\\") || relative.contains(":")) return false;
        String folder = relative.substring(0, slash);
        String data = SavedDataPaths.dataPath(relative);
        if ((data == null && !customDirectory(folder)) || !POLICY.includes("world/" + relative)) return false;
        for (String part : relative.split("/", -1)) {
            if (part.isBlank() || part.startsWith(".") || part.endsWith(".") || part.endsWith(" ")) return false;
        }
        if (data != null && !SavedDataPaths.extension(data)) return false;
        return EnvironmentUploadStore.allowed(relative, List.of(folder));
    }

    /**
     * 记录新建存档时从预检环境复制的内容。登录版本可能已被在线组固定，稍后中心最新快照中
     * 缺失的旧文件必须能识别为已删除，不能和升级前没有基线的本机独有文件混淆。
     */
    public static void recordInitial(Path save) throws IOException {
        EnvironmentDirectoryTransaction.validateRoot(save);
        if (Files.notExists(save, LinkOption.NOFOLLOW_LINKS)) return;
        Map<String, Entry> initial = new TreeMap<>();
        visitDocuments(save, path -> initial.put(path, inspect(save, path)), () -> true);
        if (!initial.isEmpty()) write(save, initial, Set.of());
    }

    @FunctionalInterface private interface Visitor { void accept(String path) throws IOException; }

    /** 只遍历扩展目录和维度 data 树。地形、实体、POI 等大目录必须在遍历前剪枝。 */
    private static void visitDocuments(Path save, Visitor visitor, BooleanSupplier current) throws IOException {
        Files.walkFileTree(save, new SimpleFileVisitor<>() {
            private String name(Path path) { return save.relativize(path).toString().replace('\\', '/'); }

            @Override public FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                EnvironmentDirectoryTransaction.requireCurrent(current);
                if (dir.equals(save)) return FileVisitResult.CONTINUE;
                String path = name(dir);
                String first = path.substring(0, path.indexOf('/') < 0 ? path.length() : path.indexOf('/'));
                if (attrs.isSymbolicLink() || attrs.isOther()
                        || !(customDirectory(first) || SavedDataPaths.inDimension(first.toLowerCase(Locale.ROOT)))
                        || !POLICY.includesDirectory("world/" + path)) return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                if (attrs.isRegularFile() && !attrs.isSymbolicLink() && !attrs.isOther()) {
                    String name = name(file);
                    if (managedRelative(name)) visitor.accept(name);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 有些世界标识在第一名玩家登录中心时才生成，可能迟于最初的环境预检。只在启动前
     * 从计算角色已获准读取的最新清单中取值；旧清单缺项不是删除指令，标识也不进入回传表。
     * 除已验证的 Xaero 标识外，要求服主写明文件全名，声明父目录不能扩大到其它文本文件。
     */
    private static boolean startupMarker(String relative, String path, List<String> centerPaths) {
        if (relative.contains("/") || relative.contains("\\") || relative.startsWith(".")) return false;
        String name = relative.toLowerCase(Locale.ROOT);
        if (!name.endsWith(".id") && !name.endsWith(".txt")) return false;
        if (!relative.equals("xaeromap.txt") && !centerPaths.contains(path)) return false;
        return POLICY.includes("world/" + relative) && EnvironmentUploadStore.allowed(path, List.of(path));
    }

    private static boolean readOnly(String path, List<String> centerPaths, List<String> writablePaths) {
        return EnvironmentUploadStore.allowed(path, centerPaths) && !EnvironmentUploadStore.allowed(path, writablePaths);
    }

    /** 返回完整的网络清单路径，便于替换静态启动清单中可能已经落后的 data 条目。 */
    public static synchronized Map<String, Entry> startupFiles(Path save, String worldPath) throws IOException {
        String world = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath);
        Index index = read(save);
        if (!index.installing().isEmpty()) throw new IOException("模组数据安装尚未完成，拒绝上传不完整的存档");
        Map<String, Entry> result = new TreeMap<>();
        index.files().forEach((path, entry) -> {
            if (managedRelative(path)) result.put(world + "/" + path, entry);
        });
        return result;
    }

    /** 只记录中心已确认的字节摘要。回执飞行期间模组可能已经再次保存，不得重读本地当成已提交。 */
    public static synchronized void acknowledge(Path save, String worldPath, String path, Entry entry) throws IOException {
        acknowledgeBatch(save, worldPath, Collections.singletonMap(path, entry));
    }

    /** 每批回执只刷一次索引。删除用 null 表示，普通配置和根目录文件没有存档索引。 */
    public static synchronized void acknowledgeBatch(Path save, String worldPath,
                                                      Map<String, Entry> changes) throws IOException {
        if (changes.keySet().stream().noneMatch(path -> isManaged(path, worldPath))) return;
        Index index = read(save);
        if (!index.installing().isEmpty()) throw new IOException("模组数据安装尚未完成，拒绝推进上传基线");
        Map<String, Entry> files = new TreeMap<>(index.files());
        int prefix = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath).length() + 1;
        changes.forEach((path, entry) -> {
            if (!isManaged(path, worldPath)) return;
            if (entry == null) files.remove(path.substring(prefix));
            else files.put(path.substring(prefix), entry);
        });
        if (!files.equals(index.files())) write(save, files, Set.of());
    }

    @FunctionalInterface
    interface Download {
        void prepare(Path staging, EnvironmentManifest changed) throws IOException;
    }

    /**
     * 先收齐并校验所有变化文件，再写安装意图并逐文件原子替换。若进程中途退出，下次启动
     * 必须重新核对意图中的每个路径，即使中心已回退至原版，也不能把部分安装当作新本地修改。
     */
    static synchronized void refresh(Path save, String worldPath, EnvironmentManifest latest,
                                     BooleanSupplier current, Download download) throws IOException {
        refresh(save, worldPath, latest, current, download, List.of(), List.of());
    }

    static synchronized void refresh(Path save, String worldPath, EnvironmentManifest latest,
                                     BooleanSupplier current, Download download,
                                     List<String> centerPaths, List<String> writablePaths) throws IOException {
        refresh(save, worldPath, latest, current, download, centerPaths, writablePaths, false);
    }

    static synchronized void refresh(Path save, String worldPath, EnvironmentManifest latest,
                                     BooleanSupplier current, Download download, List<String> centerPaths,
                                     List<String> writablePaths, boolean shared) throws IOException {
        String prefix = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath) + "/";
        Index base = read(save);
        Map<String, Entry> desired = new TreeMap<>();
        var markers = new TreeMap<String, Entry>();
        latest.files().forEach((path, entry) -> {
            if (!path.startsWith(prefix)) return;
            String relative = path.substring(prefix.length());
            if (managedRelative(relative) || (shared && SavedDataPaths.sharedVanilla(relative)))
                desired.put(relative, entry);
            else if (startupMarker(relative, path, centerPaths))
                markers.put(relative, entry);
        });
        Set<String> paths = new TreeSet<>(base.files().keySet());
        paths.addAll(base.installing());
        paths.addAll(desired.keySet());
        paths.addAll(markers.keySet());
        // 同机旧主的地图和命令存储可能既不在这次清单中也没有旧索引。先按正常冲突流程保留副本，
        // 再移出活动目录。关闭共享时仅忘记共享基线，绝不撤销原版文件。
        if (shared) {
            Path data = EnvironmentContentReuse.resolveDestination(save, "data");
            if (Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
                try (var files = Files.newDirectoryStream(data, "*.dat")) {
                    for (Path file : files) {
                        String path = "data/" + file.getFileName();
                        if (SavedDataPaths.sharedVanilla(path)) paths.add(path);
                    }
                }
            }
        } else {
            paths.removeIf(SavedDataPaths::sharedVanilla);
        }
        // 中心从未发布过的本机新文件既没有基线也不会出现在远端清单。只读树仍须逐个归档；
        // 允许写入的子树与未声明目录继续保留旧主端未确认的进度。
        if (centerPaths.stream().anyMatch(path -> prefix.startsWith(path + "/")
                || path.startsWith(prefix))) {
            visitDocuments(save, path -> {
                if (readOnly(prefix + path, centerPaths, writablePaths)) paths.add(path);
            }, current);
        }
        Map<String, Entry> changed = new TreeMap<>();
        Map<String, Entry> observed = new TreeMap<>();
        Set<Path> destinations = new HashSet<>();
        for (String path : paths) {
            // Windows 上大小写不同的两个清单路径可能指向同一文件，不能先安装再作为旧路径删除。
            if (!destinations.add(save.resolve(path)))
                throw new IOException("模组存档在当前文件系统存在同名路径: " + path);
            Entry remote = markers.getOrDefault(path, desired.get(path));
            Entry local = inspect(save, path);
            if (Objects.equals(remote, local)) continue;
            // 仅本地发生变化时保留未上传的文件；中心版本仍作为下一次 CAS 的基础。
            // 存档丢失则从中心修复，不能把启动前的不完整缓存反传为删除操作。
            // 显式声明为中心维护的文件需在升主前恢复权威内容。即便仅本机改过，也先走下方
            // 的冲突备份再替换。更细粒度的可回传路径仍保留未交付的本地进度。
            boolean readOnly = markers.containsKey(path) || (shared && SavedDataPaths.sharedVanilla(path))
                    || readOnly(prefix + path, centerPaths, writablePaths);
            if (!readOnly && local != null && Objects.equals(base.files().get(path), remote)
                    && !base.installing().contains(path)) continue;
            observed.put(path, local);
            if (remote != null) changed.put(prefix + path, remote);
        }
        EnvironmentDirectoryTransaction.requireCurrent(current);
        if (observed.isEmpty()) {
            if (!base.files().equals(desired) || !base.installing().isEmpty()) write(save, desired, Set.of());
            return;
        }
        Path staging = Files.createTempDirectory(save, ".p2p-data-stage-");
        try {
            if (!changed.isEmpty()) {
                var expected = new EnvironmentManifest(changed);
                download.prepare(staging, expected);
                EnvironmentDirectoryTransaction.verify(staging, expected);
            }
            EnvironmentDirectoryTransaction.requireCurrent(current);
            // 启动标识逐次与中心比较，旧副本按摘要保留。即使上次安装被中断，也不依赖任何
            // 本地标识基线。索引只收录原有受管记录，避免把只读身份误作下一轮的删除或回传。
            var installing = new TreeSet<>(observed.keySet());
            installing.removeAll(markers.keySet());
            write(save, base.files(), installing);
            for (String path : observed.keySet()) {
                EnvironmentDirectoryTransaction.requireCurrent(current);
                Entry local = observed.get(path);
                if (!Objects.equals(inspect(save, path), local))
                    throw new IOException("模组存档在准备时被其他进程修改: " + path);
                Path file = EnvironmentContentReuse.resolveDestination(save, path);
                if (local != null && !local.equals(base.files().get(path))) {
                    // 首次升级没有基线，或双方都改过。原样保留本地副本，不猜测二进制 NBT 的合并规则。
                    String preserved = CONFLICTS + "/" + local.sha256() + "/" + path;
                    Path backup = EnvironmentContentReuse.resolveDestination(save, preserved);
                    Files.createDirectories(backup.getParent());
                    if (Files.notExists(backup, LinkOption.NOFOLLOW_LINKS)) {
                        // 只有完整文件才能占用内容摘要对应的备份名，断电后残留的半份不阻塞重试。
                        Path copy = Files.createTempFile(staging, ".conflict-", ".tmp");
                        Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
                        if (!Sha256.hexOfFile(copy).equals(local.sha256()))
                            throw new IOException("模组冲突副本在复制期间发生变化: " + path);
                        replace(copy, backup);
                    }
                    if (!local.equals(inspect(save, preserved)))
                        throw new IOException("模组冲突副本校验失败: " + backup);
                    LOGGER.warn("中心模组数据已更改，保留本地冲突副本: {}", backup);
                }
                if (!changed.containsKey(prefix + path)) Files.delete(file);
                else {
                    Files.createDirectories(file.getParent());
                    replace(staging.resolve(prefix + path), file);
                }
            }
            write(save, desired, Set.of());
        } finally {
            EnvironmentDirectoryTransaction.deleteTree(staging);
        }
    }

    private static Entry inspect(Path save, String relative) throws IOException {
        Path file = EnvironmentContentReuse.resolveDestination(save, relative);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("模组存档不可读: " + relative);
        return new Entry(Sha256.hexOfFile(file), Files.size(file));
    }

    /** 基线随真实存档一起隔离、恢复。任何非法路径、截断或摘要不符均停止安装，避免误删。 */
    private record Index(Map<String, Entry> files, Set<String> installing, String digest) { }

    private static Index read(Path save) throws IOException {
        EnvironmentDirectoryTransaction.validateRoot(save);
        Path file = EnvironmentContentReuse.resolveDestination(save, INDEX);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return new Index(Map.of(), Set.of(), "");
        try {
            Index index = JsonUtil.readFile(file, Index.class);
            if (index == null || !digest(index.files(), index.installing()).equals(index.digest())
                    || !index.installing().stream().allMatch(WorldSavedData::indexed)
                    || !index.files().keySet().stream().allMatch(WorldSavedData::indexed))
                throw new IOException("模组存档基线校验失败: " + file);
            return index;
        } catch (RuntimeException malformed) {
            throw new IOException("模组存档基线读取失败: " + file, malformed);
        }
    }

    private static boolean indexed(String path) {
        return managedRelative(path) || SavedDataPaths.sharedVanilla(path);
    }

    private static String digest(Map<String, Entry> files, Set<String> installing) {
        return Sha256.hex(new EnvironmentManifest(files).globalHash()
                + JsonUtil.GSON.toJson(new TreeSet<>(installing)));
    }

    private static void write(Path save, Map<String, Entry> files, Set<String> installing) throws IOException {
        Path marker = EnvironmentContentReuse.resolveDestination(save, INDEX);
        Path temp = Files.createTempFile(save, ".p2p-data-index-", ".tmp");
        try {
            Files.writeString(temp, JsonUtil.GSON.toJson(new Index(files, installing, digest(files, installing))));
            replace(temp, marker);
        } finally { Files.deleteIfExists(temp); }
    }

    private static void force(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
    }

    private static void replace(Path source, Path target) throws IOException {
        force(source);
        try { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING); }
    }
}
