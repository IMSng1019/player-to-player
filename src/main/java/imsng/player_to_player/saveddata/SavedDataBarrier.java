package imsng.player_to_player.saveddata;

import imsng.player_to_player.env.WorldSavedData;
import imsng.player_to_player.util.ManagedPath;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 中心 SavedData 写入屏障。文件版本检查只能约束回传者，原版保存器另持有一份内存对象。
 * 在同一文件的最终写盘和上传 CAS 之间建立顺序，并把已提交内容交给原版工厂在主线程重建。
 * 停服时必须等原版最后一次 saveAllChunks 结束后才解除保护。
 */
public final class SavedDataBarrier {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/saved-data");
    private static volatile SavedDataBarrier active;
    private final MinecraftServer server;
    private final Map<Path, SavedDataView> folders = new HashMap<>();
    private final Map<Path, Slot> documents = new ConcurrentHashMap<>();
    private final Path worldRoot;
    private final boolean publishUpdates;
    private final Map<String, Update> changes = new LinkedHashMap<>();
    record Update(String path, CompoundTag before, CompoundTag acknowledged, CompoundTag data) { }

    private static final class Slot {
        long vanillaWrites;
        long version;
        boolean pending;
        SavedDataView view;
        String id;
    }

    private SavedDataBarrier(MinecraftServer server) {
        this.server = server;
        this.publishUpdates = imsng.player_to_player.core.NodeContext.get().config().sharedWorldDocuments;
        this.worldRoot = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        for (var level : server.getAllLevels()) {
            var view = SavedDataView.of(level.getDataStorage());
            folders.put(view.player_to_player$directory(), view);
        }
    }

    public static void start(MinecraftServer server) { active = new SavedDataBarrier(server); }
    public static void stopped(MinecraftServer server) {
        var installed = active;
        if (installed != null && installed.server == server) active = null;
    }

    /** 只有已接收过远端提交的对象需要检查所属代次。其它世界及普通单机完全沿用原版。 */
    public static void write(SavedData value, Path target, CompoundTag nbt, Runnable original) {
        var barrier = active;
        if (barrier == null) { original.run(); return; }
        Path file = target.toAbsolutePath().normalize();
        if (!barrier.folders.containsKey(file.getParent())) { original.run(); return; }
        Slot slot = barrier.documents.computeIfAbsent(file, ignored -> new Slot());
        synchronized (slot) {
            if (slot.pending) return;
            if (slot.view != null && slot.view.player_to_player$values().get(slot.id) != value) return;
            original.run();
            slot.vanillaWrites++;
            if (slot.view != null && nbt.contains("data", Tag.TAG_COMPOUND))
                barrier.published(file, null, nbt.getCompound("data"), false);
        }
    }

    /** 只对中心实际打开的维度 data 根拦截。自建二进制文件不推断格式，保留原来的原子发布。 */
    public static String commit(Path destination, byte[] bytes, Supplier<String> store,
                                java.util.List<CompletableFuture<Void>> pending) {
        var barrier = active;
        if (barrier == null) return store.get();
        Path file = destination.toAbsolutePath().normalize();
        String name = file.getFileName().toString();
        var view = barrier.folders.get(file.getParent());
        if (view == null || !name.endsWith(".dat") || name.length() <= 4) return store.get();
        String id = name.substring(0, name.length() - 4);
        Slot slot = barrier.documents.computeIfAbsent(file, ignored -> new Slot());
        // 中心不一定安装对应计算模组，旧对象可能根本不存在。要在原子更新前保存磁盘基线，
        // 否则其它计算组会把仍在使用的旧值当成本机独有改动。解压与文件检查留在 IO 线程。
        boolean deletion = bytes == null;
        CompoundTag payload = decode(bytes);
        CompoundTag persisted = diskValue(file);
        if (!deletion && payload == null && persisted != null) return "forbidden";
        long generation;
        String status;
        synchronized (slot) {
            status = store.get();
            if (!status.equals("applied") && !(status.equals("unchanged") && slot.pending)) return status;
            generation = ++slot.version;
            slot.pending = true;
        }
        CompletableFuture<Void> ready = new CompletableFuture<>();
        pending.add(ready);
        barrier.server.execute(() -> {
            try {
                synchronized (slot) {
                    if (barrier != active || slot.version != generation) return;
                    slot.view = view;
                    slot.id = id;
                    if (!deletion && payload == null && view.player_to_player$values().get(id) != null) {
                        LOGGER.warn("已隔离不支持热加载的存档 {}，旧对象不能覆盖新文件，需重启后读取", file);
                        return;
                    }
                    SavedData old = view.player_to_player$values().get(id);
                    CompoundTag before = persisted;
                    if (old != null && (old.isDirty() || (before == null && barrier.publishUpdates))) {
                        CompoundTag live = old.save(new CompoundTag()).copy();
                        if (old.isDirty() && !live.equals(persisted) && !live.equals(payload))
                            barrier.preserveDirty(live, id);
                        if (before == null) before = live;
                    }
                    if (!view.reload(barrier.server, id, payload)) {
                        LOGGER.warn("存档 {} 缺少可复用的读取工厂，已阻止旧内存写回，需重启后读取", file);
                        return;
                    }
                    slot.pending = false;
                    if (payload != null || deletion) barrier.published(file, before, payload, true);
                }
            } catch (IOException | RuntimeException failed) {
                LOGGER.warn("存档 {} 的工厂拒绝热加载，已阻止旧内存覆盖磁盘", file, failed);
            } finally {
                ready.complete(null);
            }
        });
        return status;
    }

    private static CompoundTag diskValue(Path file) {
        try {
            ManagedPath.check(file.getParent());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 32L << 20) return null;
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                CompoundTag root = NbtIo.readCompressed(input, NbtAccounter.create(32L << 20));
                return root.contains("data", Tag.TAG_COMPOUND)
                        && root.getInt("DataVersion") == net.minecraft.SharedConstants.getCurrentVersion()
                        .getDataVersion().getVersion() ? root.getCompound("data") : null;
            }
        } catch (IOException | RuntimeException unknown) { return null; }
    }

    /** 若中心在两次保存之间也有尚未写盘的业务变更，先保留它，绝不按字段名合并未知文档。 */
    private void preserveDirty(CompoundTag data, String id) throws IOException {
        Path folder = worldRoot.resolve(WorldSavedData.CONFLICTS).resolve("center");
        ManagedPath.check(folder.getParent());
        ManagedPath.check(folder);
        Files.createDirectories(folder);
        Path file = Files.createTempFile(folder, "local-", ".dat");
        CompoundTag root = new CompoundTag();
        root.putString("p2pDocument", id);
        root.put("data", data);
        NbtIo.writeCompressed(NbtUtils.addCurrentDataVersion(root), file);
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
        LOGGER.warn("中心存档 {} 有未保存的本地修改，已保留冲突副本 {}", id, file);
    }

    /** 只广播曾通过中心路径权限、任期和文件 CAS 检查的文档，且永远不扫描任意服务器私有目录。 */
    private void published(Path file, CompoundTag before, CompoundTag value, boolean uploaded) {
        if (!publishUpdates || !file.startsWith(worldRoot)) return;
        String path = worldRoot.relativize(file).toString().replace('\\', '/');
        if (value != null && value.sizeInBytes() > DocumentMerge.MAX_SIZE) {
            LOGGER.warn("世界文档 {} 超过在线重建预算，将在下次打开世界时读取", path);
            return;
        }
        synchronized (changes) {
            var prior = changes.get(path);
            // 中心在源端收到回执与下一轮拉取之间再次保存时，两个组持有不同但都合法的共同基线。
            // 保留源端已确认的值，避免把它与随后中心新增的字段误判成双方同时修改。
            var snapshot = value == null ? null : value.copy();
            var origin = uploaded ? snapshot : prior == null ? null : prior.acknowledged();
            changes.put(path, new Update(path, prior != null ? prior.before() : before, origin, snapshot));
        }
    }

    static List<Update> drain(MinecraftServer server) {
        var barrier = active;
        if (barrier == null || barrier.server != server) return List.of();
        synchronized (barrier.changes) {
            var updates = List.copyOf(barrier.changes.values());
            barrier.changes.clear();
            return updates;
        }
    }

    /**
     * 后台写入原版共享文档的暂存文件时，原版有可能已保存更晚的内存状态。
     * 只锁定最终替换，不能让较早的异步写覆盖在它之后完成的原版保存。
     */
    static Runnable guard(Path path, Runnable replace) {
        var barrier = active;
        if (barrier == null) return replace;
        Slot slot = barrier.documents.computeIfAbsent(path, ignored -> new Slot());
        final long saved;
        synchronized (slot) { saved = slot.vanillaWrites; }
        return () -> {
            synchronized (slot) {
                if (slot.vanillaWrites == saved) replace.run();
            }
        };
    }

    /** 文件传输允许未知格式，但只有与当前游戏版本一致的标准 SavedData 才允许走实时工厂。 */
    public static CompoundTag decode(byte[] bytes) {
        if (bytes == null) return null;
        try {
            CompoundTag root = NbtIo.readCompressed(new ByteArrayInputStream(bytes), NbtAccounter.create(32L << 20));
            if (!root.contains("data", Tag.TAG_COMPOUND)
                    || root.getInt("DataVersion") != net.minecraft.SharedConstants.getCurrentVersion()
                    .getDataVersion().getVersion()) return null;
            return root.getCompound("data");
        } catch (IOException | RuntimeException unknown) {
            return null;
        }
    }
}
