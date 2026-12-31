package imsng.player_to_player.metadata;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import imsng.player_to_player.group.CommandFeedback;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.server.GroupTable;
import imsng.player_to_player.server.HelloHandler;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;

/**
 * 中心的世界元数据协调器。所有世界对象只在服务器线程读写；网络线程仅投递任务。
 * 离散请求先得到原版字段结果，再写入带 force 的日志，只有提交成功才返回成功响应。
 * 自然时间每秒采样，压缩与检查点刷盘在后台单飞执行，恢复先应用日志领先于原版
 * level.dat 的状态；离散提交、任期切换及关闭仍保持原有的同步耐久屏障。
 */
public final class MetadataService implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/metadata");
    private static volatile MetadataService current;
    private final MinecraftServer server;
    private final MetadataCheckpointWriter checkpoints;
    /** 分离必须与已提交的检查点按序执行，不能靠网络重试碰撞一个无检查点的瞬间。 */
    private final MetadataTransferTasks transferTasks;
    /** 对外可见版本在主线程收割后才更新，不能把后台已写完但尚未发布的版本用于切换。 */
    private volatile MetadataSnapshot publishedSnapshot;
    private final GroupTable groups;
    private final ChunkRegistry registry;
    private final imsng.player_to_player.registry.PlayerTable players;
    private final MetadataStore store;
    private final Map<UUID, Long> acknowledgements = new HashMap<>();
    private final Map<UUID, SleepReport> sleepReports = new HashMap<>();
    private final Map<UUID, SafetyReport> transferSafety = new java.util.concurrent.ConcurrentHashMap<>();
    private final SpawnLedger naturalSpawns = new SpawnLedger();
    private record SafetyReport(long tick, long term, boolean safe) { }
    private final MetadataSchedules schedules;
    private record SleepReport(long tick, List<MetadataSleepConsensus.Player> players) { }
    private static final class StaleTerm extends IllegalStateException {
        StaleTerm() { super("写入任期已过期，请重新获取快照"); }
    }
    private volatile long ticks;
    private volatile boolean closed;
    private boolean executingRequest;
    private volatile long topology = -1;
    private UUID dragonOwner;
    private boolean traderPending;
    private UUID commandPlayer;
    private List<UUID> commandBossPlayers;

    public MetadataService(MinecraftServer server, GroupTable groups, ChunkRegistry registry,
                           imsng.player_to_player.registry.PlayerTable players,
                           HandlerRegistry handlers, MetadataStore recovered) {
        this.server = server;
        this.groups = groups;
        this.registry = registry;
        this.players = players;
        this.store = recovered;
        schedules = new MetadataSchedules(this, server, groups, registry);
        publishedSnapshot = store.snapshot();
        checkpoints = new MetadataCheckpointWriter(ThreadPools.io(), patch -> {
            MetadataRuntime.setCommittedData(server, store.snapshot().data());
            publish(patch);
        });
        transferTasks = new MetadataTransferTasks(server::execute,
                () -> current == this && !closed, () -> finishCheckpoints(true));
        current = this;
        handlers.on(MessageType.METADATA_SNAPSHOT_REQUEST, (c, m) -> enqueue(c, m, () -> snapshot(c, m)));
        handlers.on(MessageType.METADATA_CATCHUP, (c, m) -> enqueue(c, m, () -> catchup(c, m)));
        handlers.on(MessageType.METADATA_ACK, (c, m) -> enqueue(c, m, () -> acknowledge(c, m)));
        handlers.on(MessageType.METADATA_CHANGE, (c, m) -> {
            if ("global".equals(JsonUtil.getString(m.json(), "action", ""))) {
                var authority = groups.primaryAuthority(c.peerId());
                enqueue(c, m, () -> globalChange(c, m, authority));
            } else enqueue(c, m, () -> change(c, m));
        });
        handlers.on(MessageType.METADATA_EVENT, (c, m) -> {
            var authority = groups.primaryAuthority(c.peerId());
            enqueue(c, m, () -> event(c, m, authority));
        });
    }

    /**
     * 注册合并申请和分离消息时绑定当前中心实例。分离的所有阶段都进入同一主线程队列，避免取消或
     * 状态查询越过尚未执行的准备请求。先发布检查点，再加会话/协调器锁；既不移除
     * transferAllowed 的安全条件，也不让入站线程持锁等待主线程或磁盘。
     *
     * <p>没有元数据服务的独立协调器测试保留原入口；一旦绑定了真实实例，即使该实例
     * 随后关闭或被替换，旧处理器也只能明确拒绝，不能因 current 变空而绕过屏障。</p>
     */
    public static MessageHandler orderedTransferHandler(MessageHandler handler) {
        Objects.requireNonNull(handler);
        MetadataService service = current;
        if (service == null) return handler;
        return (connection, message) -> service.transferTasks.execute(
                action -> HelloHandler.withCurrentSession(connection, () -> {
                    action.run();
                    return true;
                }),
                () -> handler.handle(connection, message),
                failure -> {
                    JsonObject reply = new JsonObject();
                    reply.addProperty("code", "metadata_transfer_unavailable");
                    reply.addProperty("message", failure.getMessage());
                    connection.send(message.reply(MessageType.ERROR, reply, null));
                    LOGGER.warn("迁移元数据发布屏障未完成，保持原组: type={} phase={} reason={}",
                            message.type(), JsonUtil.getString(message.json(), "phase", ""), failure.toString());
                });
    }

    @FunctionalInterface private interface Task { void run() throws Exception; }
    private void enqueue(ControlConnection connection, ControlMessage message, Task task) {
        server.execute(() -> {
            try {
                if (closed) throw new IllegalStateException("元数据服务已关闭");
                // 离散变更需要强顺序；快照、确认及每秒state只读已发布版本，不能为了
                // 一个读请求把后台fsync重新变成主线程等待。已完成结果仍先按序收割。
                finishCheckpoints(message.type() == MessageType.METADATA_CHANGE);
                Exception[] failure = {null};
                // 会话检查和实际提交必须处于同一个会话锁内，不能在检查之后让新HELLO
                // 替换当前连接，再由旧连接排队的任务修改新会话世界。
                boolean active = HelloHandler.withCurrentSession(connection, () -> {
                    try { task.run(); } catch (Exception error) { failure[0] = error; }
                    return true;
                });
                if (!active) {
                    throw new IllegalStateException("控制会话已过期");
                }
                if (failure[0] != null) throw failure[0];
            } catch (Exception error) {
                JsonObject reply = new JsonObject();
                reply.addProperty("accepted", false);
                reply.addProperty("message", error.getMessage());
                reply.addProperty("result", 0);
                if (error instanceof imsng.player_to_player.api.GlobalData.InvariantViolation rejected
                        && message.type() == MessageType.METADATA_CHANGE
                        && "global".equals(JsonUtil.getString(message.json(), "action", ""))) {
                    // 只对中心联合检查明确拒绝的操作提供确定结果。超时、换任期等不能据此另起一笔。
                    reply.addProperty("code", "global_invariant");
                    reply.addProperty("rule", rejected.rule().toString());
                    reply.addProperty("operationId", JsonUtil.getString(message.json(), "operationId", ""));
                    publishedSnapshot.lineage().putInto(reply);
                } else {
                    reply.addProperty("code", error instanceof StaleTerm ? "metadata_stale_term" : "metadata_rejected");
                }
                connection.send(message.reply(MessageType.ERROR, reply, null));
                LOGGER.warn("元数据请求被拒绝 {}: {}", message.type(), error.toString());
            }
        });
    }

    private void checkWorld(JsonObject request, boolean initial) {
        String id = JsonUtil.getString(request, "worldId", "");
        MetadataSnapshot snapshot = publishedSnapshot;
        if (!(initial && id.isEmpty()) && !snapshot.worldId().equals(id)) throw new IllegalArgumentException("世界身份不匹配");
        if (!initial && !snapshot.lineage().matches(request)) throw new IllegalArgumentException("世界实例或恢复代次已改变");
        if (!initial && JsonUtil.getLong(request, "term", -1) != snapshot.term()) throw new StaleTerm();
    }

    private void snapshot(ControlConnection connection, ControlMessage request) throws IOException {
        checkWorld(request.json(), true);
        MetadataSnapshot snapshot = publishedSnapshot;
        JsonObject header = header(snapshot);
        // 全量快照是有界补齐的可靠回退；客户端仍使用连续补丁推进正常增量。
        connection.send(request.reply(MessageType.METADATA_SNAPSHOT, header,
                MetadataWire.encode(MetadataWire.snapshotToTag(snapshot))));
    }

    private void acknowledge(ControlConnection connection, ControlMessage request) {
        checkWorld(request.json(), false);
        long version = JsonUtil.getLong(request.json(), "version", -1);
        if (version < 0 || version > publishedSnapshot.version()) throw new IllegalArgumentException("确认版本非法");
        acknowledgements.merge(connection.peerId(), version, Math::max);
        JsonObject reply = header(publishedSnapshot);
        reply.addProperty("accepted", true);
        connection.send(request.reply(MessageType.METADATA_ACK, reply, null));
    }

    /** 连续日志窗口可用时只传缺失补丁；任期变化、窗口淘汰或合包过大均明确退回快照。 */
    private void catchup(ControlConnection connection, ControlMessage request) throws IOException {
        checkWorld(request.json(), true);
        MetadataSnapshot latest = publishedSnapshot;
        // 补丁历史仍由写锁保护。在途写入期间用协议已有的完整快照回退，不读取尚未
        // 发布的版本，也不等待持锁的压缩/force；随后新补丁会继续按版本顺序广播。
        if (!latest.lineage().matches(request.json()) || checkpoints.isPending()
                || JsonUtil.getLong(request.json(), "term", -1) != latest.term()) {
            snapshot(connection, request);
            return;
        }
        var available = store.patchesAfter(JsonUtil.getLong(request.json(), "version", -1));
        if (available.isEmpty()) {
            snapshot(connection, request);
            return;
        }
        ListTag patches = new ListTag();
        long bytes = 0;
        for (MetadataPatch patch : available.get()) {
            CompoundTag tag = MetadataWire.patchToTag(patch);
            // 合包前逐条累计压缩预算，避免将256个极大扩展字段同时拼成超限控制帧。
            bytes += MetadataWire.encode(tag).length;
            if (bytes > Protocol.MAX_FRAME_BYTES / 2) {
                snapshot(connection, request);
                return;
            }
            patches.add(tag);
        }
        CompoundTag body = new CompoundTag(); body.put("Patches", patches);
        byte[] encoded;
        try { encoded = MetadataWire.encode(body); }
        catch (IOException tooLarge) { snapshot(connection, request); return; }
        connection.send(request.reply(MessageType.METADATA_CATCHUP, header(latest), encoded));
    }

    private UUID primaryGroup(ControlConnection connection) {
        UUID client = connection.peerId();
        UUID group = groups.groupOf(client);
        if (group == null || !client.equals(groups.primaryOf(group))) throw new IllegalStateException("当前会话不是模拟组写入者");
        return group;
    }

    /** 模组文档与时钟、天气、命令共享耐久顺序。回执重放和冲突都不广播历史值。 */
    private void globalChange(ControlConnection connection, ControlMessage request,
                              java.util.function.BooleanSupplier authority) throws Exception {
        checkWorld(request.json(), false);
        UUID group = primaryGroup(connection);
        UUID operation = UUID.fromString(JsonUtil.getString(request.json(), "operationId", ""));
        var outcome = groups.commitAsPrimary(authority, () -> {
            if (registry.isExitFrozen(group)) throw new IllegalStateException("旧组正在交还世界");
            return GlobalTransactions.process(store, group, request, operation);
        });
        if (outcome.patch() != null) {
            MetadataRuntime.setCommittedData(server, store.snapshot().data());
            publish(outcome.patch());
        }
        var response = header(publishedSnapshot);
        response.addProperty("status", outcome.result().status().name());
        response.addProperty("operationId", operation.toString());
        var values = outcome.result().snapshots();
        boolean batch = JsonUtil.getBoolean(request.json(), "batch", false);
        if (batch) response.addProperty("batch", true);
        else response.addProperty("channel", JsonUtil.getString(request.json(), "channel", ""));
        var payload = batch ? GlobalTransactions.encodeAll(values)
                : GlobalTransactions.encode(values.values().iterator().next());
        connection.send(request.reply(MessageType.METADATA_CHANGE, response, MetadataWire.encode(payload)));
    }

    private void change(ControlConnection connection, ControlMessage request) throws Exception {
        checkWorld(request.json(), false);
        UUID group = primaryGroup(connection);
        String operation = JsonUtil.getString(request.json(), "operationId", "");
        UUID.fromString(operation);
        if ("command".equals(JsonUtil.getString(request.json(), "action", ""))) {
            command(connection, request, group, operation);
            return;
        }
        // 自然事件只有被明确授权的模拟字段可以写入；未知字段不默认授予主客户端。
        MetadataPatch proposed = MetadataWire.patchFromTag(MetadataWire.decode(request.binary()));
        if (!operation.equals(proposed.operationId())) throw new IllegalArgumentException("操作身份不一致");
        for (String field : proposed.set().getAllKeys()) {
            if (!("DragonFight".equals(field) && group.equals(dragonOwner))
                    && !MetadataRuntime.canPropose(field, group, store.snapshot().data()))
                throw new IllegalStateException("未取得字段写入权: " + field);
        }
        for (String field : proposed.removed()) {
            if (!MetadataRuntime.canPropose(field, group, store.snapshot().data()))
                throw new IllegalStateException("模拟端不能删除未授权字段: " + field);
        }
        long beforeVersion = store.snapshot().version();
        MetadataPatch committed = store.commit(proposed.worldId(), proposed.baseVersion(), proposed.term(),
                proposed.operationId(), proposed.set(), proposed.removed());
        if (committed.version() > beforeVersion) {
            // 中心自然时钟可能已领先每秒检查点；只将已提交字段覆盖到当前运行态。
            // 重复操作仅返回旧回执，不能把其旧值再次覆盖后来已提交的其他操作。
            MetadataRuntime.apply(server, overlayCommittedFields(MetadataRuntime.capture(server), committed));
        }
        MetadataRuntime.setCommittedData(server, store.snapshot().data());
        publish(committed);
        connection.send(request.reply(MessageType.METADATA_PATCH, header(store.snapshot()),
                MetadataWire.encode(MetadataWire.patchToTag(committed))));
    }

    private void command(ControlConnection connection, ControlMessage request, UUID group, String operation) throws Exception {
        String command = JsonUtil.getString(request.json(), "command", "");
        String player = JsonUtil.getString(request.json(), "playerUuid", "");
        String signature = player + "|" + group + "|" + command + "|"
                + JsonUtil.getString(request.json(), "dimension", "") + "|"
                + JsonUtil.getDouble(request.json(), "x", 0) + "," + JsonUtil.getDouble(request.json(), "y", 0) + "," + JsonUtil.getDouble(request.json(), "z", 0)
                + "|" + JsonUtil.getDouble(request.json(), "xRot", 0) + "," + JsonUtil.getDouble(request.json(), "yRot", 0)
                + "|" + request.json().get("bossPlayers");
        if (!MetadataCommands.isGlobal(command) || command.length() > 32767) throw new IllegalArgumentException("不是受支持的全局叶指令");
        var previous = store.lookupOperation(operation);
        if (previous.isPresent()) {
            CompoundTag result = previous.get().set().getCompound("__p2pCommandResult");
            if (!signature.equals(result.getString("signature"))) throw new IllegalArgumentException("操作 ID 被不同请求复用");
            replyCommand(connection, request, result);
            return;
        }
        int permission = Math.min(2, JsonUtil.getInt(request.json(), "permission", 0));
        if (!player.isEmpty()) {
            UUID id = UUID.fromString(player);
            if (!groups.membersOf(group).contains(id)) throw new IllegalArgumentException("命令玩家不属于当前模拟组");
            permission = server.getProfilePermissions(new GameProfile(id, JsonUtil.getString(request.json(), "source", "")));
        }
        var dimension = ResourceLocation.tryParse(JsonUtil.getString(request.json(), "dimension", "minecraft:overworld"));
        var level = dimension == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimension));
        if (level == null) throw new IllegalArgumentException("命令维度不存在");
        var feedback = new CommandFeedback();
        var source = server.createCommandSourceStack().withSource(feedback).withPermission(permission).withLevel(level)
                .withPosition(new Vec3(JsonUtil.getDouble(request.json(), "x", 0), JsonUtil.getDouble(request.json(), "y", 0), JsonUtil.getDouble(request.json(), "z", 0)))
                .withRotation(new Vec2((float) JsonUtil.getDouble(request.json(), "xRot", 0), (float) JsonUtil.getDouble(request.json(), "yRot", 0)));
        int[] result = {0};
        boolean[] succeeded = {false};
        source = source.withCallback((success, value) -> { result[0] = value; succeeded[0] = success; });
        executingRequest = true;
        try {
            commandPlayer = player.isEmpty() ? null : UUID.fromString(player);
            commandBossPlayers = null;
            if (request.json().has("bossPlayers")) {
                var targets = new ArrayList<UUID>();
                for (var id : request.json().getAsJsonArray("bossPlayers")) {
                    UUID target = UUID.fromString(id.getAsString());
                    if (groups.groupOf(target) == null) throw new IllegalArgumentException("Boss血条目标不在线");
                    targets.add(target);
                }
                commandBossPlayers = List.copyOf(targets);
            }
            schedules.setCommandOrigin(group, source);
            server.getCommands().performPrefixedCommand(source, command);
            CompoundTag receipt = new CompoundTag();
            receipt.putInt("result", result[0]);
            receipt.putBoolean("success", succeeded[0]);
            receipt.putString("message", feedback.joined());
            receipt.putString("signature", signature);
            CompoundTag data = collect();
            data.put("__p2pCommandResult", receipt);
            commitData(data, operation, false);
            replyCommand(connection, request, receipt);
        } catch (Exception error) {
            MetadataRuntime.apply(server, store.snapshot().data());
            throw error;
        } finally {
            executingRequest = false;
            schedules.clearCommandOrigin();
            commandPlayer = null;
            commandBossPlayers = null;
        }
    }

    private void replyCommand(ControlConnection c, ControlMessage request, CompoundTag result) {
        JsonObject reply = header(store.snapshot());
        reply.addProperty("accepted", true);
        reply.addProperty("result", result.getInt("result"));
        reply.addProperty("success", result.getBoolean("success"));
        reply.addProperty("message", result.getString("message"));
        c.send(request.reply(MessageType.METADATA_ACK, reply, null));
    }

    private void event(ControlConnection connection, ControlMessage request,
                       java.util.function.BooleanSupplier authority) throws Exception {
        checkWorld(request.json(), false);
        UUID group = primaryGroup(connection);
        CompoundTag report = MetadataWire.decode(request.binary());
        byte[] spawnReply = null;
        if ("state".equals(JsonUtil.getString(request.json(), "action", ""))) {
            var samples = report.contains("NaturalSpawns", Tag.TAG_COMPOUND)
                    ? SpawnLedger.read(report.getCompound("NaturalSpawns")) : null;
            List<MetadataSleepConsensus.Player> players = new ArrayList<>();
            for (Tag entry : report.getList("Players", Tag.TAG_COMPOUND)) {
                CompoundTag p = (CompoundTag) entry;
                UUID id = p.hasUUID("uuid") ? p.getUUID("uuid") : UUID.fromString(p.getString("uuid"));
                players.add(new MetadataSleepConsensus.Player(id, p.getString("dimension"),
                        p.getBoolean("eligible"), p.getBoolean("deep"), p.getBoolean("canSkip")));
            }
            // 在同一任期内核对入队时权限、成员归属和当前主端集合。组表已换代而世界任期尚未
            // 发布时不发额度，也不接受旧安全报告。解压、回执编码和世界保存均在短锁之外。
            var allocation = groups.commitAsPrimary(authority, () -> {
                if (groups.primaryRevision() != topology) throw new StaleTerm();
                var members = groups.membersOf(group);
                players.removeIf(player -> !members.contains(player.id()));
                var config = imsng.player_to_player.core.NodeContext.get().config();
                var grant = samples == null ? null : config != null && !config.coordinateNaturalSpawns
                        ? SpawnLedger.Grant.VANILLA
                        : naturalSpawns.allocate(group, groups.primariesSnapshot().keySet(), publishedSnapshot.term(),
                                System.nanoTime(), samples);
                sleepReports.put(group, new SleepReport(ticks, List.copyOf(players)));
                transferSafety.put(group, new SafetyReport(ticks, publishedSnapshot.term(), report.getBoolean("transferSafe")));
                return grant;
            });
            if (allocation != null) spawnReply = MetadataWire.encode(allocation.encode());
            if (group.equals(dragonOwner) && report.contains("DragonFight", Tag.TAG_COMPOUND)
                    && !Objects.equals(report.get("DragonFight"), publishedSnapshot.data().get("DragonFight"))) {
                CompoundTag data = collect();
                data.put("DragonFight", report.getCompound("DragonFight").copy());
                commitData(data, UUID.randomUUID().toString(), false);
                MetadataRuntime.apply(server, store.snapshot().data());
            }
        }
        JsonObject reply = header(publishedSnapshot);
        reply.addProperty("accepted", true);
        connection.send(request.reply(MessageType.METADATA_ACK, reply, spawnReply));
    }

    public static void tick(MinecraftServer server) {
        MetadataService service = current;
        if (service != null && service.server == server && !service.closed) service.tick();
    }

    private void tick() {
        ticks++;
        try {
            finishCheckpoints(false);
            long view = groups.primaryRevision();
            if (view != topology) {
                finishCheckpoints(true);
                store.advanceTerm();
                acknowledgements.clear();
                sleepReports.clear();
                transferSafety.clear();
                broadcastSnapshot();
                topology = view;
            }
            boolean wasRaining = server.getWorldData().overworldData().isRaining();
            boolean wasThundering = server.getWorldData().overworldData().isThundering();
            MetadataRuntime.advanceAuthority(server);
            if (wasRaining != server.getWorldData().overworldData().isRaining()
                    || wasThundering != server.getWorldData().overworldData().isThundering()) {
                commitData(collect(), UUID.randomUUID().toString(), false);
            }
            schedules.tick();
            if (ticks % 20 == 0) {
                updateDragonOwner();
                decideSleep();
                // 慢盘时至多保留一份在途样本。中间自然时间样本可合并，下一周期重新
                // 采集最新运行态；不能先采集并排队，否则会覆盖其后执行的离散命令。
                if (!checkpoints.isPending()) {
                    commitData(collect(), UUID.randomUUID().toString(), true);
                }
            }
            if (MetadataRuntime.advanceTraderChance(server) && !traderPending) dispatchTrader();
        } catch (Exception error) {
            // 无法确认权威状态时不继续推进，断开控制面令所有计算端进入暂停门控。
            failMetadata(error);
        }
    }

    private void decideSleep() throws IOException {
        if (groups.primaryRevision() != topology) return;
        List<MetadataSleepConsensus.Player> all = new ArrayList<>();
        // 任一在线组缺失新鲜报告时不跳夜，避免网络延迟将醒着的人从分母抹掉。
        for (UUID group : groups.primariesSnapshot().keySet()) {
            if (imsng.player_to_player.server.P2PServerService.isGroupTransitioning(group)) return;
            SleepReport report = sleepReports.get(group);
            if (report == null || ticks - report.tick() > 60) return;
            for (var player : report.players()) if (groups.membersOf(group).contains(player.id())) all.add(player);
        }
        for (var level : server.getAllLevels()) {
            String dimension = level.dimension().location().toString();
            if (!level.canSleepThroughNights() || !MetadataSleepConsensus.canSkip(all, dimension,
                    level.getGameRules().getInt(GameRules.RULE_PLAYERS_SLEEPING_PERCENTAGE))) continue;
            if (level.getGameRules().getBoolean(GameRules.RULE_DAYLIGHT)) {
                long next = server.overworld().getDayTime() + 24000L;
                server.overworld().setDayTime(next - next % 24000L);
            }
            if (level.getGameRules().getBoolean(GameRules.RULE_WEATHER_CYCLE)) server.overworld().setWeatherParameters(0, 0, false, false);
            commitData(collect(), UUID.randomUUID().toString(), false);
            JsonObject wake = new JsonObject(); wake.addProperty("dimension", dimension);
            broadcastEvent("wake", wake);
            sleepReports.clear();
            break; // 全局昼夜只跳一次；下一轮重新采集玩家，避免同一批报告重复跳夜。
        }
    }

    private void updateDragonOwner() {
        UUID owner = registry.ownerOf(new ChunkKey("minecraft:the_end", 0, 0));
        dragonOwner = owner;
        for (var entry : groups.primariesSnapshot().entrySet()) {
            JsonObject data = new JsonObject();
            data.addProperty("enabled", entry.getKey().equals(owner));
            sendEvent(entry.getValue(), "dragon_authority", data);
        }
    }

    private void dispatchTrader() throws IOException {
        commitData(collect(), UUID.randomUUID().toString(), false);
        List<UUID> candidates = new ArrayList<>();
        for (var entry : sleepReports.entrySet()) {
            if (ticks - entry.getValue().tick() > 60) continue;
            for (var p : entry.getValue().players())
                if (p.eligible() && p.dimension().equals("minecraft:overworld") && groups.membersOf(entry.getKey()).contains(p.id())) candidates.add(p.id());
        }
        if (candidates.isEmpty()) return;
        UUID player = candidates.get(server.overworld().getRandom().nextInt(candidates.size()));
        UUID group = groups.groupOf(player);
        UUID primary = group == null ? null : groups.primaryOf(group);
        ControlConnection c = primary == null ? null : HelloHandler.connectionOf(primary);
        if (c == null || !c.isOpen()) return;
        JsonObject data = header(store.snapshot());
        data.addProperty("action", "trader_attempt");
        data.addProperty("playerUuid", player.toString());
        data.addProperty("invocationId", UUID.randomUUID().toString());
        traderPending = true;
        c.request(ControlMessage.of(MessageType.METADATA_EVENT, data)).whenComplete((reply, error) -> server.execute(() -> {
            traderPending = false;
            // 生成是否成功不明时不补发；下次仍由唯一中心时钟产生新的机会。
            if (error == null && reply != null && reply.binary().length > 0) {
                try {
                    CompoundTag result = MetadataWire.decode(reply.binary());
                    CompoundTag fields = collect();
                    if (result.contains("WanderingTraderId")) fields.put("WanderingTraderId", Objects.requireNonNull(result.get("WanderingTraderId")).copy());
                    if (JsonUtil.getBoolean(reply.json(), "spawned", false)) fields.putInt("WanderingTraderSpawnChance", 25);
                    commitData(fields, UUID.randomUUID().toString(), false);
                    MetadataRuntime.apply(server, store.snapshot().data());
                } catch (Exception failure) { LOGGER.error("商人生成结果无法提交", failure); }
            }
        }));
    }

    CompoundTag collect() throws IOException {
        // 只有主线程采集世界对象。先合并已确认的自然检查点，保留其内部路由/镜像字段；
        // 离散操作可以等待一次在途写入，普通周期采样则由 tick 的单飞检查避免等待。
        finishCheckpoints(true);
        CompoundTag data = store.snapshot().data();
        CompoundTag captured = MetadataRuntime.capture(server);
        for (String field : new ArrayList<>(data.getAllKeys())) {
            if (!field.startsWith("__p2p") && MetadataFieldPolicy.ownership(field) != MetadataAdapter.Ownership.PRESERVED
                    && !captured.contains(field)) data.remove(field);
        }
        for (String field : captured.getAllKeys()) {
            if (!field.startsWith("__p2p")) data.put(field, Objects.requireNonNull(captured.get(field)).copy());
        }
        data.putLong("__p2pSampledAtMillis", System.currentTimeMillis());
        if (schedules != null) schedules.decorateRoutes(data);
        return data;
    }

    static CompoundTag overlayCommittedFields(CompoundTag live, MetadataPatch patch) {
        CompoundTag result = live.copy();
        patch.removed().forEach(result::remove);
        CompoundTag set = patch.set();
        for (String key : set.getAllKeys()) result.put(key, Objects.requireNonNull(set.get(key)).copy());
        return result;
    }

    void commitData(CompoundTag data, String operation, boolean checkpoint) throws IOException {
        finishCheckpoints(true);
        MetadataSnapshot previous = store.snapshot();
        CompoundTag before = previous.data();
        CompoundTag changed = new CompoundTag();
        for (String key : data.getAllKeys()) {
            if (key.equals("Player") || key.equals("LastPlayed") || key.equals("SizeOnDisk")) continue;
            if (!Objects.equals(data.get(key), before.get(key))) changed.put(key, Objects.requireNonNull(data.get(key)).copy());
        }
        Set<String> removed = new HashSet<>(before.getAllKeys());
        removed.removeAll(data.getAllKeys());
        if (changed.isEmpty() && removed.isEmpty()) return;
        if (checkpoint) {
            // changed/removed 是本次采集独占的副本，后台不再访问服务器对象或可变运行态。
            checkpoints.submit(() -> store.checkpointChanges(changed, removed));
            return;
        }
        MetadataPatch patch = store.commit(previous.worldId(), previous.version(), previous.term(), operation, changed, removed);
        MetadataRuntime.setCommittedData(server, store.snapshot().data());
        publish(patch);
    }

    private void publish(MetadataPatch patch) throws IOException {
        publishedSnapshot = store.snapshot();
        ControlMessage message = ControlMessage.of(MessageType.METADATA_PATCH, header(store.snapshot()),
                MetadataWire.encode(MetadataWire.patchToTag(patch)));
        for (UUID primary : groups.primariesSnapshot().values()) {
            ControlConnection connection = HelloHandler.connectionOf(primary);
            if (connection != null && connection.isOpen()) connection.send(message);
        }
    }

    private void broadcastSnapshot() throws IOException {
        var snapshot = store.snapshot();
        publishedSnapshot = snapshot;
        var message = ControlMessage.of(MessageType.METADATA_SNAPSHOT, header(snapshot), MetadataWire.encode(MetadataWire.snapshotToTag(snapshot)));
        for (UUID primary : groups.primariesSnapshot().values()) {
            var connection = HelloHandler.connectionOf(primary);
            if (connection != null && connection.isOpen()) connection.send(message);
        }
    }

    private void broadcastEvent(String action, JsonObject json) {
        for (UUID primary : groups.primariesSnapshot().values()) sendEvent(primary, action, json.deepCopy());
    }

    private void sendEvent(UUID primary, String action, JsonObject json) {
        var c = HelloHandler.connectionOf(primary);
        if (c == null || !c.isOpen()) return;
        json.addProperty("action", action);
        json.addProperty("worldId", store.snapshot().worldId());
        store.snapshot().lineage().putInto(json);
        json.addProperty("term", store.snapshot().term());
        c.send(ControlMessage.of(MessageType.METADATA_EVENT, json));
    }

    JsonObject eventHeader() { return header(publishedSnapshot); }

    static JsonObject header(MetadataSnapshot snapshot) {
        JsonObject header = new JsonObject();
        snapshot.lineage().putInto(header);
        header.addProperty("worldId", snapshot.worldId());
        header.addProperty("version", snapshot.version());
        header.addProperty("term", snapshot.term());
        CompoundTag data = snapshot.data();
        header.addProperty("sampledAtMillis", data.contains("__p2pSampledAtMillis")
                ? data.getLong("__p2pSampledAtMillis") : System.currentTimeMillis());
        return header;
    }

    public static CompoundTag committedData() { var service = current; return service == null ? null : service.publishedSnapshot.data(); }
    public static boolean isAuthorityActive(MinecraftServer server) { var service = current; return service != null && service.server == server; }
    public static long version() { var service = current; return service == null ? -1 : service.publishedSnapshot.version(); }
    public static long term() { var service = current; return service == null ? -1 : service.publishedSnapshot.term(); }
    /** 原COMMAND_RELAY入口仍负责玩家权限校验，此上下文只用于计划事件的稳定路由。 */
    public static void beginLocalCommand(UUID group, UUID player, CommandSourceStack source) {
        var service = current;
        if (service != null && service.server == source.getServer()) {
            service.commandPlayer = player;
            service.schedules.setCommandOrigin(group, source);
        }
    }
    public static void endLocalCommand(MinecraftServer server) {
        var service = current;
        if (service != null && service.server == server) {
            service.schedules.clearCommandOrigin();
            service.commandPlayer = null;
            service.commandBossPlayers = null;
        }
    }
    public static Integer tryBossPlayers(com.mojang.brigadier.context.CommandContext<?> context, CommandSourceStack source) {
        var service = current;
        if (service == null || service.server != source.getServer()) return null;
        return MetadataBossPlayers.execute(context, source, service.players, service.commandPlayer, service.commandBossPlayers);
    }
    public static boolean transferAllowed(UUID group) {
        var service = current;
        if (service == null) return true;
        if (service.closed || service.checkpoints.isPending() || service.groups.primaryRevision() != service.topology)
            return false;
        SafetyReport report = service.transferSafety.get(group);
        return report != null && report.safe() && report.term() == service.publishedSnapshot.term()
                && service.ticks - report.tick() <= 60;
    }

    public static void afterLocalCommand(MinecraftServer server) {
        var service = current;
        if (service == null || service.server != server || service.executingRequest || service.closed) return;
        try {
            service.commitData(service.collect(), UUID.randomUUID().toString(), false);
        } catch (IOException error) { throw new IllegalStateException("全局命令未能耐久提交", error); }
    }

    /** 失败会封停全服务，而不只是丢弃一次自然采样后继续接受更新。 */
    private void finishCheckpoints(boolean wait) throws IOException {
        try {
            if (wait) checkpoints.drain();
            else checkpoints.poll();
        } catch (IOException error) {
            failMetadata(error);
            throw error;
        }
    }

    private void failMetadata(Exception error) {
        if (closed) return;
        LOGGER.error("世界元数据推进/耐久提交失败，关闭元数据会话", error);
        closed = true;
        for (UUID primary : groups.primariesSnapshot().values()) {
            ControlConnection connection = HelloHandler.connectionOf(primary);
            if (connection != null) connection.close();
        }
    }

    @Override public void close() throws IOException {
        IOException failure = null;
        try {
            if (!closed) {
                finishCheckpoints(true);
                // 最终标记和完整尾部写入同一条强制落盘的 WAL，随后才允许原版保存对应标记。
                CompoundTag finalData = collect();
                MetadataRecovery.seal(finalData);
                commitData(finalData, UUID.randomUUID().toString(), false);
            }
            checkpoints.close(); // 最终采样先耐久完成，随后才允许关闭 WAL 文件句柄。
        } catch (IOException error) {
            failure = error;
            failMetadata(error);
        } finally {
            closed = true;
            if (current == this) current = null;
            try { store.close(); }
            catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }
}
