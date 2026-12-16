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
    private static final Set<String> VANILLA = Set.of("chunks.dat", "idcounts.dat", "scoreboard.dat",
            "raids.dat", "raids_end.dat", "random_sequences.dat", "villages.dat", "villages_end.dat",
            "villages_nether.dat", "fortress.dat", "mineshaft.dat", "monument.dat", "stronghold.dat",
            "village.dat", "temple.dat", "endcity.dat", "mansion.dat", "netherfortress.dat");

    private WorldSavedData() { }

    /** 仅识别主世界 data 下的扩展存档。此判定不授予上传权限，仍须经过中心允许表和排除表。 */
    public static boolean isManaged(String path, String worldPath) {
        String prefix = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath) + "/";
        return path != null && path.startsWith(prefix) && managedRelative(path.substring(prefix.length()));
    }

    private static boolean managedRelative(String relative) {
        if (!relative.startsWith("data/") || relative.contains("\\") || relative.contains(":")) return false;
        String name = relative.substring(relative.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if (!name.endsWith(".dat") || name.startsWith("map_") || name.startsWith("command_storage_")
                || VANILLA.contains(name)) return false;
        for (String part : relative.split("/", -1)) {
            if (part.isBlank() || part.startsWith(".") || part.endsWith(".") || part.endsWith(" ")) return false;
        }
        return true;
    }

    /**
     * 记录新建存档时从预检环境复制的内容。登录版本可能已被在线组固定，稍后中心最新快照中
     * 缺失的旧文件必须能识别为已删除，不能和升级前没有基线的本机独有文件混淆。
     */
    public static void recordInitial(Path save) throws IOException {
        Path data = save.resolve("data");
        if (Files.notExists(data, LinkOption.NOFOLLOW_LINKS)) return;
        EnvironmentDirectoryTransaction.validateRoot(data);
        Map<String, Entry> initial = new TreeMap<>();
        try (var stream = Files.walk(data)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                String relative = save.relativize(path).toString().replace('\\', '/');
                if (managedRelative(relative) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    initial.put(relative, inspect(save, relative));
            }
        }
        if (!initial.isEmpty()) write(save, initial, Set.of());
    }

    /** 返回完整的网络清单路径，便于替换静态启动清单中可能已经落后的 data 条目。 */
    public static synchronized Map<String, Entry> startupFiles(Path save, String worldPath) throws IOException {
        String world = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath);
        Index index = read(save);
        if (!index.installing().isEmpty()) throw new IOException("模组数据安装尚未完成，拒绝上传不完整的存档");
        Map<String, Entry> result = new TreeMap<>();
        index.files().forEach((path, entry) -> result.put(world + "/" + path, entry));
        return result;
    }

    /** 只记录中心已确认的字节摘要。回执飞行期间模组可能已经再次保存，不得重读本地当成已提交。 */
    public static synchronized void acknowledge(Path save, String worldPath, String path, Entry entry) throws IOException {
        if (!isManaged(path, worldPath)) return;
        Index index = read(save);
        if (!index.installing().isEmpty()) throw new IOException("模组数据安装尚未完成，拒绝推进上传基线");
        Map<String, Entry> files = new TreeMap<>(index.files());
        String relative = path.substring(EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath).length() + 1);
        Entry previous = entry == null ? files.remove(relative) : files.put(relative, entry);
        if (!Objects.equals(entry, previous)) write(save, files, Set.of());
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
        String prefix = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath) + "/";
        Index base = read(save);
        Map<String, Entry> desired = new TreeMap<>();
        latest.files().forEach((path, entry) -> {
            if (path.startsWith(prefix) && managedRelative(path.substring(prefix.length())))
                desired.put(path.substring(prefix.length()), entry);
        });
        Set<String> paths = new TreeSet<>(base.files().keySet());
        paths.addAll(base.installing());
        paths.addAll(desired.keySet());
        Map<String, Entry> changed = new TreeMap<>();
        Map<String, Entry> observed = new TreeMap<>();
        Set<Path> destinations = new HashSet<>();
        for (String path : paths) {
            // Windows 上大小写不同的两个清单路径可能指向同一文件，不能先安装再作为旧路径删除。
            if (!destinations.add(save.resolve(path)))
                throw new IOException("模组存档在当前文件系统存在同名路径: " + path);
            Entry remote = desired.get(path);
            Entry local = inspect(save, path);
            if (Objects.equals(remote, local)) continue;
            // 仅本地发生变化时保留未上传的文件；中心版本仍作为下一次 CAS 的基础。
            // 存档丢失则从中心修复，不能把启动前的不完整缓存反传为删除操作。
            if (local != null && Objects.equals(base.files().get(path), remote)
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
            write(save, base.files(), observed.keySet());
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
                if (!desired.containsKey(path)) Files.delete(file);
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
                    || !index.installing().stream().allMatch(WorldSavedData::managedRelative)
                    || !index.files().keySet().stream().allMatch(WorldSavedData::managedRelative))
                throw new IOException("模组存档基线校验失败: " + file);
            return index;
        } catch (RuntimeException malformed) {
            throw new IOException("模组存档基线读取失败: " + file, malformed);
        }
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
