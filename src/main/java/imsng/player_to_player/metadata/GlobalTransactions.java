package imsng.player_to_player.metadata;

import com.google.gson.JsonObject;
import imsng.player_to_player.api.GlobalData;
import imsng.player_to_player.api.GlobalData.Result;
import imsng.player_to_player.api.GlobalData.BatchResult;
import imsng.player_to_player.api.GlobalData.Snapshot;
import imsng.player_to_player.api.GlobalData.Status;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.util.Map;
import java.util.HashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一份文档使用一个由中心管理的保留字段。走现有世界日志与补齐屏障，避免旁路文件先提交、
 * 原版世界随后回档。逻辑版本只随本通道推进，不会因为昼夜时钟或另一个模组修改而无谓冲突。
 */
public final class GlobalTransactions {
    private static final String PREFIX = "__p2pGlobal/";
    private static final int MAX_VALUE = 128 << 10, MAX_TOTAL = 2 << 20;
    private static final int MAX_KEYS = 128;
    private static final int MAX_BATCH = 16;
    private static final GlobalTransactions INSTANCE = new GlobalTransactions();
    private record Channel(int schema, GlobalData.Validator validator) { }
    record Outcome(Result result, MetadataPatch patch) { }
    record BatchOutcome(BatchResult result, MetadataPatch patch) { }
    private final Map<ResourceLocation, Channel> channels = new ConcurrentHashMap<>();

    private record Rule(Set<ResourceLocation> channels, GlobalData.Invariant check) { }
    private volatile Map<ResourceLocation, Rule> rules = Map.of();

    GlobalTransactions() { }

    public static void registerInvariant(ResourceLocation id, Set<ResourceLocation> channels,
                                         GlobalData.Invariant check) {
        INSTANCE.addRule(id, channels, check);
    }

    synchronized void addRule(ResourceLocation id, Set<ResourceLocation> members, GlobalData.Invariant check) {
        Objects.requireNonNull(id);
        checkCount(members.size());
        var keys = Set.copyOf(members);
        keys.forEach(this::require);
        if (id.toString().length() > 160 || id.getNamespace().equals("minecraft")
                || rules.size() >= MAX_KEYS || rules.containsKey(id))
            throw new IllegalArgumentException("全局文档联合校验标识不合法、重复或超限: " + id);
        // 只在注册时复制，在提交路径上无需获取注册锁，规则顺序也不受模组初始化顺序影响。
        var next = new java.util.TreeMap<>(rules);
        next.put(id, new Rule(keys, Objects.requireNonNull(check)));
        rules = java.util.Collections.unmodifiableMap(next);
    }

    public static void registerChannel(ResourceLocation id, int schema, GlobalData.Validator validator) {
        INSTANCE.register(id, schema, validator);
    }

    synchronized void register(ResourceLocation id, int schema, GlobalData.Validator validator) {
        Objects.requireNonNull(id);
        if (id.toString().length() > 160 || schema <= 0 || id.getNamespace().equals("minecraft")
                || channels.size() >= MAX_KEYS || channels.putIfAbsent(id, new Channel(schema, Objects.requireNonNull(validator))) != null)
            throw new IllegalArgumentException("全局数据通道无效、重复或超出数量上限: " + id);
    }

    private Channel require(ResourceLocation id) {
        Channel channel = channels.get(id);
        if (channel == null) throw new IllegalArgumentException("未注册全局数据通道: " + id);
        return channel;
    }

    static CompoundTag encode(Snapshot value) {
        var tag = new CompoundTag();
        tag.putLong("revision", value.revision());
        tag.putInt("schema", value.schema());
        value.value().ifPresent(data -> tag.put("value", data));
        return tag;
    }

    static Snapshot decode(CompoundTag tag) {
        if (!tag.contains("revision", Tag.TAG_LONG) || !tag.contains("schema", Tag.TAG_INT)
                || (tag.contains("value") && !tag.contains("value", Tag.TAG_COMPOUND))
                || tag.sizeInBytes() > MAX_VALUE + 2048)
            throw new IllegalArgumentException("全局文档缺失版本、内容过大或类型不正确");
        return new Snapshot(tag.getLong("revision"), tag.getInt("schema"),
                tag.contains("value") ? Optional.of(tag.getCompound("value")) : Optional.empty());
    }

    private Snapshot read(CompoundTag data, ResourceLocation id) {
        Channel channel = require(id);
        String key = PREFIX + id;
        if (!data.contains(key)) return new Snapshot(0, 0, Optional.empty());
        Snapshot snapshot = decode(data.getCompound(key));
        if (snapshot.revision() == 0 || snapshot.schema() < 1 || snapshot.schema() > channel.schema())
            throw new IllegalStateException("全局文档版本不兼容: " + id);
        return snapshot;
    }

    Snapshot read(MetadataSnapshot snapshot, ResourceLocation id) {
        return read(snapshot.data(), id);
    }

    /**
     * 调用方持有当前身份与主端任期。提交前按操作号核对持久回执，允许换主后重发原请求。
     * 所有版本冲突和校验失败均发生在 force 之前。回执与修改记录为同一条元数据日志。
     */
    Outcome commit(MetadataStore store, UUID group, ResourceLocation id, long expected, int schema, UUID operation,
                   Optional<CompoundTag> next) throws IOException {
        var outcome = commitAll(store, group, operation, Map.of(id, new Snapshot(expected, schema, next)));
        return new Outcome(new Result(outcome.result().status(), outcome.result().snapshots().get(id)), outcome.patch());
    }

    /** 所有通道都从同一份已发布数据读取。在进入 WAL 前完成整批校验，不落半套修改。 */
    BatchOutcome commitAll(MetadataStore store, UUID group, UUID operation,
                           Map<ResourceLocation, Snapshot> requested) throws IOException {
        Objects.requireNonNull(group);
        checkCount(requested.size());
        var desired = new HashMap<ResourceLocation, Snapshot>();
        var set = new CompoundTag();
        for (var row : requested.entrySet()) {
            var id = row.getKey();
            var input = row.getValue();
            var next = input.value();
            if (input.schema() != require(id).schema() || input.revision() == Long.MAX_VALUE
                    || next.map(value -> value.sizeInBytes() > MAX_VALUE).orElse(false))
                throw new IllegalArgumentException("全局文档版本或大小不合法");
            var value = new Snapshot(input.revision() + 1, input.schema(), next);
            desired.put(id, value);
            set.put(PREFIX + id, encode(value));
        }

        String receipt = "global/" + Objects.requireNonNull(operation);
        synchronized (store) {
            var previous = store.lookupOperation(receipt);
            if (previous.isPresent()) {
                // 回执同时绑定全部键、各文档的目标版本与值，不能用成功批次的某个子集冒充重试。
                if (!previous.get().set().equals(set) || !previous.get().removed().isEmpty())
                    throw new IllegalArgumentException("同一全局操作号不能用于不同内容");
                return new BatchOutcome(new BatchResult(Status.REPLAYED, desired), null);
            }
            var base = store.snapshot();
            var data = base.data();
            var current = new HashMap<ResourceLocation, Snapshot>();
            boolean conflict = false;
            for (var id : desired.keySet()) {
                var actual = read(data, id);
                current.put(id, actual);
                if (actual.revision() != desired.get(id).revision() - 1) conflict = true;
            }
            if (conflict) return new BatchOutcome(new BatchResult(Status.CONFLICT, current), null);
            for (var entry : desired.entrySet()) {
                var id = entry.getKey();
                if (!require(id).validator().allow(group, current.get(id), entry.getValue().value()))
                    throw new IllegalArgumentException("中心模组拒绝本次全局数据变更");
            }
            validateInvariants(group, data, current, desired);
            long bytes = set.sizeInBytes();
            int count = set.size();
            for (String field : data.getAllKeys()) {
                if (!field.startsWith(PREFIX) || set.contains(field)) continue;
                bytes += Objects.requireNonNull(data.get(field)).sizeInBytes() + 64L + 2L * field.length();
                ++count;
            }
            if (bytes > MAX_TOTAL || count > MAX_KEYS) throw new IllegalStateException("本世界的全局文档总量过大");
            var committed = store.commit(base.worldId(), base.version(), base.term(), receipt, set, Set.of());
            return new BatchOutcome(new BatchResult(Status.COMMITTED, desired), committed);
        }
    }

    /**
     * 持有同一个世界日志写锁，不能用上一刻的客户端镜像补齐关联文档。一次请求只写 A 时，
     * 仍检查本次 A 和中心当前 B 的组合。未触及键只参与检查，不递增修订号、不进入回执。
     */
    private void validateInvariants(UUID writer, CompoundTag data, Map<ResourceLocation, Snapshot> current,
                                    Map<ResourceLocation, Snapshot> desired) {
        for (var entry : rules.entrySet()) {
            var rule = entry.getValue();
            if (java.util.Collections.disjoint(rule.channels(), desired.keySet())) continue;
            var before = new HashMap<ResourceLocation, Snapshot>();
            var after = new HashMap<ResourceLocation, Snapshot>();
            for (var key : rule.channels()) {
                var prior = current.get(key);
                if (prior == null) prior = read(data, key);
                before.put(key, prior);
                after.put(key, desired.getOrDefault(key, prior));
            }
            if (!rule.check().allow(writer, Map.copyOf(before), Map.copyOf(after)))
                throw new GlobalData.InvariantViolation(entry.getKey());
        }
    }

    private static void checkCount(int count) {
        if (count < 1 || count > MAX_BATCH) throw new IllegalArgumentException("批量操作应包含 1 至 16 份文档");
    }

    static CompoundTag encodeAll(Map<ResourceLocation, Snapshot> values) {
        checkCount(values.size());
        var batch = new CompoundTag();
        values.forEach((key, value) -> batch.put(key.toString(), encode(value)));
        return batch;
    }

    static Map<ResourceLocation, Snapshot> decodeAll(CompoundTag tag) {
        checkCount(tag.size());
        var result = new HashMap<ResourceLocation, Snapshot>();
        for (String key : tag.getAllKeys()) {
            if (!tag.contains(key, Tag.TAG_COMPOUND) || key.length() > 160)
                throw new IllegalArgumentException("批量文档格式错误");
            var id = ResourceLocation.tryParse(key);
            if (id == null || !id.toString().equals(key)) throw new IllegalArgumentException("文档标识不规范");
            result.put(id, decode(tag.getCompound(key)));
        }
        return Map.copyOf(result);
    }

    static BatchOutcome process(MetadataStore store, UUID group, ControlMessage message, UUID operation) throws IOException {
        boolean batch = JsonUtil.getBoolean(message.json(), "batch", false);
        if (batch == message.json().has("channel")) throw new IllegalArgumentException("全局请求缺少或混用文档范围");
        if (message.binary().length > (batch ? MAX_TOTAL + 65536 : MAX_VALUE + 4096))
            throw new IllegalArgumentException("全局文档报文过大");
        var body = MetadataWire.decode(message.binary());
        var values = batch ? decodeAll(body)
                : Map.of(new ResourceLocation(JsonUtil.getString(message.json(), "channel", "")), decode(body));
        return INSTANCE.commitAll(store, group, operation, values);
    }

    private static MetadataSnapshot activeMirror(MinecraftServer server) {
        if (server == null || !server.isSameThread() || !GroupRuntime.isManagedServer(server))
            throw new IllegalStateException("需要在活跃计算服主线程访问共享文档");
        if (!GroupRuntime.canSimulate() || MetadataRuntime.isApplying() || GroupRuntime.isExitDraining())
            return null;
        return Objects.requireNonNull(MetadataClient.snapshot());
    }

    private static MetadataSnapshot mirror(MinecraftServer server) {
        var snapshot = activeMirror(server);
        if (snapshot == null) throw new IllegalStateException("需要在活跃计算服主线程访问共享文档");
        return snapshot;
    }

    /**
     * 网络线程随时可能因换任期关闭演算，因此不能先在调用方检查就绪、再多次严格读取。
     * 实际应用镜像只在计算服主线程发生。这里一次取得不可变镜像，只复制一次 NBT，
     * 不阻塞元数据确认，也不为读操作延长写入窗口。
     */
    public static Optional<Map<ResourceLocation, Snapshot>> snapshotsIfReady(
            MinecraftServer server, Set<ResourceLocation> ids) {
        checkCount(ids.size());
        var snapshot = activeMirror(server);
        if (snapshot == null) return Optional.empty();
        var data = snapshot.data();
        var result = new HashMap<ResourceLocation, Snapshot>();
        for (var id : ids) result.put(id, INSTANCE.read(data, id));
        return Optional.of(Map.copyOf(result));
    }

    public static Snapshot current(MinecraftServer server, ResourceLocation id) {
        return INSTANCE.read(mirror(server), id);
    }

    public static CompletableFuture<Result> submit(MinecraftServer server, ResourceLocation id, long expected,
                                                    UUID operation, Optional<CompoundTag> replacement) {
        try {
            var command = Map.of(id, new GlobalData.Update(expected, replacement));
            return send(server, operation, command, id)
                    .thenApply(result -> new Result(result.status(), result.snapshots().get(id)));
        } catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
    }

    public static CompletableFuture<BatchResult> submitAll(MinecraftServer server, UUID operation,
                                                            Map<ResourceLocation, GlobalData.Update> updates) {
        return send(server, operation, updates, null);
    }

    private static CompletableFuture<BatchResult> send(MinecraftServer server, UUID operation,
            Map<ResourceLocation, GlobalData.Update> updates, ResourceLocation single) {
        try {
            var current = mirror(server);
            checkCount(updates.size());
            var values = new HashMap<ResourceLocation, Snapshot>();
            updates.forEach((id, update) -> {
                var value = update.value();
                if (value.map(tag -> tag.sizeInBytes() > MAX_VALUE).orElse(false))
                    throw new IllegalArgumentException("全局文档超过 128 KiB");
                values.put(id, new Snapshot(update.expectedRevision(), INSTANCE.require(id).schema(), value));
            });
            JsonObject json = MetadataService.header(current);
            json.addProperty("action", "global");
            json.addProperty("operationId", operation.toString());
            if (single == null) json.addProperty("batch", true);
            else json.addProperty("channel", single.toString());
            var body = single == null ? encodeAll(values) : encode(values.get(single));
            var message = ControlMessage.of(MessageType.METADATA_CHANGE, json, MetadataWire.encode(body));
            var connection = GroupRuntime.conn();
            return connection.request(message).thenApplyAsync(reply -> {
                boolean currentReceipt = GroupRuntime.conn() == connection && GroupRuntime.isManagedServer(server)
                        && current.lineage().matches(reply.json())
                        && operation.toString().equals(JsonUtil.getString(reply.json(), "operationId", ""));
                if (currentReceipt && reply.type() == MessageType.ERROR
                        && "global_invariant".equals(JsonUtil.getString(reply.json(), "code", ""))) {
                    String rule = JsonUtil.getString(reply.json(), "rule", "");
                    var id = rule.length() <= 160 ? ResourceLocation.tryParse(rule) : null;
                    if (id != null && id.toString().equals(rule)) throw new GlobalData.InvariantViolation(id);
                }
                if (!currentReceipt || reply.type() != MessageType.METADATA_CHANGE
                        || (single == null) != JsonUtil.getBoolean(reply.json(), "batch", false)
                        || (single != null && !single.toString().equals(JsonUtil.getString(reply.json(), "channel", ""))))
                    throw new IllegalStateException("全局变更未获本次会话的有效确认");
                try {
                    var response = MetadataWire.decode(reply.binary());
                    var received = single == null ? decodeAll(response) : Map.of(single, decode(response));
                    var status = Status.valueOf(JsonUtil.getString(reply.json(), "status", ""));
                    if (!received.keySet().equals(values.keySet()))
                        throw new IllegalStateException("全局回执文档范围不一致");
                    if (status != Status.CONFLICT) for (var id : values.keySet()) {
                        Snapshot before = values.get(id), after = received.get(id);
                        if (after.revision() != before.revision() + 1 || after.schema() != before.schema()
                                || !after.value().equals(before.value()))
                            throw new IllegalStateException("全局回执版本或内容不一致");
                    }
                    return new BatchResult(status, received);
                } catch (IOException e) { throw new java.util.concurrent.CompletionException(e); }
            }, server);
        } catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
    }
}
