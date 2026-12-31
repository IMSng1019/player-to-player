package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeScore;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.registry.*;
import imsng.player_to_player.util.Sha256;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 使用真实 HELLO、计划、双方冻结屏障和本地 WAL，传输层以记录报文的内存连接代替。 */
class OwnershipMergeTest {
    @TempDir Path temporary;
    private final GroupTable groups = new GroupTable();
    private final ComputeTable election = new ComputeTable();
    private final Peer source = new Peer();
    private final Peer target = new Peer();
    private final Map<MessageType, MessageHandler> handlers = new EnumMap<>(MessageType.class);
    private final ChunkKey key = new ChunkKey("minecraft:the_nether", -10, 2);
    private final ChunkKey blocker = new ChunkKey("minecraft:the_nether", -7, 2);
    private final ChunkKey requested = new ChunkKey("minecraft:the_nether", -8, 2);
    private Path wal;
    private ChunkRegistry registry;
    private MergeCoordinator coordinator;
    private JsonObject plan;
    private final List<ExitCommitPayload> saved = new ArrayList<>();
    private int checkpointChunks;
    private String digest = "a".repeat(64);
    private boolean failSave;

    @BeforeEach
    void prepare() throws Exception {
        SharedConstants.tryDetectVersion();
        wal = temporary.resolve("registry.jsonl");
        registry = new ChunkRegistry(null, null, new RegistryMutationJournal(wal));
        GlobalConfig config = new GlobalConfig();
        ComputeTable computes = new ComputeTable();
        PlayerTable players = new PlayerTable();
        HelloHandler hello = new HelloHandler(config, computes,
                new EnvironmentSnapshotManager(temporary.resolve("source"),
                        temporary.resolve("repository"), List.of(), 10), "world", players, null);
        for (Peer peer : List.of(source, target)) {
            JsonObject request = new JsonObject();
            request.addProperty("version", Protocol.VERSION);
            request.addProperty("clientId", peer.id.toString());
            request.addProperty("playerName", peer == source ? "Source" : "Target");
            request.addProperty("mode", "client");
            if (peer == source) {
                request.addProperty("simulationLinks", 1);
                request.addProperty("simulationNetworks", 1);
            }
            hello.handle(peer, ControlMessage.of(MessageType.HELLO, request));
            String environment = "a".repeat(64);
            assertEquals("", EnvironmentAdmissionGate.SERVER.admit(groups, peer.id, environment,
                    () -> environment, () -> groups.createGroup(peer.id)));
        }
        ChunkDataHandlers data = ChunkDataHandlers.register(handlers::put, null, registry);
        coordinator = MergeCoordinator.register(handlers::put, config, registry, groups,
                election, players, new PermissionRelay(null, groups), data, payload -> {
                    if (failSave) throw new IllegalStateException("模拟世界 WAL 写入失败");
                    assertEquals(source.id, groups.primaryOf(source.id));
                    for (ChunkKey written : payload.writtenChunks()) {
                        assertEquals(source.id, registry.ownerOf(written));
                    }
                    saved.add(payload);
                    return Set.of();
                });
        assertTrue(registry.tryClaim(key, source.id).granted());
        assertTrue(registry.tryClaim(blocker, target.id).granted());
    }

    private void requestMerge(JsonObject request) {
        request.addProperty("targetGroupId", target.id.toString());
        handlers.get(MessageType.MERGE_REQUEST).handle(source,
                ControlMessage.of(MessageType.MERGE_REQUEST, request));
    }

    private void prepareContact() {
        assertTrue(registry.tryClaim(requested, source.id, groups.primaryAuthority(source.id)).mergeable());
        JsonObject request = new MergeContact(requested, blocker).toJson();
        request.addProperty("recheckContact", true);
        requestMerge(request);
        plan = source.message(MessageType.MERGE_PLAN);
        assertTrue(plan.get("startReceiver").getAsBoolean());
        assertEquals(source.id.toString(), plan.getAsJsonArray("sourceMembers").get(0).getAsString());
        assertEquals(1, plan.getAsJsonArray("sourceMembers").size());
        progress(source, "transport_ready");
        progress(target, "transport_ready");
        assertEquals("check_contact", source.message(MessageType.MERGE_PROGRESS).get("phase").getAsString());
        assertFalse(source.messages.containsKey(MessageType.MERGE_START));
        assertFalse(target.messages.containsKey(MessageType.MERGE_START));
    }

    private void confirm(Peer peer, Map<ChunkKey, ChunkKey> contacts) {
        JsonObject reply = new JsonObject();
        reply.add("mergeId", plan.get("mergeId"));
        reply.addProperty("phase", "contact_checked");
        reply.addProperty("success", true);
        reply.add("contacts", MergeContact.encode(contacts));
        handlers.get(MessageType.MERGE_PROGRESS).handle(peer, ControlMessage.of(MessageType.MERGE_PROGRESS, reply));
    }

    private void startTransfer() throws Exception {
        prepareContact();
        confirm(source, Map.of(requested, blocker));
        assertNotNull(source.message(MessageType.MERGE_START));
        assertNotNull(target.message(MessageType.MERGE_START));
        fragment("player", source.id.toString(), new byte[]{1, 2, 3});
        progress(target, "caught_up");
    }

    private void fragment(String kind, String key, byte[] payload) throws Exception {
        JsonObject body = new JsonObject();
        body.add("mergeId", plan.get("mergeId"));
        body.addProperty("kind", kind);
        body.addProperty("key", key);
        body.addProperty("part", 0);
        body.addProperty("totalBytes", payload.length);
        body.addProperty("sha256", Sha256.hex(payload));
        source.accepted = new CompletableFuture<>();
        handlers.get(MessageType.MERGE_CHECKPOINT).handle(source,
                ControlMessage.of(MessageType.MERGE_CHECKPOINT, body, payload));
        assertTrue(source.accepted.get(5, TimeUnit.SECONDS));
    }

    private void stageChunk() throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", key.x());
        tag.putInt("zPos", key.z());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, out);
        fragment("chunk", key.asString(), out.toByteArray());
        checkpointChunks = 1;
    }

    @AfterEach
    void cleanup() {
        if (coordinator != null) coordinator.shutdown();
        HelloHandler.clearAll();
        EnvironmentAdmissionGate.SERVER.clear();
    }

    @Test
    void reverseDemandReusesPreparedTransportWhenInitiatorTurnsAround() {
        assertTrue(registry.tryClaim(requested, source.id, groups.primaryAuthority(source.id)).mergeable());
        assertTrue(registry.tryClaim(key, target.id, groups.primaryAuthority(target.id)).mergeable());
        JsonObject request = new MergeContact(requested, blocker).toJson();
        request.addProperty("recheckContact", true);
        requestMerge(request);
        plan = source.message(MessageType.MERGE_PLAN);
        progress(source, "transport_ready");
        JsonObject ready = new JsonObject();
        ready.add("mergeId", plan.get("mergeId"));
        ready.addProperty("phase", "transport_ready");
        ready.addProperty("success", true);
        ready.addProperty("recheckContact", true);
        handlers.get(MessageType.MERGE_PROGRESS).handle(target, ControlMessage.of(MessageType.MERGE_PROGRESS, ready));
        assertEquals("check_contact", target.message(MessageType.MERGE_PROGRESS).get("phase").getAsString());
        confirm(source, Map.of());
        confirm(source, Map.of()); // 同一方重复空答复不能替对方撤销计划。
        assertFalse(source.messages.containsKey(MessageType.MERGE_ABORT));
        assertFalse(source.messages.containsKey(MessageType.MERGE_START));
        confirm(target, Map.of(key, key));
        assertNotNull(source.message(MessageType.MERGE_START));
        assertEquals(1, coordinator.contactStats().presyncStarts());
    }

    private RoleAssignHandler singleGroupRoles(PlayerTable roster, java.util.function.Predicate<UUID> exiting) {
        registry.releaseAll(source.id);
        registry.releaseAll(target.id);
        groups.removeClient(source.id);
        groups.removeClient(target.id);
        roster.declare(source.id, "Source");
        roster.declare(target.id, "Target");
        var config = imsng.player_to_player.util.JsonUtil.GSON.fromJson(
                "{\"singleComputeGroup\":true}", GlobalConfig.class);
        return new RoleAssignHandler(null, config, registry, groups, election,
                null, null, roster, new PermissionRelay(null, groups), exiting);
    }

    private void worldReady(Peer host) {
        var ready = new JsonObject();
        ready.addProperty("groupId", host.id.toString());
        handlers.get(MessageType.GROUP_WORLD_READY).handle(host, ControlMessage.of(MessageType.GROUP_WORLD_READY, ready));
    }

    @Test
    void singleGroupColdJoinWaitsAcrossDimensionsAndNeverStealsAHealthyHost() {
        var roster = new PlayerTable();
        var roles = singleGroupRoles(roster, ignored -> false);
        var request = ControlMessage.of(MessageType.ROLE_REQUEST);
        var distant = new ChunkKey("minecraft:overworld", 2048, 2048);
        election.report(target.id, new ComputeScore("strong", 5000, 0, "fast", 4L << 30, 8L << 30));
        election.report(source.id, new ComputeScore("current", 500, 0, "slow", 2L << 30, 8L << 30));
        roles.assignRole(source, request, source.id, key);
        var grant = groups.primaryAuthority(source.id);
        assertTrue(registry.tryClaim(key, source.id).granted());
        worldReady(new Peer(source.id)); // 同 UUID 的旧连接不能代替正在加载的房主。
        roles.assignRole(target, request, target.id, distant);
        assertNull(groups.groupOf(target.id), "启动窗口内不能另建计算组或发布尚未开放的游戏端口");
        assertEquals("primary_starting", target.message(MessageType.ERROR).get("code").getAsString());
        worldReady(source);
        roles.assignRole(target, request, target.id, distant);
        assertEquals("secondary", target.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
        assertEquals(source.id, groups.groupOf(target.id));
        assertNull(registry.ownerOf(distant));
        var uploads = groups.playerUploads(source.id, target.id);
        roles.assignRole(target, request, target.id, key);
        assertTrue(grant.getAsBoolean());
        assertSame(uploads, groups.playerUploads(source.id, target.id), "重试不能重置已接收的玩家序号");
        assertEquals(Map.of(source.id, source.id), groups.primariesSnapshot());
    }

    @Test
    void singleGroupWaitsForRetirementAndANewTenureRequiresAnotherReady() {
        var exiting = new HashSet<UUID>();
        var roles = singleGroupRoles(new PlayerTable(), exiting::contains);
        var request = ControlMessage.of(MessageType.ROLE_REQUEST);
        var distant = new ChunkKey("minecraft:overworld", 2048, 2048);
        roles.assignRole(source, request, source.id, key);
        worldReady(source);
        source.responsive = false;
        roles.assignRole(target, request, target.id, distant);
        assertNull(groups.groupOf(target.id), "半开连接仍占用唯一写者名额");
        assertEquals("primary_unresponsive", target.message(MessageType.ERROR).get("code").getAsString());
        source.responsive = true;
        exiting.add(source.id);
        roles.assignRole(target, request, target.id, distant);
        assertNull(groups.groupOf(target.id));
        assertEquals("primary_starting", target.message(MessageType.ERROR).get("code").getAsString());
        groups.removeClient(source.id);
        exiting.clear();
        roles.assignRole(source, request, source.id, key);
        roles.assignRole(target, request, target.id, distant);
        assertNull(groups.groupOf(target.id), "同一连接重建组不能沿用上轮就绪标记");
        groups.removeClient(source.id);
        roles.assignRole(target, request, target.id, distant);
        assertEquals("primary", target.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
        assertEquals(Map.of(target.id, target.id), groups.primariesSnapshot());
    }

    @Test
    void repeatedSecondaryRoleRequestKeepsPlayerUploadOrderEvenAfterMovingAway() {
        registry.releaseAll(source.id);
        groups.removeClient(source.id);
        var roster = new PlayerTable();
        roster.declare(source.id, "Source");
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, roster, new PermissionRelay(null, groups));
        var request = ControlMessage.of(MessageType.ROLE_REQUEST);
        roles.assignRole(source, request, source.id, blocker);
        var uploads = groups.playerUploads(target.id, source.id);
        assertNotNull(uploads);
        roles.assignRole(source, request, source.id, new ChunkKey("minecraft:overworld", 100, 20));
        assertEquals("secondary", source.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
        assertSame(uploads, groups.playerUploads(target.id, source.id));
    }

    @Test
    void nearbySimultaneousColdJoinsWaitUntilTheFirstOwnerHasARealLocation() {
        registry.releaseAll(source.id);
        registry.releaseAll(target.id);
        groups.removeClient(source.id);
        groups.removeClient(target.id);
        var roster = new PlayerTable();
        roster.declare(source.id, "Source");
        roster.declare(target.id, "Target");
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, roster, new PermissionRelay(null, groups));
        var a = new ChunkKey("minecraft:overworld", 2, 0);
        var b = new ChunkKey("minecraft:overworld", 0, 0);
        roles.assignRole(source, ControlMessage.of(MessageType.ROLE_REQUEST), source.id, a);
        assertEquals("primary", source.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
        roles.assignRole(target, ControlMessage.of(MessageType.ROLE_REQUEST), target.id, b);
        assertEquals("primary_starting", target.message(MessageType.ERROR).get("code").getAsString());
        assertNull(groups.groupOf(target.id));
        assertNull(registry.ownerOf(b), "启动意向不能伪造真实的区块占用");
        assertTrue(registry.tryClaim(b, source.id).granted());
        roster.updatePosition(source.id, a.dimension(), 36, 70, 3);
        roles.assignRole(target, ControlMessage.of(MessageType.ROLE_REQUEST), target.id, b);
        assertEquals("secondary", target.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
        assertEquals(source.id, groups.groupOf(target.id));
    }

    @Test
    void coldLaunchIntentDoesNotBlockDistantPlayersAndExpiresWithTheGroup() {
        registry.releaseAll(source.id);
        registry.releaseAll(target.id);
        groups.removeClient(source.id);
        groups.removeClient(target.id);
        var roster = new PlayerTable();
        roster.declare(source.id, "Source");
        roster.declare(target.id, "Target");
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, roster, new PermissionRelay(null, groups));
        var request = ControlMessage.of(MessageType.ROLE_REQUEST);
        var point = new ChunkKey("minecraft:overworld", 2, 0);
        roles.assignRole(source, request, source.id, point);
        roles.assignRole(target, request, target.id, new ChunkKey("minecraft:overworld", 100, 0));
        assertEquals(target.id, groups.primaryOf(target.id));
        groups.removeClient(source.id);
        groups.removeClient(target.id);
        roles.assignRole(target, request, target.id, point);
        assertEquals(target.id, groups.primaryOf(target.id));
        assertNull(registry.ownerOf(point));
    }

    @Test
    void marginallyFasterJoinerAvoidsDisruptingAHealthyGroup() {
        assertTrue(registry.release(key, source.id));
        election.report(source.id, new ComputeScore("similar", 1050, 0, "unknown", 2L << 30, 4L << 30));
        election.report(target.id, new ComputeScore("current", 1000, 0, "unknown", 2L << 30, 4L << 30));
        JsonObject assignment = assignNewcomer(blocker);
        assertEquals("secondary", assignment.get("role").getAsString());
        assertFalse(assignment.has("joinContact"));
    }

    @Test
    void strongerNewcomerCanTriggerAndConfirmAsReceiverWithoutAnyExistingClaims() {
        assertTrue(registry.release(key, source.id));
        election.report(source.id, new ComputeScore("strong", 3000, 0, "unknown", 2L << 30, 4L << 30));
        election.report(target.id, new ComputeScore("weak", 1000, 0, "unknown", 2L << 30, 4L << 30));
        JsonObject assignment = assignNewcomer(blocker);
        assertEquals("primary", assignment.get("role").getAsString());
        assertTrue(assignment.has("joinContact"), "强者必须在登录前获知应主动申请的落点");
        ChunkKey contact = ChunkKey.parse(assignment.get("joinContact").getAsString());
        assertEquals(blocker, contact);
        assertTrue(registry.claimsOf(source.id).isEmpty(), "指派本身不能提前获得读写权");
        assertEquals(target.id, registry.ownerOf(blocker));
        var denied = registry.tryClaim(contact, source.id, groups.primaryAuthority(source.id));
        assertTrue(denied.mergeable());
        JsonObject request = new MergeContact(contact, denied.blockingChunk()).toJson();
        request.addProperty("recheckContact", true);
        requestMerge(request);
        plan = source.message(MessageType.MERGE_PLAN);
        assertEquals(source.id.toString(), plan.get("newPrimaryClientId").getAsString());
        progress(target, "transport_ready");
        progress(source, "transport_ready");
        assertEquals("check_contact", source.message(MessageType.MERGE_PROGRESS).get("phase").getAsString());
        assertFalse(target.messages.containsKey(MessageType.MERGE_START));
        confirm(source, Map.of(blocker, blocker));
        assertNotNull(target.message(MessageType.MERGE_START));
        assertEquals(1, coordinator.contactStats().directPlans());
    }

    @Test
    void halfOpenOwnerCannotReceiveAnotherPlayerOrLoseOwnership() {
        assertTrue(registry.release(key, source.id));
        target.responsive = false;
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, new PlayerTable(), new PermissionRelay(null, groups));
        roles.assignRole(source, ControlMessage.of(MessageType.ROLE_REQUEST), source.id, blocker);
        assertEquals("primary_unresponsive", source.message(MessageType.ERROR).get("code").getAsString());
        assertFalse(source.messages.containsKey(MessageType.ROLE_ASSIGN));
        assertEquals(target.id, registry.ownerOf(blocker));
    }

    @Test
    void frozenOwnerStillProtectsLandingAndItsFourNeighborsUntilRelease() {
        registry.releaseAll(source.id);
        groups.removeClient(source.id);
        var roster = new PlayerTable();
        roster.declare(source.id, "Source");
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, roster, new PermissionRelay(null, groups));
        var request = ControlMessage.of(MessageType.ROLE_REQUEST);
        registry.freezeForDisconnect(target.id);
        HelloHandler.unregister(target.id, target);
        // 断主后清理还在排空存档。此时新来者不能被发给旧主，也不能启动会卡在落点的新主。
        var landings = new ArrayList<>(blocker.neighbors4());
        landings.add(blocker);
        for (var landing : landings) {
            source.messages.clear();
            roles.assignRole(source, request, source.id, landing);
            assertNull(groups.groupOf(source.id), "仍有冻结占用时提前建组 " + landing);
            assertEquals("primary_starting", source.message(MessageType.ERROR).get("code").getAsString());
            assertFalse(source.messages.containsKey(MessageType.ROLE_ASSIGN));
            assertEquals(target.id, registry.ownerOf(blocker));
        }
        // 旧主清理完成后的下一次重试即可按实际归属进入，等待不能变成永久占位。
        registry.releaseAllDurably(target.id, Set.of(target.id), groups);
        roles.assignRole(source, request, source.id, blocker);
        assertEquals("primary", source.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
        assertEquals(source.id, groups.groupOf(source.id));
    }

    @Test
    void disconnectedOwnerIsNotVacantBeforeCleanupEvenForStrongerNewcomer() {
        registry.releaseAll(source.id);
        groups.removeClient(source.id);
        election.report(source.id, new ComputeScore("fast", 3000, 0, "unknown", 2L << 30, 4L << 30));
        election.report(target.id, new ComputeScore("slow", 1000, 0, "unknown", 2L << 30, 4L << 30));
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, new PlayerTable(), new PermissionRelay(null, groups));
        // ONLINE 摘除与清理冻结之间也有短暂窗口。不能因为查不到连接就跳过实际占用。
        HelloHandler.unregister(target.id, target);
        roles.assignRole(source, ControlMessage.of(MessageType.ROLE_REQUEST), source.id, blocker);
        assertNull(groups.groupOf(source.id));
        assertEquals("primary_unresponsive", source.message(MessageType.ERROR).get("code").getAsString());
        assertEquals(target.id, registry.ownerOf(blocker));
    }

    @Test
    void departingButConnectedOwnerDelaysAdmissionUntilHandoffIsCancelled() {
        registry.releaseAll(source.id);
        groups.removeClient(source.id);
        var exiting = new HashSet<>(Set.of(target.id));
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, new PlayerTable(), new PermissionRelay(null, groups), exiting::contains);
        var request = ControlMessage.of(MessageType.ROLE_REQUEST);
        roles.assignRole(source, request, source.id, blocker);
        assertNull(groups.groupOf(source.id));
        assertEquals("primary_starting", source.message(MessageType.ERROR).get("code").getAsString());
        exiting.clear();
        roles.assignRole(source, request, source.id, blocker);
        assertEquals("secondary", source.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
        assertEquals(target.id, groups.groupOf(source.id));
    }

    private JsonObject assignNewcomer(ChunkKey entry) {
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, new PlayerTable(), new PermissionRelay(null, groups));
        roles.assignRole(source, ControlMessage.of(MessageType.ROLE_REQUEST), source.id, entry);
        return source.message(MessageType.ROLE_ASSIGN);
    }

    @Test
    void strongerNeighbourRequestsOwnPositionInsteadOfOccupiedBuffer() {
        assertTrue(registry.release(key, source.id));
        election.report(source.id, new ComputeScore("strong", 3000, 0, "unknown", 2L << 30, 4L << 30));
        election.report(target.id, new ComputeScore("weak", 1000, 0, "unknown", 2L << 30, 4L << 30));
        JsonObject assignment = assignNewcomer(requested);
        assertEquals(requested.asString(), assignment.get("joinContact").getAsString());
        assertNull(registry.ownerOf(requested));
        assertEquals(target.id, registry.ownerOf(blocker));
    }

    @Test
    void repeatedRoleRequestMustNotDissolvePrimaryAndItsFollowers() {
        var directory = new PlayerTable();
        directory.declare(source.id, "Source");
        directory.updateGroupRole(source.id, source.id, "primary");
        var follower = UUID.randomUUID();
        assertTrue(groups.addSecondary(source.id, follower));
        var grant = groups.primaryAuthority(source.id);
        var roles = new RoleAssignHandler(null, new GlobalConfig(), registry, groups, election,
                null, null, directory, new PermissionRelay(null, groups));
        // 首帧应答可能在到达前超时。重复角色申请不能重建同名组，也不能让滞后的存档把旧主分去其他组。
        for (ChunkKey entry : List.of(key, blocker)) {
            roles.assignRole(source, ControlMessage.of(MessageType.ROLE_REQUEST), source.id, entry);
            assertEquals("primary", source.message(MessageType.ROLE_ASSIGN).get("role").getAsString());
            assertEquals(source.id, groups.groupOf(follower));
            assertTrue(grant.getAsBoolean());
            assertEquals(source.id, registry.ownerOf(key));
        }
    }

    @Test
    void independentPrimaryAndMemoryLimitedSecondaryDoNotPreclaim() {
        assertTrue(registry.release(key, source.id));
        election.report(source.id, new ComputeScore("strong", 3000, 0, "unknown", 1L << 27, 4L << 30));
        election.report(target.id, new ComputeScore("weak", 1000, 0, "unknown", 2L << 30, 4L << 30));
        JsonObject independent = assignNewcomer(key);
        assertEquals("primary", independent.get("role").getAsString());
        assertFalse(independent.has("joinContact"));
        JsonObject secondary = assignNewcomer(blocker);
        assertEquals("secondary", secondary.get("role").getAsString());
        assertFalse(secondary.has("joinContact"));
        assertEquals(target.id, registry.ownerOf(blocker));
    }

    private void sendLinks(Peer peer, SimulationLinks links) {
        var json = links.encode();
        json.addProperty(Protocol.RID_FIELD, 77);
        handlers.get(MessageType.SIMULATION_LINKS).handle(peer, ControlMessage.of(MessageType.SIMULATION_LINKS, json));
    }

    @Test
    void linkReportsRequireNegotiationAndRecheckAndNeverActAsAClaim() throws Exception {
        RegistryHandlers.register(handlers::put, registry, new PlayerTable(), null, null, groups);
        assertEquals(1, source.message(MessageType.HELLO_ACK).get("simulationLinks").getAsInt());
        assertFalse(target.message(MessageType.HELLO_ACK).has("simulationLinks"));
        sendLinks(target, new SimulationLinks(List.of(new SimulationLinks.Edge(blocker, key)), false));
        assertEquals("links_unavailable", target.message(MessageType.ERROR).get("code").getAsString());

        var remote = new ChunkKey("test:factory", 640, 300);
        assertTrue(registry.tryClaim(remote, target.id).granted());
        var edge = new SimulationLinks.Edge(key, remote);
        sendLinks(source, new SimulationLinks(List.of(edge), false));
        var row = source.message(MessageType.SIMULATION_LINKS).getAsJsonArray("contacts").get(0).getAsJsonObject();
        assertEquals(target.id.toString(), row.get("targetGroupId").getAsString());
        assertEquals(edge.contact(), MergeContact.fromRequest(row));
        requestMerge(row); // 请求者没有主动要求复核，中心也必须复核。
        plan = source.message(MessageType.MERGE_PLAN);
        progress(source, "transport_ready");
        progress(target, "transport_ready");
        assertEquals("check_contact", source.message(MessageType.MERGE_PROGRESS).get("phase").getAsString());
        assertFalse(source.messages.containsKey(MessageType.MERGE_START));
        assertEquals(1, coordinator.contactStats().dependencyPlans());
        assertFalse(registry.uploadAuthority(source.id).test(remote));
        assertTrue(registry.release(remote, target.id));
        assertTrue(registry.tryClaim(remote, target.id).granted());
        var body = new JsonObject();
        body.add("mergeId", plan.get("mergeId"));
        body.addProperty("phase", "contact_checked");
        body.addProperty("success", true);
        var contacts = new com.google.gson.JsonArray();
        contacts.add(row);
        body.add("contacts", contacts);
        handlers.get(MessageType.MERGE_PROGRESS).handle(source, ControlMessage.of(MessageType.MERGE_PROGRESS, body));
        assertTrue(source.message(MessageType.MERGE_ABORT).get("contactEnded").getAsBoolean());
        assertEquals(0, coordinator.contactStats().presyncStarts());
    }

    private MergeContact networkChallenge() {
        RegistryHandlers.register(handlers::put, registry, new PlayerTable(), null, null, groups);
        assertEquals(1, source.message(MessageType.HELLO_ACK).get("simulationNetworks").getAsInt());
        assertFalse(target.message(MessageType.HELLO_ACK).has("simulationNetworks"));
        String channel = "c".repeat(64);
        var remote = new SimulationLinks(List.of(), false, List.of(new SimulationLinks.Endpoint(blocker, channel)));
        ConnectionIdentity.declare(target.id, "Target", 1, false, UUID.randomUUID(), true, false);
        sendLinks(target, remote);
        assertEquals("links_unavailable", target.message(MessageType.ERROR).get("code").getAsString());
        ConnectionIdentity.declare(target.id, "Target", 1, false, UUID.randomUUID(), true, true);
        sendLinks(target, remote);
        sendLinks(source, new SimulationLinks(List.of(), false, List.of(new SimulationLinks.Endpoint(key, channel))));
        var row = source.message(MessageType.SIMULATION_LINKS).getAsJsonArray("contacts").get(0).getAsJsonObject();
        var expected = new MergeContact(blocker, blocker, key, channel);
        assertEquals(expected, MergeContact.fromRequest(row));
        requestMerge(row);
        plan = source.message(MessageType.MERGE_PLAN);
        progress(source, "transport_ready");
        progress(target, "transport_ready");
        assertEquals(expected.toJson(), source.message(MessageType.MERGE_PROGRESS).get("networkCheck"));
        assertEquals(expected.reverseNetwork().toJson(), target.message(MessageType.MERGE_PROGRESS).get("networkCheck"));
        return expected;
    }

    private void confirmNetwork(Peer peer, MergeContact contact) {
        var reply = new JsonObject();
        reply.add("mergeId", plan.get("mergeId"));
        reply.addProperty("phase", "contact_checked");
        reply.addProperty("success", true);
        var rows = new com.google.gson.JsonArray();
        rows.add(contact.toJson());
        reply.add("contacts", rows);
        handlers.get(MessageType.MERGE_PROGRESS).handle(peer, ControlMessage.of(MessageType.MERGE_PROGRESS, reply));
    }

    @Test void networkNeedsTwoIndependentAnswersBeforePresyncAndCommit() throws Exception {
        var check = networkChallenge();
        confirmNetwork(target, check.reverseNetwork());
        sendLinks(source, new SimulationLinks(List.of(), false, List.of(new SimulationLinks.Endpoint(key, check.network()))));
        confirmNetwork(target, check);
        assertFalse(source.messages.containsKey(MessageType.MERGE_START));
        assertFalse(registry.uploadAuthority(source.id).test(blocker));
        confirmNetwork(source, check);
        assertNotNull(source.message(MessageType.MERGE_START));
        assertNotNull(target.message(MessageType.MERGE_START));
        fragment("player", source.id.toString(), new byte[]{1, 2, 3});
        progress(target, "caught_up");
        stageChunk();
        progress(source, "switched");
        assertEquals(target.id, registry.ownerOf(key));
        assertEquals(target.id, registry.ownerOf(blocker));
    }

    @Test void networkWithdrawalBetweenAnswersStopsPresync() {
        var check = networkChallenge();
        confirmNetwork(source, check);
        sendLinks(source, SimulationLinks.EMPTY);
        confirmNetwork(target, check.reverseNetwork());
        assertTrue(source.message(MessageType.MERGE_ABORT).get("contactEnded").getAsBoolean());
        assertEquals(0, coordinator.contactStats().presyncStarts());
    }

    @Test void recreatingTheSameEndpointCannotResurrectAnEarlierPlan() {
        var check = networkChallenge();
        confirmNetwork(source, check);
        sendLinks(source, SimulationLinks.EMPTY);
        sendLinks(source, new SimulationLinks(List.of(), false, List.of(new SimulationLinks.Endpoint(key, check.network()))));
        confirmNetwork(target, check.reverseNetwork());
        assertTrue(source.message(MessageType.MERGE_ABORT).get("contactEnded").getAsBoolean());
        assertEquals(0, coordinator.contactStats().presyncStarts());
    }

    @Test void aSingleNetworkAnswerOrAReplayFromTheOtherSideCannotStartPresync() {
        var check = networkChallenge();
        confirmNetwork(source, check);
        confirmNetwork(target, check);
        assertTrue(source.message(MessageType.MERGE_ABORT).get("contactEnded").getAsBoolean());
        assertEquals(0, coordinator.contactStats().presyncStarts());
    }

    @Test
    void probeAloneCannotPlanEvenForAnOlderV11Peer() {
        assertFalse(registry.probe(requested, source.id).granted());
        JsonObject legacy = new JsonObject();
        legacy.addProperty("blockingChunk", requested.asString());
        requestMerge(legacy);
        assertEquals("contact_ended", source.message(MessageType.ERROR).get("code").getAsString());
        assertFalse(source.messages.containsKey(MessageType.MERGE_PLAN));
        assertFalse(coordinator.isTransitioning(source.id));
        assertEquals(1, coordinator.contactStats().staleRequests());

        // 旧版仅发送申请格，中心按真实拒绝还原四邻阻塞格，不要求旧客户端支持反向复查。
        assertFalse(registry.tryClaim(requested, source.id).granted());
        requestMerge(legacy);
        plan = source.message(MessageType.MERGE_PLAN);
        progress(source, "transport_ready");
        progress(target, "transport_ready");
        assertNotNull(source.message(MessageType.MERGE_START));
        assertEquals(1, coordinator.contactStats().neighborPlans());
    }

    @Test
    void canceledDemandAbortsBeforeFreezeAndNewDemandHasNoCooldown() {
        prepareContact();
        String firstId = plan.get("mergeId").getAsString();
        confirm(target, Map.of()); // 只有申请组有资格回答复查。
        assertFalse(source.messages.containsKey(MessageType.MERGE_ABORT));
        confirm(source, Map.of());
        assertTrue(target.message(MessageType.MERGE_ABORT).get("contactEnded").getAsBoolean());
        assertEquals(MergeDecision.State.ABORTED, registry.mergeDecision(UUID.fromString(firstId)).state());
        assertFalse(source.messages.containsKey(MessageType.MERGE_START));
        assertFalse(coordinator.isTransitioning(source.id));
        assertEquals(1, coordinator.contactStats().endedBeforeStart());
        assertEquals(0, coordinator.contactStats().presyncStarts());
        prepareContact();
        assertNotEquals(firstId, plan.get("mergeId").getAsString());
        confirm(source, Map.of(requested, blocker));
        assertEquals(1, coordinator.contactStats().presyncStarts());
    }

    @Test
    void releaseAndReacquisitionInvalidateContactBeforeStart() {
        prepareContact();
        assertTrue(registry.release(blocker, target.id));
        assertTrue(registry.tryClaim(blocker, target.id).granted());
        confirm(source, Map.of(requested, blocker));
        assertTrue(source.message(MessageType.MERGE_ABORT).get("contactEnded").getAsBoolean());
        assertFalse(source.messages.containsKey(MessageType.MERGE_START));
    }

    @Test
    void anotherRealConflictCanKeepThePlanAliveAndLateWithdrawalCannotCancelIt() {
        prepareContact();
        ChunkKey other = new ChunkKey("minecraft:overworld", 23, -54);
        assertTrue(registry.tryClaim(other, target.id).granted());
        assertTrue(registry.tryClaim(other, source.id).mergeable());
        assertTrue(registry.release(blocker, target.id));
        confirm(source, Map.of(other, other, requested, blocker));
        assertNotNull(source.message(MessageType.MERGE_START));
        confirm(source, Map.of());
        assertFalse(source.messages.containsKey(MessageType.MERGE_ABORT));
        assertEquals(1, coordinator.contactStats().presyncStarts());
    }

    @Test
    void actualTransportFailureStillBacksOffForThisPair() {
        prepareContact();
        progress(source, "failed");
        assertFalse(target.message(MessageType.MERGE_ABORT).has("contactEnded"));
        requestMerge(new MergeContact(requested, blocker).toJson());
        assertEquals("cooldown", source.message(MessageType.ERROR).get("code").getAsString());
        assertEquals(0, coordinator.contactStats().endedBeforeStart());
    }

    @Test
    void commitMovesOnlyRemainingClaimsAndRejectsDelayedOldPrimaryRequests() throws Exception {
        startTransfer();
        stageChunk();
        var oldAuthority = groups.primaryAuthority(source.id);
        var continuingAuthority = groups.primaryAuthority(target.id);
        ChunkKey released = new ChunkKey("minecraft:overworld", 8, 7);
        ChunkKey unread = new ChunkKey("minecraft:overworld", 18, 17);
        assertTrue(registry.tryClaim(unread, source.id).granted());
        assertTrue(registry.tryClaim(released, source.id).granted());
        assertTrue(registry.release(released, source.id));
        progress(source, "switched");
        assertEquals(target.id, groups.groupOf(source.id));
        assertEquals(target.id, registry.ownerOf(key));
        assertEquals(target.id, new RegistryMutationJournal(wal).replay(Map.of()).get(key));
        var inherited = target.message(MessageType.MERGE_COMMIT).getAsJsonArray("inheritedChunks");
        assertEquals(1, inherited.size());
        assertEquals(key.asString(), inherited.get(0).getAsString());
        var claims = target.message(MessageType.MERGE_COMMIT).getAsJsonArray("inheritedClaims");
        assertEquals(1, claims.size());
        assertEquals(unread.asString(), claims.get(0).getAsString());
        assertEquals(target.id, registry.ownerOf(unread));
        assertEquals(1, saved.size());
        assertEquals(Set.of(key), saved.get(0).writtenChunks());
        assertEquals(digest, target.message(MessageType.MERGE_COMMIT).get("tailDigest").getAsString());
        handlers.get(MessageType.MERGE_STATUS).handle(target, ControlMessage.of(MessageType.MERGE_STATUS, plan));
        JsonObject status = target.message(MessageType.MERGE_STATUS);
        assertEquals("committed", status.get("decision").getAsString());
        assertFalse(status.get("canPublish").getAsBoolean());
        assertFalse(source.message(MessageType.MERGE_COMMIT).has("inheritedChunks"));
        assertFalse(source.message(MessageType.MERGE_COMMIT).has("inheritedClaims"));
        assertTrue(continuingAuthority.getAsBoolean());
        assertFalse(registry.tryClaim(released, source.id, oldAuthority).granted());
        groups.createGroup(source.id);
        assertFalse(registry.tryClaim(released, source.id, oldAuthority).granted());
        assertTrue(registry.tryClaim(released, source.id, groups.primaryAuthority(source.id)).granted());
    }

    @Test
    void targetReconnectingAfterCaughtUpCannotUseTheOldProcessAck() throws Exception {
        startTransfer();
        HelloHandler.unregister(target.id, target);
        Peer replacement = new Peer(target.id);
        HelloHandler hello = new HelloHandler(new GlobalConfig(), new ComputeTable(),
                new EnvironmentSnapshotManager(temporary.resolve("source"),
                        temporary.resolve("repository"), List.of(), 10), "world", new PlayerTable(), null);
        JsonObject request = new JsonObject();
        request.addProperty("version", Protocol.VERSION);
        request.addProperty("clientId", target.id.toString());
        request.addProperty("playerName", "Target");
        request.addProperty("mode", "client");
        hello.handle(replacement, ControlMessage.of(MessageType.HELLO, request));
        progress(source, "switched");
        assertNotNull(source.message(MessageType.MERGE_ABORT));
        assertFalse(replacement.messages.containsKey(MessageType.MERGE_COMMIT));
        assertEquals(source.id, groups.groupOf(source.id));
        assertEquals(source.id, registry.ownerOf(key));
    }

    @Test
    void staleCheckpointCannotCrossReleaseAndReacquisitionByTheSameOwner() throws Exception {
        startTransfer();
        stageChunk();
        assertTrue(registry.release(key, source.id));
        assertTrue(registry.tryClaim(key, source.id).granted());
        assertAborted();
        assertTrue(saved.isEmpty());
    }

    @Test
    void incompleteCheckpointOrDifferentTailCannotMoveClaims() throws Exception {
        startTransfer();
        checkpointChunks = 1;
        assertAborted();
        assertTrue(saved.isEmpty());
    }

    @Test
    void mismatchedTailCannotMoveClaims() throws Exception {
        startTransfer();
        digest = "b".repeat(64);
        assertAborted();
        assertTrue(saved.isEmpty());
    }

    @Test
    void failedWorldCheckpointRetainsTheSource() throws Exception {
        startTransfer();
        failSave = true;
        assertAborted();
        assertTrue(saved.isEmpty());
    }

    @Test
    void emptySourceIsAValidMerge() throws Exception {
        startTransfer();
        assertTrue(registry.release(key, source.id));
        progress(source, "switched");
        assertEquals(target.id, groups.groupOf(source.id));
        assertEquals(0, target.message(MessageType.MERGE_COMMIT).getAsJsonArray("inheritedChunks").size());
    }

    @Test
    void sourceFreezeBeforeFinalAckAbortsWithoutPublishing() throws Exception {
        startTransfer();
        registry.freezeForExit(source.id);
        assertAborted();
    }

    @Test
    void targetExitReservationBeforeFinalAckAbortsWithoutPublishing() throws Exception {
        startTransfer();
        coordinator.setExitHandoffGate(target.id::equals);
        assertAborted();
    }

    @Test
    void changedSourceRosterAbortsWithoutMovingClaims() throws Exception {
        startTransfer();
        assertTrue(groups.addSecondary(source.id, UUID.randomUUID()));
        assertAborted();
    }

    @Test
    void failedWalAbortsBothPeersWithoutMovingClaims() throws Exception {
        startTransfer();
        Files.move(wal, temporary.resolve("original.jsonl"));
        Files.createDirectory(wal);
        assertAborted();
    }

    private void assertAborted() {
        progress(source, "switched");
        progress(source, "switched");
        assertEquals(source.id, registry.ownerOf(key));
        for (Peer peer : List.of(source, target)) {
            assertEquals(peer.id, groups.groupOf(peer.id));
            assertNotNull(peer.message(MessageType.MERGE_ABORT));
            assertFalse(peer.messages.containsKey(MessageType.MERGE_COMMIT));
        }
    }

    private void progress(Peer peer, String phase) {
        JsonObject json = new JsonObject();
        json.add("mergeId", plan.get("mergeId"));
        json.addProperty("phase", phase);
        json.addProperty("success", true);
        json.addProperty("tailDigest", digest);
        json.addProperty("checkpointChunks", checkpointChunks);
        handlers.get(MessageType.MERGE_PROGRESS).handle(peer, ControlMessage.of(MessageType.MERGE_PROGRESS, json));
    }

    private static final class Peer implements ControlConnection {
        boolean responsive = true;
        @Override public boolean isResponsive() { return responsive; }
        private final UUID id;
        Peer() { this(UUID.randomUUID()); }
        Peer(UUID id) { this.id = id; }
        private final Map<MessageType, JsonObject> messages = new EnumMap<>(MessageType.class);
        private JsonObject message(MessageType type) {
            assertTrue(messages.containsKey(type), () -> "未收到 " + type + "，实际收到 " + messages);
            return messages.get(type);
        }
        CompletableFuture<Boolean> accepted;
        public void send(ControlMessage message) {
            messages.put(message.type(), message.json());
            if (message.type() == MessageType.MERGE_CHECKPOINT) {
                accepted.complete(message.json().get("accepted").getAsBoolean());
            }
        }
        public CompletableFuture<ControlMessage> request(ControlMessage message) { throw new UnsupportedOperationException(); }
        public SocketAddress remoteAddress() { return null; }
        public UUID peerId() { return id; }
        public void setPeerId(UUID value) { assertEquals(id, value); }
        public boolean isOpen() { return true; }
        public void close() { }
    }
}
