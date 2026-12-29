package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.group.PlayerStateNbt;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * 仅处理未进入正常 EXIT_BEGIN 的主端控制连接丢失。初始冻结由断线队列在原会话锁内执行。
 * 中心只能恢复已确认内容，不承诺最后若干次还未上传的操作；不能把未确认的备份当成存档。
 * 准备通知复用分离等待界面，接管、跟随仍由 ROLE_ASSIGN 和 GROUP_WORLD_READY 完成。
 */
final class PrimaryRecovery {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/recovery");
    private record Member(ControlConnection connection, PlayerUploadOrder tenure) { }
    record Plan(UUID id, UUID source, Map<UUID, Member> members, long started) { }

    private final GlobalConfig config;
    private final GroupTable groups;
    private final ComputeTable computes;
    private final PlayerTable players;
    private final ChunkRegistry registry;
    private final DurableChunkJournal journal;
    private final Path playerDirectory;
    private final Runnable pushPermissions;
    private final BiConsumer<UUID, Set<UUID>> followers;
    private final BooleanSupplier running;

    PrimaryRecovery(GlobalConfig config, GroupTable groups, ComputeTable computes, PlayerTable players,
                    ChunkRegistry registry, DurableChunkJournal journal, Path playerDirectory,
                    Runnable pushPermissions, BiConsumer<UUID, Set<UUID>> followers, BooleanSupplier running) {
        this.config = config;
        this.groups = groups;
        this.computes = computes;
        this.players = players;
        this.registry = registry;
        this.journal = journal;
        this.playerDirectory = playerDirectory;
        this.pushPermissions = pushPermissions;
        this.followers = followers;
        this.running = running;
    }

    /** 校验文件在 IO 池执行，成员间并发等待，不能拖住其他组共用的单线程刷盘队列。 */
    CompletableFuture<Plan> prepare(UUID source, Set<UUID> previous) {
        if (!config.automaticPrimaryRecovery || previous.size() < 2 || !running.getAsBoolean())
            return CompletableFuture.completedFuture(null);
        return CompletableFuture.supplyAsync(() -> inspect(source, previous), ThreadPools.io())
                .thenCompose(plan -> {
                    if (plan == null) return CompletableFuture.completedFuture(null);
                    var replies = plan.members().values().stream()
                            .map(member -> request(plan, member.connection())).toList();
                    return CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new))
                            .thenApply(ignored -> {
                                if (replies.stream().allMatch(reply -> reply.getNow(false))) return plan;
                                cancel(plan, "有成员未确认断线接管，请重新连接。");
                                return null;
                            });
                });
    }

    /** 已经开始接替后，旧主迟到的退出专线只能查询退出结果，不代表旧主恢复了游戏服务。 */
    private static boolean backInGame(UUID source) {
        var connection = HelloHandler.connectionOf(source);
        return connection != null && !connection.isExitOnly();
    }

    private Plan inspect(UUID source, Set<UUID> previous) {
        if (!registry.isExitFrozen(source) || backInGame(source)) return null;
        Map<UUID, Member> members = new HashMap<>();
        Map<ChunkKey, Long> checked = new HashMap<>();
        try {
            for (UUID id : previous) {
                if (source.equals(id)) continue;
                var conn = HelloHandler.connectionOf(id);
                var tenure = groups.playerUploads(source, id);
                if (conn == null || tenure == null || !conn.isResponsive() || !ready(source, id)) return null;
                Path file = playerDirectory.resolve(id + ".dat");
                if (PlayerDataFileStore.pending(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(file) > PlayerStateNbt.MAX_PLAYER_NBT_BYTES) return null;
                byte[] encoded = Files.readAllBytes(file);
                if (!tenure.confirmed(Sha256.hex(encoded))) return null;
                var player = PlayerStateNbt.decodeValidated(encoded);
                var location = PlayerStateNbt.requiredAnchor(player, id);
                // 跨维切换、重生和坐骑恢复需要原主的最终态，状态不确定时保留人工重连路径。
                if (location.isEmpty() || player.contains("RootVehicle")) return null;
                var key = location.get();
                var row = players.get(id);
                if (row == null || !source.equals(row.groupId()) || !row.positionKnown()
                        || !key.dimension().equals(row.dimension()) || key.x() != (int) Math.floor(row.x() / 16)
                        || key.z() != (int) Math.floor(row.z() / 16) || !source.equals(registry.ownerOf(key))) return null;
                if (!checked.containsKey(key)) {
                    var entry = journal.latest(key).orElse(null);
                    if (entry == null || !source.equals(entry.ownerId()) || !ChunkDataHandlers.isRecoveryAnchor(entry))
                        return null;
                    checked.put(key, entry.durableEpoch());
                }
                if (checked.get(key) <= tenure.joinedEpoch) return null;
                members.put(id, new Member(conn, tenure));
            }
        } catch (IOException | RuntimeException error) {
            LOGGER.warn("[P2P-DIAG] event=recovery_unavailable source={} cause={}", source, error.getClass().getSimpleName());
            return null;
        }
        var plan = new Plan(UUID.randomUUID(), source, Map.copyOf(members), System.nanoTime());
        if (candidate(plan) == null || !valid(plan)) return null;
        LOGGER.info("[P2P-DIAG] event=recovery_prepare source={} tx={} members={} anchors={}",
                source, plan.id(), members.size(), checked.size());
        return plan;
    }

    private static CompletableFuture<Boolean> request(Plan plan, ControlConnection connection) {
        JsonObject json = new JsonObject();
        json.addProperty("reason", "primary_lost");
        json.addProperty("groupId", plan.source().toString());
        json.addProperty("splitId", plan.id().toString());
        try {
            return connection.request(ControlMessage.of(MessageType.SPLIT_PREPARE, json))
                    .orTimeout(8, TimeUnit.SECONDS).thenApply(reply -> reply != null
                            && reply.type() == MessageType.SPLIT_PREPARE
                            && JsonUtil.getBoolean(reply.json(), "accepted", false)
                            && plan.id().toString().equals(JsonUtil.getString(reply.json(), "splitId", ""))
                            && plan.source().toString().equals(JsonUtil.getString(reply.json(), "groupId", "")))
                    .exceptionally(error -> false);
        } catch (RuntimeException disconnected) {
            return CompletableFuture.completedFuture(false);
        }
    }

    private boolean ready(UUID source, UUID id) {
        var load = computes.loadOf(id);
        return load != null && source.equals(load.groupId()) && load.recoveryReady() && !load.frozen();
    }

    private UUID candidate(Plan plan) {
        return computes.selectRecovery(plan.source(), plan.members().keySet(), config.minFreeMemoryBytes,
                config.primaryScoreMarginPercent, null);
    }

    private boolean valid(Plan plan) {
        if (!running.getAsBoolean() || backInGame(plan.source())
                || System.nanoTime() - plan.started() >= TimeUnit.SECONDS.toNanos(30)) return false;
        for (var item : plan.members().entrySet()) {
            var member = item.getValue();
            UUID id = item.getKey();
            if (HelloHandler.connectionOf(id) != member.connection() || !member.connection().isResponsive()
                    || !ready(plan.source(), id) || groups.playerUploads(plan.source(), id) != member.tenure())
                return false;
        }
        return true;
    }

    /**
     * 仅由清理线程在刷盘之后调用。WAL 失败抛出让队列保留冻结并重试。
     * 一旦提交，通知失败也不能给旧主重新生成退出凭证。
     */
    boolean commit(Plan plan) {
        UUID next = candidate(plan);
        if (next == null || !registry.recoverDisconnectedGroup(plan.source(), next, plan.members().keySet(),
                groups, () -> valid(plan) && next.equals(candidate(plan)))) {
            cancel(plan, "组成员或可用资源已变化，请重新连接。");
            return false;
        }
        var connection = plan.members().get(next).connection();
        try {
            for (var item : plan.members().entrySet()) {
                UUID id = item.getKey();
                if (HelloHandler.connectionOf(id) == item.getValue().connection() && next.equals(groups.groupOf(id)))
                    players.updateGroupRole(id, next, id.equals(next) ? "primary" : "secondary");
            }
            pushPermissions.run();
            var waiting = new HashSet<>(plan.members().keySet());
            waiting.remove(next);
            if (!waiting.isEmpty()) followers.accept(next, Set.copyOf(waiting));
            if (HelloHandler.connectionOf(next) != connection || !connection.isOpen()
                    || !next.equals(groups.primaryOf(next))) throw new IllegalStateException("接管连接已更换");
            JsonObject role = new JsonObject();
            role.addProperty("role", "primary");
            role.addProperty("groupId", next.toString());
            role.addProperty("primaryClientId", next.toString());
            role.addProperty("splitId", plan.id().toString());
            connection.send(ControlMessage.of(MessageType.ROLE_ASSIGN, role));
            LOGGER.info("[P2P-DIAG] event=recovery_committed tx={} source={} primary={} members={}",
                    plan.id(), plan.source(), next, plan.members().size());
        } catch (RuntimeException error) {
            LOGGER.warn("断主决议已提交，接管通知中断，保留中心存档", error);
            cancel(plan, "接管通知中断，请重新连接。");
            connection.close();
        }
        return true;
    }

    private static void cancel(Plan plan, String reason) {
        JsonObject failure = new JsonObject();
        failure.addProperty("message", reason);
        failure.addProperty("splitId", plan.id().toString());
        plan.members().forEach((id, member) -> {
            var connection = member.connection();
            if (!connection.isOpen() || HelloHandler.connectionOf(id) != connection) return;
            try {
                connection.send(ControlMessage.of(MessageType.SPLIT_FAILED, failure.deepCopy()));
            } catch (RuntimeException error) {
                LOGGER.debug("失联接管等待已结束", error);
            }
        });
    }
}
