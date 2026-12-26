package imsng.player_to_player.metadata;

import com.google.gson.JsonObject;
import imsng.player_to_player.api.GlobalData;
import imsng.player_to_player.api.GlobalData.Result;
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
    private static final GlobalTransactions INSTANCE = new GlobalTransactions();
    private record Channel(int schema, GlobalData.Validator validator) { }
    record Outcome(Result result, MetadataPatch patch) { }
    private final Map<ResourceLocation, Channel> channels = new ConcurrentHashMap<>();

    GlobalTransactions() { }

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
        Channel channel = require(id);
        Objects.requireNonNull(group);
        if (schema != channel.schema || expected < 0 || expected == Long.MAX_VALUE
                || next.map(value -> value.sizeInBytes() > MAX_VALUE).orElse(false))
            throw new IllegalArgumentException("全局文档版本或大小不合法");
        var desired = new Snapshot(expected + 1, schema, next);
        var set = new CompoundTag();
        set.put(PREFIX + id, encode(desired));
        String receipt = "global/" + Objects.requireNonNull(operation);
        synchronized (store) {
            var previous = store.lookupOperation(receipt);
            if (previous.isPresent()) {
                if (!previous.get().set().equals(set) || !previous.get().removed().isEmpty())
                    throw new IllegalArgumentException("同一全局操作号不能用于不同内容");
                return new Outcome(new Result(Status.REPLAYED, desired), null);
            }
            var base = store.snapshot();
            var data = base.data();
            var current = read(data, id);
            if (current.revision() != expected) return new Outcome(new Result(Status.CONFLICT, current), null);
            if (!channel.validator().allow(group, current, desired.value()))
                throw new IllegalArgumentException("中心模组拒绝本次全局数据变更");
            long bytes = set.sizeInBytes();
            int count = 1;
            for (String field : data.getAllKeys()) {
                if (!field.startsWith(PREFIX) || set.contains(field)) continue;
                bytes += Objects.requireNonNull(data.get(field)).sizeInBytes() + 64L + 2L * field.length();
                ++count;
            }
            if (bytes > MAX_TOTAL || count > MAX_KEYS) throw new IllegalStateException("本世界的全局文档总量过大");
            var committed = store.commit(base.worldId(), base.version(), base.term(), receipt, set, Set.of());
            return new Outcome(new Result(Status.COMMITTED, desired), committed);
        }
    }

    static Outcome process(MetadataStore store, UUID group, ControlMessage message, UUID operation) throws IOException {
        var id = new ResourceLocation(JsonUtil.getString(message.json(), "channel", ""));
        if (message.binary().length > MAX_VALUE + 4096) throw new IllegalArgumentException("全局文档报文过大");
        var request = decode(MetadataWire.decode(message.binary()));
        return INSTANCE.commit(store, group, id, request.revision(), request.schema(), operation, request.value());
    }

    private static MetadataSnapshot mirror(MinecraftServer server) {
        if (server == null || !server.isSameThread() || !GroupRuntime.isManagedServer(server)
                || !GroupRuntime.canSimulate() || MetadataRuntime.isApplying() || GroupRuntime.isExitDraining())
            throw new IllegalStateException("需要在活跃计算服主线程访问共享文档");
        return Objects.requireNonNull(MetadataClient.snapshot());
    }

    public static Snapshot current(MinecraftServer server, ResourceLocation id) {
        return INSTANCE.read(mirror(server), id);
    }

    public static CompletableFuture<Result> submit(MinecraftServer server, ResourceLocation id, long expected,
                                                    UUID operation, Optional<CompoundTag> replacement) {
        try {
            var current = mirror(server);
            if (replacement.map(tag -> tag.sizeInBytes() > MAX_VALUE).orElse(false))
                throw new IllegalArgumentException("全局文档超过 128 KiB");
            JsonObject json = MetadataService.header(current);
            json.addProperty("action", "global");
            json.addProperty("channel", id.toString());
            json.addProperty("operationId", operation.toString());
            var value = new Snapshot(expected, INSTANCE.require(id).schema(), replacement);
            var message = ControlMessage.of(MessageType.METADATA_CHANGE, json, MetadataWire.encode(encode(value)));
            var connection = GroupRuntime.conn();
            return connection.request(message).thenApplyAsync(reply -> {
                if (reply.type() != MessageType.METADATA_CHANGE || GroupRuntime.conn() != connection
                        || !GroupRuntime.isManagedServer(server) || !current.lineage().matches(reply.json())
                        || !operation.toString().equals(JsonUtil.getString(reply.json(), "operationId", ""))
                        || !id.toString().equals(JsonUtil.getString(reply.json(), "channel", "")))
                    throw new IllegalStateException("全局变更未获本次会话的有效确认");
                try {
                    return new Result(Status.valueOf(JsonUtil.getString(reply.json(), "status", "")),
                            decode(MetadataWire.decode(reply.binary())));
                } catch (IOException e) { throw new java.util.concurrent.CompletionException(e); }
            }, server);
        } catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
    }
}
