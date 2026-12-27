package imsng.player_to_player.saveddata;

import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.metadata.MetadataWire;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * 每个中心世界只有一个实时目录，按最后一次变更的序号分页。旧版本不必常驻内存：
 * 客户端携带自己的共同基线，中心在主线程以当前原版对象作第三方对照。
 * 可信路径只从原版固定名称及已通过环境授权的上传回执产生，不接受客户端指定任意文件。
 */
public final class WorldDataServer {
    static final int MAX_PAGE = 4 << 20;
    static final int MAX_ROWS = 128;
    private final MinecraftServer server;
    private final VanillaDocuments runtime;
    private final DocumentFiles files;
    private final EnvironmentSnapshotManager snapshots;
    private final String world;
    private final MapRanges ids = new MapRanges();
    private final Map<String, Entry> latest = new HashMap<>();
    private final NavigableMap<Long, Entry> journal = new TreeMap<>();
    private long version;
    private int lastSample = -1;

    private record Entry(String key, long version, CompoundTag data, CompoundTag before, CompoundTag acknowledged) { }

    public WorldDataServer(MinecraftServer server, EnvironmentSnapshotManager snapshots, String world) throws IOException {
        this.server = server;
        this.world = world;
        this.snapshots = snapshots;
        this.runtime = new VanillaDocuments(server);
        var directory = runtime.storage().player_to_player$directory();
        this.files = new DocumentFiles(directory);
        // 只有命名空间需要预先注册到 CommandStorage。地图只核对现有最大编号，
        // 不在开服时把所有地图文件解压到内存，已有地图由启动快照安装。
        if (Files.isDirectory(directory)) {
            try (var stream = Files.newDirectoryStream(directory, "*.dat")) {
                for (var file : stream) {
                    if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                    String name = file.getFileName().toString();
                    String id = name.substring(0, name.length() - 4);
                    if (!DocumentMerge.supported(id)) continue;
                    if (id.startsWith("map_")) ids.observe(Integer.parseInt(id.substring(4)));
                    if (id.startsWith(DocumentMerge.STORAGE))
                        server.getCommandStorage().get(new ResourceLocation(id.substring(DocumentMerge.STORAGE.length()),
                                "player_to_player_probe"));
                }
            }
        }
    }

    private boolean permitted(String id) {
        String path = world + "/" + (id.startsWith("extension/") ? id.substring(10) : "data/" + id + ".dat");
        return snapshots.pathPolicy().includes(path) && snapshots.allowsUpload(path);
    }

    private void record(String id, CompoundTag value, CompoundTag before) {
        record(id, value, before, null);
    }

    private void record(String id, CompoundTag value, CompoundTag before, CompoundTag acknowledged) {
        var previous = latest.get(id);
        if (previous != null) {
            if (Objects.equals(previous.data, value)) return;
            journal.remove(previous.version);
            if (before == null) before = previous.before;
            if (acknowledged == null) acknowledged = previous.acknowledged;
        }
        Entry entry = new Entry(id, ++version, value, before, acknowledged);
        journal.put(version, entry);
        latest.put(id, entry);
    }

    private void collect(boolean force) {
        // 同一个 tick 内多个组轮询只遍历一次。提交前则再次读取运行对象以覆盖同期本地命令。
        if (force || lastSample != server.getTickCount()) {
            lastSample = server.getTickCount();
            runtime.capture(false).forEach((id, data) -> record(id, data, null));
        }
        for (var change : SavedDataBarrier.drain(server))
            record("extension/" + change.path(), change.data(), change.before(), change.acknowledged());
    }

    /**
     * 请求只在中心服务的当前会话、世界、任期和主端代次验证之后进入。
     * 修改及编号预留均先安排落盘，网络应答由后台完成，避免占住服务端 tick 等待磁盘或网络。
     */
    public CompletableFuture<byte[]> exchange(UUID group, CompoundTag request) {
        if (!server.isSameThread()) throw new IllegalStateException("世界文档提交不在主线程");
        var response = new CompoundTag();
        var changed = new TreeMap<String, CompoundTag>();
        boolean write = request.contains("key", Tag.TAG_STRING);
        collect(write);
        if (write) {
            String key = request.getString("key");
            if (!DocumentMerge.supported(key) || !request.contains("data", Tag.TAG_COMPOUND))
                throw new IllegalArgumentException("没有该世界记录的写入权限");
            if (!permitted(key)) {
                response.putString("key", key);
                response.putBoolean("excluded", true);
                try { return CompletableFuture.completedFuture(MetadataWire.encode(response)); }
                catch (IOException error) { return CompletableFuture.failedFuture(error); }
            }
            CompoundTag base = request.contains("base", Tag.TAG_COMPOUND)
                    ? DocumentMerge.canonical(key, request.getCompound("base")) : null;
            CompoundTag next = DocumentMerge.canonical(key, request.getCompound("data"));
            var local = runtime.current(key);
            if (local != null) record(key, local, null);
            if (key.startsWith("map_") && !latest.containsKey(key)) {
                int id = Integer.parseInt(key.substring(4));
                var existing = server.overworld().getMapData(key);
                if (existing != null) record(key, existing.save(new CompoundTag()), null);
                else if (!ids.owns(group, id)) throw new IllegalArgumentException("地图编号不属于当前计算组");
            }
            var current = latest.get(key);
            CompoundTag live = current == null ? null : current.data;
            try {
                var result = DocumentMerge.merge(key, base, next, live);
                if (!Objects.equals(live, result)) {
                    VanillaDocuments.verify(key, result);
                    runtime.install(key, result);
                    var saved = runtime.stored(key, result);
                    var actual = DocumentMerge.canonical(key, saved);
                    if (!actual.equals(result)) throw new IllegalStateException("运行对象拒绝应用世界记录 " + key);
                    changed.put(key, saved);
                    record(key, actual, null);
                }
            } catch (DocumentMerge.Conflict conflict) {
                response.putBoolean("conflict", true);
            }
            response.putString("key", key);
            var value = latest.get(key);
            if (value != null) response.put("data", value.data);
        } else {
            if (request.getBoolean("allocate")) {
                var range = ids.reserve(server.overworld(), group);
                changed.put("idcounts", runtime.stored("idcounts", new CompoundTag()));
                response.putInt("first", range.start());
                response.putInt("last", range.last());
            }
            long cursor = request.getLong("cursor");
            if (cursor < 0 || cursor > version) throw new IllegalArgumentException("世界记录游标过期");
            ListTag entries = new ListTag();
            long size = 0;
            for (var entry : journal.tailMap(cursor, false).values()) {
                if (!permitted(entry.key)) { cursor = entry.version; continue; }
                var item = new CompoundTag();
                item.putString("key", entry.key);
                if (entry.data != null) item.put("data", entry.data);
                if (entry.before != null && entry.before.sizeInBytes() <= DocumentMerge.MAX_SIZE)
                    item.put("before", entry.before);
                if (entry.acknowledged != null && !entry.acknowledged.equals(entry.data))
                    item.put("acknowledged", entry.acknowledged);
                if (!entries.isEmpty() && (size + item.sizeInBytes() > MAX_PAGE || entries.size() >= MAX_ROWS))
                    break;
                size += item.sizeInBytes();
                entries.add(item);
                cursor = entry.version;
            }
            response.put("entries", entries);
            response.putLong("cursor", cursor);
            response.putBoolean("more", cursor < version);
        }
        // 所有记录是不可变快照，后续写入只替换引用。空应答也等待之前排队的持久化任务。
        return files.submit(changed).thenApplyAsync(ignored -> {
            try { return MetadataWire.encode(response); }
            catch (IOException error) { throw new java.io.UncheckedIOException(error); }
        }, ThreadPools.io());
    }

    public void close() { files.submit(Map.of()).join(); }
}
