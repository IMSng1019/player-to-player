package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import com.mojang.brigadier.ParseResults;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * /forceload query 只读聚合。只在顶层、原版参数和权限都通过时拦截，不广播执行原命令，
 * 因而不会把 /execute、add 或 remove 的副作用放大到各个组。
 */
record ForcedLoadQuery(String dimension, ChunkKey target) {
    static final String RETRY = "强加载清单暂不完整，部分组正在交接或未响应，请稍后重试。";
    private static final int MAX_POSITIONS = 65_536;

    static ForcedLoadQuery parse(String command, ParseResults<CommandSourceStack> parsed, String dimension) {
        if (!command.startsWith("forceload ") && !command.startsWith("minecraft:forceload ")) return null;
        String[] parts = command.trim().split("\\s+");
        if ((parts.length != 2 && parts.length != 4) || !parts[1].equals("query")
                || !parsed.getContext().getSource().hasPermission(2)) return null;
        try {
            Commands.validateParseResults(parsed);
            if (parsed.getContext().getCommand() == null) return null;
            if (parts.length == 2) return new ForcedLoadQuery(dimension, null);
            ChunkPos pos = ColumnPosArgument.getColumnPos(parsed.getContext().build(command), "pos").toChunkPos();
            return new ForcedLoadQuery(dimension, new ChunkKey(dimension, pos.x, pos.z));
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private record Report(UUID primary, ControlConnection connection, BooleanSupplier current,
                          Predicate<ChunkKey> owned, CompletableFuture<ControlMessage> response) { }

    /** 网络并发收集；主线程只读取已经完成的响应及当前的中心票据索引。 */
    CompletableFuture<String> request(GroupTable groups, ChunkRegistry registry,
                                      Function<UUID, ControlConnection> connections,
                                      Supplier<Set<ChunkKey>> stored, Executor main) {
        Map<UUID, UUID> owners = groups.primariesSnapshot();
        Map<UUID, Report> reports = new HashMap<>();
        for (var item : owners.entrySet()) {
            UUID primary = item.getValue();
            var conn = connections.apply(primary);
            if (conn == null || !conn.isResponsive() || registry.isExitFrozen(item.getKey()))
                return CompletableFuture.completedFuture(RETRY);
            var current = groups.primaryAuthority(primary);
            var owned = registry.uploadAuthority(item.getKey());
            JsonObject query = new JsonObject();
            query.addProperty("groupId", item.getKey().toString());
            query.addProperty("dimension", dimension);
            try {
                var reply = conn.request(ControlMessage.of(MessageType.FORCELOAD_QUERY, query))
                        .copy().orTimeout(5, TimeUnit.SECONDS);
                reports.put(item.getKey(), new Report(primary, conn, current, owned, reply));
            } catch (RuntimeException closed) {
                return CompletableFuture.completedFuture(RETRY);
            }
        }
        return CompletableFuture.allOf(reports.values().stream().map(Report::response)
                .toArray(CompletableFuture[]::new)).thenApplyAsync(ignored -> {
            if (!owners.equals(groups.primariesSnapshot())) return RETRY;
            Set<ChunkKey> baseline = stored.get();
            if (baseline == null) return RETRY;
            Set<ChunkKey> forced = new HashSet<>();
            for (ChunkKey key : baseline) {
                if (!dimension.equals(key.dimension())) continue;
                UUID owner = registry.ownerOf(key);
                if (owner == null) forced.add(key);
                else if (!reports.containsKey(owner) || !reports.get(owner).owned().test(key)) return RETRY;
                // 正在模拟的列以持有者当前列表为准，允许覆盖持久化的旧 /forceload add。
            }
            for (var item : reports.entrySet()) {
                UUID group = item.getKey();
                Report report = item.getValue();
                if (connections.apply(report.primary()) != report.connection() || !report.connection().isResponsive()
                        || !report.current().getAsBoolean() || registry.isExitFrozen(group)) return RETRY;
                var reply = report.response().join();
                if (reply.type() != MessageType.FORCELOAD_QUERY) return RETRY;
                JsonObject body = reply.json();
                if (!JsonUtil.getBoolean(body, "ready", false)
                        || !group.toString().equals(JsonUtil.getString(body, "groupId", ""))
                        || !dimension.equals(JsonUtil.getString(body, "dimension", ""))
                        || !body.has("positions") || !body.get("positions").isJsonArray()) return RETRY;
                var positions = body.getAsJsonArray("positions");
                if (positions.size() > MAX_POSITIONS) return RETRY;
                for (var value : positions) {
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return RETRY;
                    ChunkPos pos = new ChunkPos(Long.parseLong(value.getAsString()));
                    ChunkKey key = new ChunkKey(dimension, pos.x, pos.z);
                    if (!report.owned().test(key) || !forced.add(key)) return RETRY;
                }
            }
            return describe(forced);
        }, main).exceptionally(failure -> RETRY);
    }

    private String describe(Set<ChunkKey> forced) {
        if (target != null) return dimension + " 中的区块 " + format(target)
                + (forced.contains(target) ? " 已强制加载" : " 未强制加载");
        if (forced.isEmpty()) return dimension + " 中没有强制加载的区块";
        // 一个控制回复只展示有限数量的坐标，计数涵盖全部记录。
        var examples = new ArrayList<String>();
        forced.stream().sorted(Comparator.comparingInt(ChunkKey::x).thenComparingInt(ChunkKey::z))
                .limit(48).map(ForcedLoadQuery::format).forEach(examples::add);
        return dimension + " 中有 " + forced.size() + " 个强制加载的区块，"
                + String.join("、", examples) + (forced.size() > examples.size() ? " 等" : "");
    }

    private static String format(ChunkKey key) { return "[" + key.x() + ", " + key.z() + "]"; }
}
