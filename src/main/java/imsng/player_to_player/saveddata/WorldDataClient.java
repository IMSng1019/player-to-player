package imsng.player_to_player.saveddata;

import com.google.gson.JsonObject;
import imsng.player_to_player.env.WorldSavedData;
import imsng.player_to_player.group.GroupControlTasks;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.metadata.*;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * 计算服实时文档镜像。一个世界只允许一次在途交换，冻结尾部必须排在已经发出的普通轮询之后。
 * 在线更新与交接都使用同样的版本、主线程应用和回执检查，不从运行中的旧存档重复初始化。
 */
public final class WorldDataClient {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/world-data");
    private static volatile WorldDataClient active;
    private final MinecraftServer server;
    private final VanillaDocuments runtime;
    private final MapRanges.Pool maps = new MapRanges.Pool();
    private final Map<String, CompoundTag> base = new HashMap<>();
    private final Set<String> excluded = new HashSet<>();
    private final Map<String, CompoundTag> extensions = new HashMap<>();
    private final Map<String, SavedDataView> dimensions = new HashMap<>();
    private final Map<SavedDataView, Map<String, Deferred>> deferred = new IdentityHashMap<>();
    private record Deferred(CompoundTag base, CompoundTag acknowledged, CompoundTag data) { }
    private final UUID service;
    private final Path root;
    private final Executor main;
    private volatile CompletableFuture<Void> pending = CompletableFuture.completedFuture(null);
    private boolean started;
    private long cursor;

    private WorldDataClient(MinecraftServer server, UUID service) {
        this.server = server;
        this.service = service;
        main = GroupControlTasks.executor(server);
        runtime = new VanillaDocuments(server);
        root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        for (var level : server.getAllLevels()) {
            var view = SavedDataView.of(level.getDataStorage());
            Path folder = view.player_to_player$directory();
            if (folder.startsWith(root)) dimensions.put(root.relativize(folder).toString().replace('\\', '/'), view);
        }
    }


    /** 随独立计算 JVM 结束释放实例引用。 */
    public static void detach(MinecraftServer server) {
        var client = active;
        if (client != null && client.server == server) active = null;
    }

    /** 首次启动、重新同步和接管走同一屏障。没有该能力的独立测试服不进入分布式编号路径。 */
    public static CompletableFuture<Void> synchronize(MinecraftServer server, ControlConnection connection,
                                                       MetadataSnapshot snapshot, UUID service) {
        return CompletableFuture.supplyAsync(() -> {
            if (active == null || active.server != server) active = new WorldDataClient(server, service);
            if (!active.service.equals(service)) throw new IllegalStateException("世界文档中心已重启，需要重新准备计算世界");
            return active;
        }, GroupControlTasks.executor(server)).thenCompose(client -> client.queue(connection, snapshot, false));
    }

    public static void tick(MinecraftServer server, ControlConnection connection, MetadataSnapshot snapshot) {
        var client = active;
        if (client == null || client.server != server || connection == null || !connection.isOpen()
                || snapshot == null || !MetadataClient.isSimulationReady() || !client.pending.isDone()
                || GroupRuntime.isTickFrozen() || GroupRuntime.writerRetired() || GroupRuntime.isExitDraining()) return;
        if (server.getTickCount() % 20 != 0 && !client.maps.needsMore()) return;
        client.queue(connection, snapshot, false).exceptionally(error -> {
            LOGGER.warn("世界文档同步将在下一轮重试: {}", error.toString());
            return null;
        });
    }

    public static CompletableFuture<Void> flush(MinecraftServer server, ControlConnection connection,
                                                 MetadataSnapshot snapshot) {
        var client = active;
        if (client == null || client.server != server) return CompletableFuture.completedFuture(null);
        return client.queue(connection, snapshot, true);
    }


    private synchronized CompletableFuture<Void> queue(ControlConnection connection, MetadataSnapshot snapshot, boolean tail) {
        var round = new Round(connection, snapshot, tail);
        pending = pending.handleAsync((ignored, previousError) -> {
            round.requireCurrent();
            return started ? runtime.capture(tail) : Map.<String, CompoundTag>of();
        }, main).thenCompose(local -> {
            CompletableFuture<Void> progress = CompletableFuture.completedFuture(null);
            for (var entry : local.entrySet()) {
                String key = entry.getKey();
                if (excluded.contains(key)) continue;
                CompoundTag value = entry.getValue();
                var prior = base.get(key);
                if (!value.equals(prior)) {
                    progress = progress.thenCompose(ignore -> push(round, key, prior, value));
                }
            }
            return progress;
        }).thenComposeAsync(ignore -> pull(round, 0), main);
        return pending;
    }

    private final class Round {
        private final ControlConnection connection;
        private final MetadataSnapshot snapshot;
        private final boolean tail;

        Round(ControlConnection connection, MetadataSnapshot snapshot, boolean tail) {
            this.connection = connection;
            this.snapshot = snapshot;
            this.tail = tail;
        }

        void requireCurrent() {
            if (active != WorldDataClient.this || !connection.isOpen() || GroupRuntime.writerRetired()
                    || !GroupRuntime.isManagedServer(server) || MetadataClient.snapshot() == null
                    || !snapshot.lineage().equals(MetadataClient.snapshot().lineage()))
                throw new CompletionException(new IOException("世界文档所属会话已经失效"));
        }

        CompletableFuture<CompoundTag> exchange(CompoundTag request) {
            requireCurrent();
            var header = new JsonObject();
            header.addProperty("action", "shared_documents");
            header.addProperty("worldId", snapshot.worldId());
            header.addProperty("term", snapshot.term());
            header.addProperty("service", service.toString());
            header.addProperty("tail", tail);
            snapshot.lineage().putInto(header);
            return CompletableFuture.supplyAsync(() -> {
                try { return MetadataWire.encode(request); }
                catch (IOException e) { throw new CompletionException(e); }
            }, ThreadPools.io()).thenCompose(binary -> {
                requireCurrent();
                return connection.request(ControlMessage.of(MessageType.ENV_UPLOAD, header, binary));
            }).thenApplyAsync(reply -> {
                requireCurrent();
                if (reply.type() != MessageType.ENV_UPLOAD_RESULT || !snapshot.lineage().matches(reply.json())
                        || !"shared_documents".equals(JsonUtil.getString(reply.json(), "status", ""))
                        || !service.toString().equals(JsonUtil.getString(reply.json(), "service", ""))
                        || snapshot.term() != JsonUtil.getLong(reply.json(), "term", -1)) {
                    String code = JsonUtil.getString(reply.json(), "code", "invalid");
                    throw new CompletionException(new IOException("中心未确认世界文档: " + code));
                }
                try { return MetadataWire.decode(reply.binary()); }
                catch (IOException e) { throw new CompletionException(e); }
            }, ThreadPools.io());
        }
    }

    private CompletableFuture<Void> push(Round round, String key, CompoundTag prior, CompoundTag value) {
        var request = new CompoundTag();
        request.putString("key", key);
        if (prior != null) request.put("base", prior);
        request.put("data", value);
        return round.exchange(request).thenAcceptAsync(reply -> {
            round.requireCurrent();
            if (!key.equals(reply.getString("key")))
                throw new IllegalStateException("世界记录回执名称不匹配");
            if (reply.getBoolean("excluded")) {
                // 明确的世界排除表优先于共享。私有记录保留在本机，不能饿死其它记录的拉取。
                excluded.add(key);
                LOGGER.warn("中心规则排除了世界文档 {}，本次会话不再提交", key);
                return;
            }
            if (!reply.contains("data", Tag.TAG_COMPOUND))
                throw new IllegalStateException("世界记录回执与提交内容不匹配");
            CompoundTag result = DocumentMerge.canonical(key, reply.getCompound("data"));
            if (reply.getBoolean("conflict")) preserve(key, value);
            // 在途继续产生的本地修改以刚才发送的精确副本为基线。回执不能覆盖更晚的游戏操作。
            apply(key, value, result, runtime.current(key));
        }, main);
    }

    private CompletableFuture<Void> pull(Round round, int pages) {
        round.requireCurrent();
        if (pages >= 512) throw new IllegalStateException("世界文档分页没有收敛");
        CompoundTag request = new CompoundTag();
        request.putLong("cursor", cursor);
        request.putBoolean("allocate", !round.tail && maps.needsMore());
        return round.exchange(request).thenComposeAsync(reply -> {
            round.requireCurrent();
            if (!reply.contains("cursor", Tag.TAG_LONG) || !reply.contains("entries", Tag.TAG_LIST))
                throw new IllegalStateException("世界文档应答缺失游标");
            long end = reply.getLong("cursor");
            if (end < cursor || (end == cursor && reply.getBoolean("more"))) throw new IllegalStateException("游标倒退");
            if (request.getBoolean("allocate")) {
                if (!reply.contains("first", Tag.TAG_INT) || !reply.contains("last", Tag.TAG_INT))
                    throw new IllegalStateException("中心未返回地图号段，不能用旧编号启动");
                maps.offer(service, new MapRanges.Range(reply.getInt("first"), reply.getInt("last")));
                if (!started) maps.bind(server.overworld());
            }
            var entries = reply.getList("entries", Tag.TAG_COMPOUND);
            Map<String, CompoundTag> live = entries.isEmpty() ? Map.of() : runtime.capture(false);
            for (Tag tag : entries) {
                CompoundTag row = (CompoundTag) tag;
                String key = row.getString("key");
                if (key.startsWith("extension/")) {
                    extension(key.substring(10), row);
                } else {
                    CompoundTag result = DocumentMerge.canonical(key, row.getCompound("data"));
                    var local = live.get(key);
                    apply(key, started ? base.get(key) : local, result, local);
                }
            }
            cursor = end;
            if (reply.getBoolean("more")) return pull(round, pages + 1);
            if (!started) {
                base.putAll(runtime.capture(true));
                started = true;
            }
            return CompletableFuture.completedFuture(null);
        }, main);
    }

    private void apply(String id, CompoundTag prior, CompoundTag authority, CompoundTag local) {
        CompoundTag next = authority;
        if (local != null && !local.equals(prior)) {
            try { next = DocumentMerge.merge(id, prior, local, authority); }
            catch (DocumentMerge.Conflict conflict) { preserve(id, local); }
        }
        if (!next.equals(local)) {
            VanillaDocuments.verify(id, next);
            runtime.install(id, next);
        }
        base.put(id, authority);
    }

    /**
     * 登记先于模组第一次 get 的远端记录。读取工厂只能由模组自己提供，不能按 NBT 或文件名猜类型。
     * 保留第一次见到的基线；多轮更新可合并为最后一个值，删除保留原版负缓存。
     */
    public static <T extends SavedData> T onFirstRead(SavedDataView view, SavedData.Factory<T> factory,
                                                      String id, T local) {
        var client = active;
        if (client == null || !client.server.isSameThread()) return local;
        var updates = client.deferred.get(view);
        if (updates == null) return local;
        var entry = updates.remove(id);
        if (entry == null) return local;
        if (local != null) {
            CompoundTag existing = local.save(new CompoundTag());
            if (existing.equals(entry.data)) return local;
            if (!existing.equals(entry.base) && !existing.equals(entry.acknowledged)) {
                LOGGER.warn("延迟读取的存档 {} 存在本机修改，保留原始对象", id);
                return local;
            }
        }
        if (entry.data == null) return null;
        try {
            T loaded = Objects.requireNonNull(factory.deserializer().apply(entry.data.copy()));
            if (!entry.data.equals(loaded.save(new CompoundTag())))
                throw new IllegalStateException("当前工厂会丢弃世界文档字段 " + id);
            loaded.setDirty();
            return loaded;
        } catch (RuntimeException invalid) {
            updates.put(id, entry);
            throw new IllegalStateException("无法解析已收到的扩展存档 " + id, invalid);
        }
    }

    /** 只更新原版工厂管理的运行对象。没有注册工厂的自定义文件沿用开服前的独立文件安装。 */
    private void extension(String path, CompoundTag row) {
        int slash = path.lastIndexOf('/');
        if (slash < 0 || !path.endsWith(".dat") || !WorldSavedData.isManaged("world/" + path, "world"))
            throw new IllegalArgumentException("扩展文档路径无效");
        var view = dimensions.get(path.substring(0, slash));
        if (view == null) return;
        String id = path.substring(slash + 1, path.length() - 4);
        var current = view.player_to_player$values().get(id);
        var prior = extensions.get(path);
        if (prior == null && row.contains("before")) prior = row.getCompound("before");
        CompoundTag update = row.contains("data") ? row.getCompound("data") : null;
        if (current == null) {
            var updates = deferred.computeIfAbsent(view, ignored -> new HashMap<>());
            var earlier = updates.get(id);
            CompoundTag sent = row.contains("acknowledged") ? row.getCompound("acknowledged") : null;
            updates.put(id, new Deferred(earlier == null ? prior : earlier.base, sent, update));
        } else {
            var local = current.save(new CompoundTag());
            if (!local.equals(update)) {
                if (!local.equals(prior) && !local.equals(row.get("acknowledged"))) {
                    LOGGER.warn("世界记录 {} 同时有本地改动，保留本地对象并等待文件冲突处理", path);
                    return;
                }
                if (!view.reload(server, id, update)) {
                    LOGGER.warn("无法安全地在线重建 {}，下次打开存档时重新安装", path);
                    return;
                }
                // 继续使用原版存盘，在本机留下可恢复副本。中心会确认原样重放但不会转移写权。
                var replacement = view.player_to_player$values().get(id);
                if (replacement != null) replacement.setDirty();
            }
        }
        if (update == null) extensions.remove(path);
        else extensions.put(path, update);
    }

    /** 冲突发生在实时对象上，先保留失败的精确 NBT 再采用权威副本，避免下次关服覆盖证据。 */
    private void preserve(String key, CompoundTag local) {
        if (!DocumentMerge.supported(key)) throw new IllegalArgumentException("未知冲突路径");
        var directory = root.resolve(WorldSavedData.CONFLICTS).resolve("runtime");
        try {
            ManagedPath.check(directory.getParent());
            ManagedPath.check(directory);
            Files.createDirectories(directory);
            var target = Files.createTempFile(directory, key + "-", ".dat");
            var nbt = new CompoundTag();
            nbt.put("data", local.copy());
            NbtIo.writeCompressed(NbtUtils.addCurrentDataVersion(nbt), target);
            LOGGER.warn("世界文档 {} 出现并发冲突，已保留本地副本 {}", key, target);
        } catch (IOException failure) {
            throw new CompletionException(new IOException("无法保留冲突文档，停止应用 " + key, failure));
        }
    }
}
