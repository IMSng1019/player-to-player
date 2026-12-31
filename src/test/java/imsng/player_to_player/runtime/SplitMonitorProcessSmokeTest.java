package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.core.ClientRole;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.core.NodeMode;
import imsng.player_to_player.env.EnvironmentScanner;
import imsng.player_to_player.metadata.MetadataSnapshot;
import imsng.player_to_player.metadata.MetadataLineage;
import imsng.player_to_player.metadata.MetadataWire;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.util.JsonUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import javax.tools.ToolProvider;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 Fabric 计算子进程内的距离分离探针。测试玩家不连接图形端，只读写隔离测试存档；
 * 基础用例验证生产 tick 钩子发起准备，完整用例让玩家真实加载区块、传送、离组，
 * 等待最终玩家写回及旧 holder 卸载后提交。中心侧仅提供明确的协议应答，
 * 此测试不等价于公网重连、中心选主或新计算端启动。
 */
@EnabledIfSystemProperty(named = "p2p.worker.smoke", matches = "true")
@EnabledIfSystemProperty(named = "p2p.worker.developmentSpec", matches = ".+")
class SplitMonitorProcessSmokeTest {
    private enum Scene {
        NORMAL, SINGLE_GROUP, MACHINE_LINK, MACHINE_NETWORK, MACHINE_SOURCES, END_ISLAND, RESPAWN,
        REDSTONE, REDSTONE_RECEIVE, REDSTONE_LIVE, TURN, SECTION_ENCODING,
        MATERIAL_CONTROL, MATERIAL_SOURCE, MATERIAL_TARGET, MATERIAL_COLD, END_HOT, END_COLD, END_REOPEN;

        boolean standalone() {
            return this == REDSTONE || this == REDSTONE_RECEIVE || this == REDSTONE_LIVE || this == TURN
                    || this == SECTION_ENCODING || machine() || endMachine();
        }

        boolean observesMachines() {
            return this == MACHINE_LINK || this == MACHINE_NETWORK || this == MACHINE_SOURCES;
        }

        boolean endMachine() {
            return this == END_HOT || this == END_COLD || this == END_REOPEN;
        }

        boolean machine() {
            return this == MATERIAL_CONTROL || this == MATERIAL_SOURCE || this == MATERIAL_TARGET || this == MATERIAL_COLD;
        }
    }

    private record Scenario(int viewDistance, int simulationDistance, int initialX, int initialZ,
                            int destinationX, int destinationZ, boolean moveHost, int observationSeconds,
                            boolean holdBoundaryClaim, Scene scene) {
        Scenario(int viewDistance, int simulationDistance, int initialX, int initialZ,
                 int destinationX, int destinationZ, boolean moveHost, int observationSeconds,
                 boolean holdBoundaryClaim) {
            this(viewDistance, simulationDistance, initialX, initialZ, destinationX, destinationZ,
                    moveHost, observationSeconds, holdBoundaryClaim, Scene.NORMAL);
        }
    }

    @Test
    void endIslandDepartsWithVanillaDragonTicketAfterHostReturnsToOverworld() throws Exception {
        // 末地玩家还在原版龙战范围内，主端已回主世界。只允许完整移交末地主岛，
        // 且必须先提交龙战状态、归还原组全部末地占用，主世界玩家始终在线。
        runProbe(true, true, new Scenario(2, 2, 0, 0, 6, 0, false, 45, false, Scene.END_ISLAND));
    }

    @Test
    void distantMembersReachSplitPreparationInARealWorker() throws Exception {
        runProbe(false, false);
    }

    @Test
    void singleGroupKeepsDistantPlayersTogetherInARealWorker() throws Exception {
        runProbe(false, false, new Scenario(2, 2, 0, 0, 400, 0, false, 45, false, Scene.SINGLE_GROUP));
    }

    @Test
    void sectionEncodingMatchesVanillaAcrossWorldsAndDifferentTicks() throws Exception {
        runProbe(true, false, new Scenario(2, 2, 0, 0, 0, 0, false, 90, false, Scene.SECTION_ENCODING));
    }

    @Test
    void scheduledBlocksFluidsAndRidingDevicesKeepTheirRemoteColumnsTogether() throws Exception {
        runProbe(true, false, new Scenario(2, 2, 0, 0, 400, 0, false, 100, false, Scene.MACHINE_SOURCES));
    }

    @Test
    void namedNetworkRetuningAllowsSplitOfSleepingDevicesWithoutAnAdapter() throws Exception {
        runProbe(true, false, new Scenario(2, 2, 0, 0, 400, 0, false, 100, false, Scene.MACHINE_NETWORK));
    }

    @Test
    void activeMachineKeepsDistantPlayersTogetherAndRemovalAllowsSplit() throws Exception {
        runProbe(true, false, new Scenario(2, 2, 0, 0, 400, 0, false, 100, false, Scene.MACHINE_LINK));
    }

    @Test
    void endVoidFallCannotSplitAndRespawnWaitsForFullOverworld() throws Exception {
        runProbe(false, false, new Scenario(2, 2, 32, 34, 6, 0, false, 75, false, Scene.RESPAWN));
    }

    @Test
    void teleportingMemberCommitsAfterFinalPlayerUploadAndRealChunkUnload() throws Exception {
        var saved = new java.util.concurrent.ConcurrentHashMap<ChunkKey, byte[]>();
        runProbe(true, true, new Scenario(2, 2, 0, 0, 400, 0, false, 120, false), saved);
        assertTrue(saved.containsKey(new ChunkKey("minecraft:overworld", 400, 0)));
        // 复用刚离组时原版卸载提交的同种子地形。两人相隔 24 格，宽世代矩形相交，
        // 但 400 一侧是已生成区域。424 一侧仍有冷生成，必须保留其完整世代需求。
        runProbe(true, true, new Scenario(2, 2, 424, 0, 400, 0, false, 120, false), saved);
    }

    @Test
    void nearbySeparatedRenderAreasCommitWithTheObservedViewDistance() throws Exception {
        // 26.11.9现场：两人先在(32,34)，主端传送至原点附近，副端留在原位置；
        // 两方渲染范围已经分开，但旧规划器会把半径24的生成依赖矩形当作玩家需求。
        runProbe(true, true, new Scenario(10, 10, 32, 34, 0, -1, true, 35, true));
    }

    @Test
    void fallingSandAndFastItemsWaitForEndPermissionWithoutMissingThePortal() throws Exception {
        for (var scene : java.util.List.of(Scene.END_HOT, Scene.END_COLD, Scene.END_REOPEN))
            runProbe(true, false, new Scenario(2, 2, 0, 0, 0, 0, false, 80, false, scene));
    }

    @Test
    void machineEntitiesKeepTickOrderAndCrossNetherPortalOnTheSameTick() throws Exception {
        var stored = new java.util.concurrent.ConcurrentHashMap<ChunkKey, byte[]>();
        for (var scene : java.util.List.of(Scene.MATERIAL_CONTROL, Scene.MATERIAL_SOURCE, Scene.MATERIAL_TARGET, Scene.MATERIAL_COLD))
            runProbe(true, false, new Scenario(2, 2, 0, 0, 0, 0, false, 100, false, scene),
                    scene == Scene.MATERIAL_SOURCE ? stored : new java.util.concurrent.ConcurrentHashMap<>(stored));
    }

    @Test
    void transferWaitsForNeighborChainAndEveryDimensionInTheTick() throws Exception {
        runProbe(true, false, new Scenario(2, 2, 0, 0, 0, 0, false, 90, false, Scene.TURN));
    }

    @Test
    void movingMachinesMatchUninterruptedTicksAndOrdinaryReloadUsesVanillaOrder() throws Exception {
        var stored = new java.util.concurrent.ConcurrentHashMap<ChunkKey, byte[]>();
        for (var scene : java.util.List.of(Scene.REDSTONE, Scene.REDSTONE_RECEIVE, Scene.REDSTONE_LIVE))
            runProbe(true, false, new Scenario(2, 2, 0, 0, 0, 0, false, 100, false, scene),
                    scene == Scene.REDSTONE ? stored : new java.util.concurrent.ConcurrentHashMap<>(stored));
    }

    private void runProbe(boolean realChunks, boolean completeSplit) throws Exception {
        runProbe(realChunks, completeSplit, new Scenario(2, 2, 0, 0, 400, 0, false, realChunks ? 120 : 35, false));
    }

    private void runProbe(boolean realChunks, boolean completeSplit, Scenario scenario) throws Exception {
        runProbe(realChunks, completeSplit, scenario, new java.util.concurrent.ConcurrentHashMap<>());
    }

    private void runProbe(boolean realChunks, boolean completeSplit, Scenario scenario,
                          Map<ChunkKey, byte[]> chunkData) throws Exception {
        boolean warmDeparture = !chunkData.isEmpty();
        Path root = Path.of("build", "split-probe", Long.toString(System.currentTimeMillis())).toAbsolutePath();
        Path environment = root.resolve("environment");
        Files.createDirectories(environment.resolve("mods"));
        createProbe(root, environment.resolve("mods/split-probe.jar"), realChunks, scenario);
        NodeContext context = NodeContext.get();
        P2PPaths paths = new P2PPaths(root.resolve("game"));
        paths.ensureBaseDirs();
        context.setPaths(paths);
        context.setConfig(GlobalConfig.loadOrCreate(paths.globalConfig(), NodeMode.CLIENT));
        context.setMode(NodeMode.CLIENT);
        context.setClientRole(ClientRole.PRIMARY);
        context.setClientId(UUID.randomUUID());
        context.setGroupId(context.clientId());
        context.setPlayerName("SplitHost");
        // 沿用既有真实 worker 冒烟的三维度原版元数据，避免探针另造不同世界配置。
        MetadataSnapshot metadata = WorkerProcessSmokeTest.metadataFixture();
        MetadataLineage lineage = MetadataLineage.require(metadata.data());
        UUID sourceGroup = context.groupId();
        var playerData = new java.util.concurrent.ConcurrentHashMap<String, byte[]>();
        var registry = new ChunkRegistry(null, null);
        // 仅轻量探针给远处一格注入损坏的附属列，模拟中心修复前后的两次独立加载。
        ChunkKey invalid = new ChunkKey("minecraft:overworld", 80, 80);
        var corruptReleases = new java.util.concurrent.atomic.AtomicInteger();
        if (!realChunks) {
            var bad = new net.minecraft.nbt.CompoundTag();
            bad.putInt("DataVersion", 3700);
            bad.putInt("xPos", invalid.x());
            bad.putInt("zPos", invalid.z());
            bad.putString("Status", "minecraft:empty");
            bad.put(imsng.player_to_player.group.ChunkState.KEY, new net.minecraft.nbt.CompoundTag());
            var bytes = new java.io.ByteArrayOutputStream();
            net.minecraft.nbt.NbtIo.writeCompressed(bad, bytes);
            chunkData.put(invalid, bytes.toByteArray());
        }
        var machineTargets = java.util.concurrent.ConcurrentHashMap.<ChunkKey>newKeySet();
        var linked = new CompletableFuture<Long>();
        var cleared = new CompletableFuture<Long>();
        var collisions = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var sourceReady = new CompletableFuture<JsonObject>();
        var reloadSource = new java.util.concurrent.atomic.AtomicBoolean();
        var checkingFollower = new java.util.concurrent.atomic.AtomicBoolean();
        var rejectedUploads = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var boundaryClaimHeld = new java.util.concurrent.atomic.AtomicBoolean();
        var heldClaim = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<ControlMessage>>();
        var heldReply = new java.util.concurrent.atomic.AtomicReference<ControlMessage>();
        var entityEdgeHeld = new java.util.concurrent.atomic.AtomicBoolean();
        var prematurePreparation = new java.util.concurrent.atomic.AtomicInteger();
        var prepareAt = new java.util.concurrent.atomic.AtomicLong();
        // 按实际控制请求计数。恢复源组和重启离组进程分别统计，防止截取脚下区块
        // 刚就绪时的瞬间占用，把稍后仍会发生的外圈申请漏掉。
        var loadCounts = new int[4][3];
        var phaseIndex = new java.util.concurrent.atomic.AtomicInteger();
        CompletableFuture<JsonObject> prepared = new CompletableFuture<>();
        CompletableFuture<JsonObject> committed = new CompletableFuture<>();
        ControlConnection remote = new ControlConnection() {
            private MetadataSnapshot currentMetadata = metadata;

            public void send(ControlMessage message) { }
            public synchronized CompletableFuture<ControlMessage> request(ControlMessage message) {
                // 模拟中心和真实写入协调器一样，把所有权检查、最终写回、release放在同一
                // 线性化边界内。特别不能让释放后的迟到批次覆盖已确认的最终FULL快照。
                JsonObject response = new JsonObject();
                MessageType type;
                byte[] binary = null;
                switch (message.type()) {
                    case METADATA_SNAPSHOT_REQUEST, METADATA_CATCHUP -> {
                        lineage.putInto(response);
                        type = MessageType.METADATA_SNAPSHOT;
                        try { binary = MetadataWire.encode(MetadataWire.snapshotToTag(currentMetadata)); }
                        catch (Exception error) { return CompletableFuture.failedFuture(error); }
                    }
                    case METADATA_CHANGE -> {
                        // 模拟中心的版本校验与快照推进，源端必须能回读刚刚提交的龙战尾部。
                        try {
                            var patch = MetadataWire.patchFromTag(MetadataWire.decode(message.binary()));
                            currentMetadata = patch.applyTo(currentMetadata);
                            type = MessageType.METADATA_PATCH;
                            binary = message.binary();
                        } catch (Exception error) { return CompletableFuture.failedFuture(error); }
                    }
                    case METADATA_ACK, METADATA_EVENT -> {
                        lineage.putInto(response);
                        type = MessageType.METADATA_ACK; response.addProperty("accepted", true);
                    }
                    case CHUNK_CLAIM_REQUEST -> {
                        ChunkKey key = key(message);
                        loadCounts[phaseIndex.get()][0]++;
                        UUID group = UUID.fromString(message.json().get("groupId").getAsString());
                        var result = registry.tryClaim(key, group);
                        type = MessageType.CHUNK_CLAIM_RESPONSE;
                        response.addProperty("granted", result.granted());
                        response.addProperty("hasServerData", chunkData.containsKey(key));
                        if (scenario.scene() == Scene.MATERIAL_COLD && key.dimension().equals("minecraft:the_nether")
                                && key.x() == 0 && key.z() == 0 && boundaryClaimHeld.compareAndSet(false, true)) {
                            var answer = message.reply(type, response, null);
                            return CompletableFuture.supplyAsync(() -> answer, CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS));
                        }
                        if (scenario.scene().endMachine() && scenario.scene() != Scene.END_HOT && key.dimension().equals("minecraft:the_end")
                                && key.x() == 6 && key.z() == 0 && boundaryClaimHeld.compareAndSet(false, true)) {
                            var answer = message.reply(type, response, null);
                            return CompletableFuture.supplyAsync(() -> answer, CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS));
                        }
                        if (!result.granted()) {
                            response.addProperty("blockingGroup", result.blockingGroup().toString());
                            response.addProperty("blockingChunk", result.blockingChunk().asString());
                            if (checkingFollower.get()) collisions.add(key.asString() + " -> " + result.blockingChunk().asString());
                        }
                        if (scenario.holdBoundaryClaim() && !checkingFollower.get() && result.granted()
                                && key.x() == scenario.destinationX() + scenario.viewDistance() + 2
                                && key.z() == scenario.destinationZ() && boundaryClaimHeld.compareAndSet(false, true)) {
                            // 明确悬置普通FULL外边缘的一次申请超过十秒，不能靠随机慢生成碰运气。
                            // 无客户端同步登录依赖此边缘，服务器tick及距离计时仍可正常推进。
                            var delayed = new CompletableFuture<ControlMessage>();
                            ControlMessage answer = message.reply(type, response, null);
                            heldReply.set(answer); heldClaim.set(delayed);
                            CompletableFuture.delayedExecutor(14, TimeUnit.SECONDS).execute(() -> delayed.complete(answer));
                            return delayed;
                        }
                    }
                    case CHUNK_DATA_REQUEST -> {
                        type = MessageType.CHUNK_DATA;
                        binary = chunkData.get(key(message)); response.addProperty("exists", binary != null);
                        loadCounts[phaseIndex.get()][1]++;
                        if (binary != null) loadCounts[phaseIndex.get()][2] += binary.length;
                        if (scenario.scene() == Scene.MATERIAL_COLD && key(message).dimension().equals("minecraft:overworld")
                                && key(message).x() == 3 && key(message).z() == 0 && entityEdgeHeld.compareAndSet(false, true)) {
                            // 东侧矿车的实体演算还需要两层 FULL 邻列，西侧不能趁这个窗口提前吸走两份物品。
                            var answer = message.reply(type, response, binary);
                            return CompletableFuture.supplyAsync(() -> answer, CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS));
                        }
                        if (scenario.scene() == Scene.REDSTONE_LIVE && key(message).x() == -30 && key(message).z() == 0
                                && boundaryClaimHeld.compareAndSet(false, true)) {
                            // 右列提升到 BLOCK_TICKING 所需的东邻 FULL 晚到四秒，超过原版火把计数窗口。
                            // 两列均有票并且属于同一计算服，接管端不使用测试冻结。
                            ControlMessage answer = message.reply(type, response, binary);
                            return CompletableFuture.supplyAsync(() -> answer, CompletableFuture.delayedExecutor(4, TimeUnit.SECONDS));
                        }
                    }
                    case PLAYER_DATA_UPLOAD -> {
                        playerData.put(message.json().get("playerUuid").getAsString(), message.binary().clone());
                        type = MessageType.PLAYER_DATA; response.addProperty("written", true);
                    }
                    case CHUNK_DATA_UPLOAD -> {
                        boolean writable = context.clientId().equals(registry.ownerOf(key(message)));
                        if (writable) chunkData.put(key(message), message.binary().clone());
                        else rejectedUploads.add("single:" + key(message).asString());
                        type = message.type(); response.addProperty("written", writable);
                    }
                    case CHUNK_DATA_BATCH -> {
                        var batch = ChunkDeltaBatch.decode(message.binary());
                        boolean writable = batch.deltas().stream().allMatch(delta -> context.clientId().equals(registry.ownerOf(delta.key())));
                        if (writable) for (var delta : batch.deltas()) chunkData.put(delta.key(), delta.payload());
                        else rejectedUploads.add("batch:" + batch.deltas().stream()
                                .filter(delta -> !context.clientId().equals(registry.ownerOf(delta.key())))
                                .map(delta -> delta.key().asString()).limit(10).toList());
                        type = message.type(); response.addProperty("written", writable);
                    }
                    case CHUNK_RELEASE -> {
                        ChunkKey key = key(message);
                        UUID group = UUID.fromString(message.json().get("groupId").getAsString());
                        boolean writable = group.equals(registry.ownerOf(key));
                        if (writable && message.binary() != null && message.binary().length > 0) chunkData.put(key, message.binary().clone());
                        boolean released = writable && registry.release(key, group);
                        if (!realChunks && key.equals(invalid) && released && corruptReleases.get() == 0) {
                            if (message.binary() != null && message.binary().length > 0)
                                return CompletableFuture.failedFuture(new AssertionError("损坏数据被写回"));
                            chunkData.remove(invalid);
                            corruptReleases.incrementAndGet();
                        }
                        type = MessageType.CHUNK_RELEASE_ACK;
                        response.addProperty("released", released); response.addProperty("finalDataWritten", released);
                    }
                    case CHUNK_RELEASE_RECEIPT_CONFIRM -> {
                        type = MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM; response.addProperty("accepted", true);
                    }
                    case SIMULATION_LINKS -> {
                        var links = imsng.player_to_player.registry.SimulationLinks.decode(message.json());
                        var edge = new imsng.player_to_player.registry.SimulationLinks.Edge(
                                new ChunkKey("minecraft:overworld", 0, 0), new ChunkKey("minecraft:overworld", 400, 0));
                        if (scenario.scene() == Scene.MACHINE_SOURCES) {
                            var targets = links.edges().stream().filter(item -> item.source().equals(edge.source()))
                                    .map(imsng.player_to_player.registry.SimulationLinks.Edge::target).toList();
                            machineTargets.addAll(targets);
                            if (targets.containsAll(List.of(edge.target(),
                                    new ChunkKey("minecraft:overworld", 401, 0),
                                    new ChunkKey("minecraft:overworld", 400, 1),
                                    new ChunkKey("minecraft:overworld", 400, -1)))) linked.complete(System.nanoTime());
                            else if (linked.isDone() && links.edges().isEmpty()) cleared.complete(System.nanoTime());
                        } else if (scenario.scene() == Scene.MACHINE_NETWORK) {
                            // 区块相隔 400 列，休眠容器没有访问对方。只有声明的网络端点能将它们相连。
                            var ends = links.networks();
                            if (ends.size() == 2 && links.edges().isEmpty() && !links.saturated()) {
                                if (ends.get(0).network().equals(ends.get(1).network())) linked.complete(System.nanoTime());
                                else if (linked.isDone()) cleared.complete(System.nanoTime());
                            }
                        } else if (links.edges().contains(edge)) linked.complete(System.nanoTime());
                        else if (linked.isDone() && links.edges().isEmpty()) cleared.complete(System.nanoTime());
                        type = MessageType.SIMULATION_LINKS;
                        response.add("contacts", new com.google.gson.JsonArray());
                    }
                    case SPLIT_REQUEST -> {
                        String phase = JsonUtil.getString(message.json(), "phase", "");
                        if (phase.equals("prepare")) {
                            prepareAt.compareAndSet(0, System.currentTimeMillis());
                            try {
                                Path diagnostics = latestDiagnostics(WorkerProcess.currentDirectory());
                                if (diagnostics != null)
                                    Files.copy(diagnostics, root.resolve("before-prepare-runtime.json"),
                                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                writeStoredCoverage(root.resolve("before-prepare-store.json"), chunkData, scenario, rejectedUploads);
                            } catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
                            if (heldClaim.get() != null && !heldClaim.get().isDone()) {
                                prematurePreparation.incrementAndGet();
                                AssertionError failure = new AssertionError("普通FULL边缘尚未生成完成就发起整组卸载，恢复时会重新生成宽依赖圈");
                                prepared.completeExceptionally(failure);
                                return CompletableFuture.failedFuture(failure);
                            }
                            reloadSource.set(JsonUtil.getBoolean(message.json(), "reloadSource", false));
                            prepared.complete(message.json().deepCopy());
                        }
                        if (!completeSplit) {
                            type = MessageType.ERROR; response.addProperty("code", "probe_prepare_observed");
                        } else {
                            type = MessageType.SPLIT_ACK;
                            response.addProperty("granted", true);
                            response.addProperty("metadataWorldId", metadata.worldId());
                            response.addProperty("metadataTerm", metadata.term());
                            response.addProperty("metadataVersion", metadata.version());
                            response.addProperty("reloadSource", reloadSource.get());
                            response.addProperty("phase", phase.equals("commit") || phase.equals("source_ready") ? "committed" :
                                    phase.equals("cancel") ? "cancelled" : "prepared");
                            if (phase.equals("prepare")) {
                                try { publishSignal("split-probe-depart", message.json()); }
                                catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
                            } else if (phase.equals("commit")) {
                                committed.complete(message.json().deepCopy());
                            } else if (phase.equals("source_ready")) {
                                phaseIndex.set(1);
                                try { writeStoredCoverage(root.resolve("before-source-resume-store.json"), chunkData, scenario, rejectedUploads); }
                                catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
                                byte[] saved = playerData.get(sourceGroup.toString());
                                if (saved == null) return CompletableFuture.failedFuture(new AssertionError("源主最终玩家快照缺失"));
                                response.addProperty("sourceResumed", true);
                                JsonObject resume = new JsonObject();
                                resume.addProperty("playerData", java.util.Base64.getEncoder().encodeToString(saved));
                                try { publishSignal("split-probe-resume", resume); }
                                catch (Exception failure) { return CompletableFuture.failedFuture(failure); }
                                sourceReady.complete(message.json().deepCopy());
                            } else if (phase.equals("cancel")) {
                                committed.completeExceptionally(new AssertionError("源端取消了真实区块分离"));
                            }
                        }
                    }
                    default -> { type = MessageType.ERROR; response.addProperty("code", "probe_unhandled"); }
                }
                return CompletableFuture.completedFuture(message.reply(type, response, binary));
            }
            public SocketAddress remoteAddress() { return null; }
            public UUID peerId() { return context.clientId(); }
            public void setPeerId(UUID peer) { }
            public boolean isOpen() { return true; }
            public void close() { }
        };
        WorkerProcess.setStopListener(() -> { });
        WorkerProcess.setStoppedFlush(path -> CompletableFuture.completedFuture(null));
        if (scenario.scene() == Scene.MACHINE_NETWORK) {
            Files.writeString(environment.resolve(imsng.player_to_player.env.pack.SimulationNetworks.FILE), """
                    {"test:radio":{"minecraft:chest":["CustomName"],"minecraft:barrel":["CustomName"]}}
                    """);
        }
        var manifest = EnvironmentScanner.scan(environment, java.util.List.of());
        Path folder = root.resolve("session");
        Files.createDirectories(folder);
        boolean checkRecovery = realChunks && completeSplit && scenario.scene() == Scene.NORMAL
                && !scenario.holdBoundaryClaim();
        var hooks = new ControlClient(java.net.InetAddress.getLoopbackAddress().getHostAddress(), 1);
        try {
            // 与实际渲染父进程走同一条预热/采样配置通路。测试不连接任何外部服务器。
            if (checkRecovery) WorkerProcess.registerForwarders(hooks, remote, true);
            if (scenario.scene() == Scene.SINGLE_GROUP || scenario.scene().observesMachines()) {
                var hello = new JsonObject();
                hello.addProperty("singleComputeGroup", scenario.scene() == Scene.SINGLE_GROUP);
                if (scenario.scene().observesMachines()) hello.addProperty("simulationLinks", 1);
                if (scenario.scene() == Scene.MACHINE_NETWORK) hello.addProperty("simulationNetworks", 1);
                WorkerProcess.registerForwarders(hooks, remote, WorkerProcess.SessionOptions.negotiate(context.config(), hello));
            }
            WorkerProcess.start(folder, environment, "world", folder.resolve("data"), "world", metadata.worldId(),
                    context.groupId(), remote, Map.of("eula", "true", "view-distance", Integer.toString(scenario.viewDistance()),
                            "simulation-distance", Integer.toString(scenario.simulationDistance())),
                    manifest, manifest.globalHash());
            JsonObject fullReadiness = null;
            if (scenario.scene().standalone()) {
                Path report = WorkerProcess.currentDirectory().resolve("redstone-result.txt");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(scenario.observationSeconds());
                while (!Files.isRegularFile(report) && WorkerProcess.isRunning() && System.nanoTime() < deadline)
                    Thread.sleep(50);
                assertTrue(Files.isRegularFile(report), "独立对照探针未完成，见 " + folder);
                String result = Files.readString(report);
                Files.writeString(root.resolve("redstone-result.txt"), result);
                assertTrue(result.startsWith("OK "), result);
                if (scenario.scene() == Scene.TURN || scenario.scene() == Scene.SECTION_ENCODING) return;
                if (scenario.scene().endMachine()) {
                    if (scenario.scene() != Scene.END_HOT) assertTrue(boundaryClaimHeld.get(), "没有延迟末地中心列");
                    if (scenario.scene() == Scene.END_REOPEN) assertTrue(loadCounts[0][1] > 0, "没有重新读回正在进门的实体");
                    return;
                }
                if (scenario.scene().machine()) {
                    if (scenario.scene() == Scene.MATERIAL_TARGET) assertTrue(loadCounts[0][1] >= 2);
                    if (scenario.scene() == Scene.MATERIAL_COLD) {
                        assertTrue(boundaryClaimHeld.get(), "未发生冷下界授权");
                        assertTrue(entityEdgeHeld.get(), "未实际延迟矿车演算依赖");
                    }
                    return;
                }
                assertTrue(loadCounts[0][1] >= (warmDeparture ? 2 : 4), "必须实际回读释放到中心的跨列机器");
                if (scenario.scene() == Scene.REDSTONE_LIVE) assertTrue(boundaryClaimHeld.get(), "没有施加邻列延时");
                if (warmDeparture) verifyLastPlayerExit(context.clientId(), scenario.scene() == Scene.REDSTONE_LIVE);
                return;
            }
            if (scenario.scene().observesMachines()) {
                // 设备在线时两人应继续演算，不能靠卡住主线程、改成单组或短暂停留来通过。
                long first;
                try {
                    first = linked.get(75, TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException failure) {
                    throw new AssertionError("未观测到完整设备依赖，已收到 " + machineTargets, failure);
                }
                while (System.nanoTime() - first < TimeUnit.SECONDS.toNanos(16)) {
                    assertFalse(prepared.isDone(), "实际互访期间不能发出分离准备");
                    assertTrue(WorkerProcess.isRunning());
                    Thread.sleep(100);
                }
                var live = JsonUtil.parseObject(Files.readString(latestDiagnostics(WorkerProcess.currentDirectory())));
                assertFalse(live.get("singleGroup").getAsBoolean());
                assertFalse(live.get("frozen").getAsBoolean());
                assertTrue(live.get("elapsedTicks").getAsInt() >= 200);
                var rows = live.getAsJsonArray("players");
                assertEquals(2, rows.size());
                assertEquals(400, Math.abs(rows.get(0).getAsJsonObject().get("chunkX").getAsInt()
                        - rows.get(1).getAsJsonObject().get("chunkX").getAsInt()));
                if (scenario.scene() == Scene.MACHINE_SOURCES) {
                    assertFalse(machineTargets.contains(new ChunkKey("minecraft:overworld", 2, 0)),
                            "原版生物检查栖息地不能长期牵住两个区域");
                }
                assertFalse(cleared.isDone());
                long stop = System.nanoTime();
                Files.writeString(WorkerProcess.currentDirectory().resolve("unlink-machine"), "remove");
                assertTrue(cleared.get(35, TimeUnit.SECONDS) > stop);
                var prepare = prepared.get(50, TimeUnit.SECONDS);
                assertTrue(System.nanoTime() - stop >= TimeUnit.SECONDS.toNanos(10),
                        "设备撤销后必须重新观察连续分离条件");
                assertEquals("prepare", prepare.get("phase").getAsString());
                return;
            }
            if (scenario.scene() == Scene.SINGLE_GROUP) {
                // 等待实际经过距离阈值且主线程持续运行。进程卡死或只有一个玩家不能算作没有分离。
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(scenario.observationSeconds());
                while (WorkerProcess.isRunning() && System.nanoTime() < deadline) {
                    assertFalse(prepared.isDone(), "单组计算服不应发出分离申请");
                    var path = latestDiagnostics(WorkerProcess.currentDirectory());
                    if (path != null) {
                        var live = JsonUtil.parseObject(Files.readString(path));
                        if (live.get("elapsedMs").getAsLong() >= 15000 && live.get("elapsedTicks").getAsInt() >= 260) {
                            var rows = live.getAsJsonArray("players");
                            assertEquals(2, rows.size());
                            int gap = rows.get(0).getAsJsonObject().get("chunkX").getAsInt()
                                    - rows.get(1).getAsJsonObject().get("chunkX").getAsInt();
                            assertTrue(Math.abs(gap) >= 390);
                            assertFalse(live.get("frozen").getAsBoolean());
                            assertTrue(live.get("singleGroup").getAsBoolean());
                            Files.writeString(root.resolve("single-group.json"), live.toString());
                            return;
                        }
                    }
                    Thread.sleep(100);
                }
                fail("单组计算服未持续观测到两位远距玩家，见 " + folder);
            }
            if (scenario.scene() == Scene.RESPAWN) {
                Path report = WorkerProcess.currentDirectory().resolve("respawn-ok");
                Path crash = WorkerProcess.currentDirectory().resolve("crash-reports");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(scenario.observationSeconds());
                while (!Files.exists(report) && System.nanoTime() < deadline) {
                    assertFalse(prepared.isDone(), "末地坠入虚空、死亡及等待重生期间不能发起分离");
                    assertFalse(Files.isDirectory(crash), "重生探针执行失败，见 " + crash);
                    assertTrue(WorkerProcess.isRunning(), "重生探针异常退出，见 " + folder);
                    Thread.sleep(50);
                }
                assertTrue(Files.exists(report), "主世界获准后未完成原版重生，见 " + folder);
                assertFalse(prepared.isDone());
                return;
            }
            if (scenario.holdBoundaryClaim()) {
                // 冷世界生成和注入的网络延迟是准备前置条件，不应挤占十秒距离资格后的
                // 分离响应窗口。先等待真实普通FULL/保存链完成，再单独限定prepare推进时间。
                Path fullReady = WorkerProcess.currentDirectory().resolve("split-probe-full-ready.json");
                Path earlyPreparation = WorkerProcess.currentDirectory().resolve("split-probe-premature.json");
                long generationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                while (!Files.isRegularFile(fullReady) && System.nanoTime() < generationDeadline) {
                    assertTrue(WorkerProcess.isRunning(), "工作服已提前退出");
                    if (prepared.isCompletedExceptionally()) prepared.get();
                    assertFalse(Files.isRegularFile(earlyPreparation), "普通FULL需求未就绪时不得开始卸载，见" + earlyPreparation);
                    Thread.sleep(20);
                }
                if (prepared.isCompletedExceptionally()) prepared.get();
                assertTrue(Files.isRegularFile(fullReady), "双方普通FULL及保存链必须在有界生成阶段内就绪");
                fullReadiness = JsonUtil.parseObject(Files.readString(fullReady));
            }
            JsonObject request = prepared.get(scenario.holdBoundaryClaim() ? 15 : scenario.observationSeconds(), TimeUnit.SECONDS);
            if (checkRecovery) {
                assertNotNull(WorkerProcess.sample(), "必须收到真实计算服的 Tick 与待确认区块采样");
                assertEquals(2, playerData.size());
                for (byte[] data : playerData.values()) {
                    var player = imsng.player_to_player.group.PlayerStateNbt.decodeValidated(data);
                    var anchor = imsng.player_to_player.group.PlayerStateNbt.anchor(player);
                    byte[] payload = chunkData.get(anchor);
                    assertNotNull(payload, "旧组分离前，成员脚下必须已有中心恢复快照 " + anchor);
                    var tag = net.minecraft.nbt.NbtIo.readCompressed(new java.io.ByteArrayInputStream(payload),
                            net.minecraft.nbt.NbtAccounter.create(64L << 20));
                    assertTrue(tag.getString("Status").endsWith("full"), "恢复快照必须是完整区块");
                    assertTrue(tag.contains(imsng.player_to_player.group.ChunkState.KEY));
                }
            }
            // prepare 发生在十秒距离判定之后，至少应有一帧完整诊断，不能靠跳过采集消除竞态。
            var captured = JsonUtil.parseObject(Files.readString(root.resolve("before-prepare-runtime.json")));
            assertTrue(captured.has("trackedClaims"), "分离准备前的运行状态采集不完整");
            // 穿过父进程和实际独立 Fabric 子服的回环 IPC，孤立组不应返回任何真实等待项。
            assertTrue(WorkerProcess.mergeContacts(remote, UUID.randomUUID()).get(10, TimeUnit.SECONDS).isEmpty());
            if (!realChunks) {
                assertEquals(1, corruptReleases.get(), "失败的安装必须归还旧授权");
                var console = new String(Files.readAllBytes(folder.resolve("runtime/worker-console.log")),
                        java.nio.charset.Charset.forName(System.getProperty("native.encoding", "UTF-8")));
                assertTrue(console.contains("SPLIT_PROBE_DIRECTION_OK"), "真实玩家的连续移动和停下均应被采样");
                assertTrue(console.contains("SPLIT_PROBE_PALETTE_OK"), "区段编码应与同一列的原版保存字节一致");
            }
            request.addProperty("prepareAt", prepareAt.get());
            if (fullReadiness != null) {
                request.addProperty("fullReadyAt", fullReadiness.get("fullReadyAt").getAsLong());
                request.addProperty("prepareAfterFullReadyMillis", prepareAt.get() - fullReadiness.get("fullReadyAt").getAsLong());
                request.add("fullReadiness", fullReadiness);
            }
            if (scenario.holdBoundaryClaim()) assertTrue(boundaryClaimHeld.get(), "必须实际覆盖慢FULL边缘申请");
            assertEquals(0, prematurePreparation.get(), "普通FULL需求未完成前不得发起重载交接");
            assertEquals("prepare", request.get("phase").getAsString());
            assertEquals(1, request.getAsJsonArray("departingClientIds").size());
            if (scenario.moveHost()) assertFalse(reloadSource.get(), "只被已完成的生成外圈相连时，留组玩家应保持原连接");
            if (warmDeparture) {
                assertFalse(reloadSource.get(), "已存盘的独立加载岛不应迫使留组玩家断开重连");
                assertTrue(loadCounts[0][1] > 0, "真实读取前一进程已经生成的地形");
            }
            if (completeSplit) {
                JsonObject commit = committed.get(75, TimeUnit.SECONDS);
                assertEquals(request.get("splitId"), commit.get("splitId"));
                if (scenario.scene() == Scene.END_ISLAND) {
                    var tickets = captured.getAsJsonObject("ticketsCountMinXMaxXMinZMaxZ");
                    assertTrue(tickets.has("minecraft:the_end/dragon/level=24"), tickets::toString);
                    assertFalse(reloadSource.get(), "末地分离不能要求主世界玩家重连");
                    assertTrue(commit.get("metadataVersion").getAsLong() > metadata.version(), "龙战尾部须获中心确认");
                    assertTrue(registry.claimsOf(sourceGroup).stream().noneMatch(k -> k.dimension().equals("minecraft:the_end")));
                    assertTrue(chunkData.containsKey(new ChunkKey("minecraft:the_end", 0, 0)), "主岛必须完成最终写回");
                }
                if (reloadSource.get()) sourceReady.get(20, TimeUnit.SECONDS);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
                Path completed = WorkerProcess.currentDirectory().resolve("split-probe-committed");
                while (!Files.isRegularFile(completed) && System.nanoTime() < deadline) Thread.sleep(20);
                assertTrue(Files.isRegularFile(completed), "收到commit回执后原组必须解除冻结并保留主客户端");
                request.add("commit", commit);
                if (scenario.moveHost()) {
                    if (reloadSource.get())
                        assertTrue(playerData.containsKey(sourceGroup.toString()), "重载源主必须先有最终玩家快照");
                    UUID member = UUID.fromString(request.getAsJsonArray("departingClientIds").get(0).getAsString());
                    assertTrue(playerData.containsKey(member.toString()), "离组成员必须先有最终玩家快照");
                    request.addProperty("sourceReloaded", reloadSource.get());
                    request.addProperty("savedChunkCount", chunkData.size());
                    var fringe = new ChunkKey("minecraft:overworld", scenario.destinationX() - 22, scenario.destinationZ());
                    assertTrue(registry.claimsOf(sourceGroup).contains(fringe), "冷生成外圈至少应保留一个静默期");
                    request.addProperty("beforeIdle", registry.claimsOf(sourceGroup).size());
                    Path working = WorkerProcess.currentDirectory();
                    Path idle = working.resolve("split-probe-idle");
                    long idleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                    while (!Files.isRegularFile(idle) && System.nanoTime() < idleDeadline) Thread.sleep(20);
                    assertTrue(Files.isRegularFile(idle), "闲置结构起点在完整生成后应分批写回释放");
                    var retainedClaims = java.util.Set.copyOf(registry.claimsOf(sourceGroup));
                    request.addProperty("afterIdle", retainedClaims.size());
                    // 只看总数无法排除“误退一块活动地形，同时多留一块外圈”。逐坐标核实
                    // 原版 FULL 向外传播到 BIOMES 的完整范围仍在，且清理没有增加新的申请。
                    int keep = scenario.viewDistance() + 5;
                    for (int dx = -keep; dx <= keep; dx++) {
                        for (int dz = -keep; dz <= keep; dz++) {
                            var key = new ChunkKey("minecraft:overworld", scenario.destinationX() + dx, scenario.destinationZ() + dz);
                            assertTrue(retainedClaims.contains(key), () -> "误退留组所需地形 " + key);
                        }
                    }
                    assertTrue(retainedClaims.size() < request.get("beforeIdle").getAsInt());
                    assertTrue(chunkData.containsKey(fringe), "清理前必须保存已有结构状态");
                    UUID neighbour = UUID.randomUUID();
                    assertTrue(registry.tryClaim(fringe, neighbour).granted(), "无关组已能独立申请该位置");
                    assertTrue(registry.release(fringe, neighbour));
                    phaseIndex.set(3);
                    Files.writeString(working.resolve("split-probe-reload-fringe"), "ready");
                    Path back = working.resolve("split-probe-reloaded");
                    long backDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                    while (!Files.isRegularFile(back) && System.nanoTime() < backDeadline) Thread.sleep(20);
                    assertTrue(Files.isRegularFile(back), "再次需要时必须从中心取回原内容");
                    assertEquals(1, loadCounts[3][0], "只有明确访问的一列重新申请");
                    assertEquals(1, loadCounts[3][1], "不得偷用本地旧副本或从种子重算");
                    assertTrue(loadCounts[3][2] > 0);
                    retainedClaims = java.util.Set.copyOf(registry.claimsOf(sourceGroup));
                    assertFalse(retainedClaims.isEmpty(), "恢复后的源主必须重新加载自己的区块");
                    // 捕获仍在运行时的真实源组占用，停掉测试进程后重建同一静止占用背景。
                    // 新worker实际请求仍通过生产注册表四邻检查，不把仅发出commit当作成功。
                    closeWorker();
                    registry.releaseAll(sourceGroup);
                    for (ChunkKey claim : retainedClaims) assertTrue(registry.tryClaim(claim, sourceGroup).granted());
                    context.setClientId(member); context.setGroupId(member); context.setPlayerName("SplitMember");
                    JsonObject follower = new JsonObject();
                    follower.addProperty("playerData", java.util.Base64.getEncoder().encodeToString(playerData.get(member.toString())));
                    Files.writeString(environment.resolve("split-probe-follower.json"), follower.toString());
                    var followerManifest = EnvironmentScanner.scan(environment, java.util.List.of());
                    Path followerFolder = root.resolve("follower-session"); Files.createDirectories(followerFolder);
                    checkingFollower.set(true);
                    phaseIndex.set(2);
                    WorkerProcess.start(followerFolder, environment, "world", followerFolder.resolve("data"), "world",
                            metadata.worldId(), member, remote,
                            Map.of("eula", "true", "view-distance", Integer.toString(scenario.viewDistance()),
                                    "simulation-distance", Integer.toString(scenario.simulationDistance())),
                            followerManifest, followerManifest.globalHash());
                    Path followerReady = WorkerProcess.currentDirectory().resolve("split-probe-follower-ready");
                    long followerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
                    while (!Files.isRegularFile(followerReady) && collisions.isEmpty() && System.nanoTime() < followerDeadline)
                        Thread.sleep(20);
                    assertTrue(collisions.isEmpty(), "分离后新组马上与源组占用相撞: " + collisions.stream().limit(12).toList());
                    assertTrue(Files.isRegularFile(followerReady), "离组新worker应从FULL存档独立加载，不能持续等待原组");
                    var followerOutput = new String(Files.readAllBytes(followerFolder.resolve("runtime/worker-console.log")),
                            java.nio.charset.Charset.forName(System.getProperty("native.encoding", "UTF-8")));
                    assertTrue(followerOutput.contains("SPLIT_PROBE_PROTECTION_OK"), "须验证加载保护及连续受击差额");
                    request.addProperty("damageProtectionChecked", true);
                    // 这份纯原版已生成存档在 FULL 之外仅需要一圈光照邻区。按真实申请
                    // 而非最终占用断言，避免出现申请整圈后又释放、表面数字不变的回退。
                    int side = 2 * (scenario.viewDistance() + 3) + 1;
                    assertEquals(reloadSource.get() ? side * side : 0, loadCounts[1][0], "源组重载不应重新扩展世代外圈");
                    assertEquals(side * side, loadCounts[2][0], "新组重载不应重新扩展世代外圈");
                    request.addProperty("followerLoadedWithoutClaimConflict", true);
                    request.addProperty("redstoneOrder", Files.readString(followerReady.resolveSibling("redstone-order.txt")));
                    request.addProperty("crossChunkStickyPiston", true);
                    request.addProperty("retainedClaims", retainedClaims.size());
                    request.addProperty("followerClaims", registry.claimsOf(member).size());
                }
            }
            request.addProperty("heldFullBoundaryClaim", boundaryClaimHeld.get());
            request.addProperty("prematurePreparations", prematurePreparation.get());
            request.addProperty("rejectedLateChunkWrites", rejectedUploads.size());
            int index = 0;
            for (String phase : java.util.List.of("initial", "resume", "follower", "explicitRead")) {
                int[] counts = loadCounts[index++];
                JsonObject stats = new JsonObject();
                stats.addProperty("claimRequests", counts[0]);
                stats.addProperty("dataRequests", counts[1]);
                stats.addProperty("dataBytes", counts[2]);
                request.add(phase, stats);
            }
            Files.writeString(root.resolve("result.json"), request.toString(), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            Path failedFolder = checkingFollower.get() ? root.resolve("follower-session") : folder;
            Path log = failedFolder.resolve("runtime/worker-console.log");
            String output = Files.exists(log) ? new String(Files.readAllBytes(log), java.nio.charset.Charset.forName(
                    System.getProperty("native.encoding", "UTF-8"))) : "无计算进程日志";
            Path diagnostics = latestDiagnostics(failedFolder.resolve("runtime/primary"));
            String state = diagnostics != null ? Files.readString(diagnostics) : "无运行状态快照";
            throw new AssertionError("距离分离探针失败，目录=" + root + "\n"
                    + output.substring(Math.max(0, output.length() - 18000)) + "\n运行状态：" + state, failure);
        } finally {
            hooks.close();
            if (heldClaim.get() != null && !heldClaim.get().isDone()) heldClaim.get().complete(heldReply.get());
            if (!collisions.isEmpty() && WorkerProcess.isRunning())
                WorkerProcess.retireAfterTransfer(WorkerProcess.connection(), context.groupId(), UUID.randomUUID())
                        .get(15, TimeUnit.SECONDS);
            closeWorker();
        }
    }

    /** 只读已发布的逐秒快照。文件名按补零的 tick 数排序，未写完的临时文件不参加选择。 */
    private static Path latestDiagnostics(Path working) throws java.io.IOException {
        if (!Files.isDirectory(working)) return null;
        try (var files = Files.list(working)) {
            return files.filter(file -> file.getFileName().toString().matches("split-probe-diagnostics-[0-9]{10}[.]json"))
                    .max(Path::compareTo).orElse(null);
        }
    }

    /** 子进程以文件出现为信号，父进程须先关闭完整 JSON，再一次性发布。 */
    private static void publishSignal(String name, JsonObject contents) throws java.io.IOException {
        Path working = WorkerProcess.currentDirectory();
        Path temporary = Files.writeString(working.resolve(name + ".tmp"), contents.toString());
        Files.move(temporary, working.resolve(name), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static ChunkKey key(ControlMessage message) {
        return new ChunkKey(message.json().get("dimension").getAsString(), message.json().get("x").getAsInt(),
                message.json().get("z").getAsInt());
    }

    private static void writeStoredCoverage(Path target, Map<ChunkKey, byte[]> stored, Scenario scenario,
                                           java.util.List<String> rejectedUploads) throws Exception {
        JsonObject report = new JsonObject();
        report.addProperty("storedChunks", stored.size());
        var rejected = new com.google.gson.JsonArray(); rejectedUploads.forEach(rejected::add);
        report.add("rejectedLateUploads", rejected);
        var positions = scenario.moveHost()
                ? new int[][]{{scenario.destinationX(), scenario.destinationZ()}, {scenario.initialX(), scenario.initialZ()}}
                : new int[][]{{scenario.initialX(), scenario.initialZ()}, {scenario.destinationX(), scenario.destinationZ()}};
        for (int index = 0; index < positions.length; index++) {
            int cx = positions[index][0], cz = positions[index][1], full = 0;
            var missing = new com.google.gson.JsonArray();
            int radius = scenario.viewDistance() + 2;
            for (int x = cx - radius; x <= cx + radius; x++) for (int z = cz - radius; z <= cz + radius; z++) {
                byte[] encoded = stored.get(new ChunkKey("minecraft:overworld", x, z));
                String status = "missing";
                if (encoded != null) status = net.minecraft.nbt.NbtIo.readCompressed(new java.io.ByteArrayInputStream(encoded),
                        net.minecraft.nbt.NbtAccounter.create(64L * 1024 * 1024)).getString("Status");
                if (status.equals("minecraft:full")) full++; else missing.add(x + "," + z + ":" + status);
            }
            JsonObject participant = new JsonObject(); participant.addProperty("center", cx + "," + cz);
            participant.addProperty("full", full); participant.add("notFull", missing);
            report.add(index == 0 ? "source" : "departing", participant);
        }
        Files.writeString(target, report.toString());
    }

    /** 无图形玩家的专用探针：写入最小合法玩家文件，走真实的 EXIT_BEGIN、停服和最终包回读。 */
    private static void verifyLastPlayerExit(UUID playerId, boolean forced) throws Exception {
        var player = net.minecraft.nbt.TagParser.parseTag("{Dimension:'minecraft:overworld',Pos:[-500.5d,220.0d,8.5d]}");
        var directory = WorkerProcess.currentSaveDirectory().resolve("playerdata");
        Files.createDirectories(directory);
        Files.write(directory.resolve(playerId + ".dat"), imsng.player_to_player.group.PlayerStateNbt.encode(player));
        var delivered = new CompletableFuture<imsng.player_to_player.group.ExitBundle>();
        WorkerProcess.setExitBundleListener(delivered::complete);
        try {
            var manifest = WorkerProcess.beginExitDrain(UUID.randomUUID()).get(20, TimeUnit.SECONDS);
            assertEquals(java.util.Set.of(playerId), manifest.playerIds());
            WorkerProcess.adoptExitManifest(manifest);
            WorkerProcess.stopForExit().get(45, TimeUnit.SECONDS);
            var bundle = WorkerProcess.awaitExitBundle(manifest.shutdownId(), delivered).get(20, TimeUnit.SECONDS);
            for (int x : new int[]{-32, -31}) {
                var key = new ChunkKey("minecraft:overworld", x, 0);
                // 交接所需的临时序号只能进入中心附加列，不能出现在计算服原版 MCA 备份。
                var regions = directory.resolveSibling("region");
                var file = regions.resolve("r.-1.0.mca");
                assertTrue(Files.isRegularFile(file));
                try (var region = new net.minecraft.world.level.chunk.storage.RegionFile(file, regions, false);
                     var input = region.getChunkDataInputStream(new net.minecraft.world.level.ChunkPos(x, 0))) {
                    assertNotNull(input);
                    var local = net.minecraft.nbt.NbtIo.read(input, net.minecraft.nbt.NbtAccounter.create(64L << 20));
                    assertFalse(local.contains("player_to_player:scheduled"), "本地存档残留临时红石交接字段");
                    assertFalse(local.contains(imsng.player_to_player.group.ChunkState.KEY));
                }
                byte[] bytes = bundle.chunkData(key);
                assertNotNull(bytes, "最终包缺少测试机器 " + key);
                var terrain = net.minecraft.nbt.NbtIo.readCompressed(new java.io.ByteArrayInputStream(bytes),
                        net.minecraft.nbt.NbtAccounter.create(64L << 20));
                var state = terrain.getCompound(imsng.player_to_player.group.ChunkState.KEY);
                assertEquals(forced && x == -32, imsng.player_to_player.group.ChunkTickets.read(
                        new net.minecraft.world.level.ChunkPos(x, 0), state).forced());
                var timing = state.getCompound("timing");
                assertEquals(forced, timing.getBoolean("live"), "末位玩家离开时以强加载范围决定是否继续模拟 " + key);
                assertEquals(forced, timing.contains("tickers"), "退出后的漏斗是否应保持原有执行序号 " + key);
            }
        } finally {
            WorkerProcess.setExitBundleListener(ignored -> { });
        }
    }

    private static void closeWorker() throws Exception {
        WorkerProcess.closeSession();
        // closeSession异步停止子JVM；等待进程消失，避免Gradle先退出切断最终卸载的IPC。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (WorkerProcess.isRunning() && System.nanoTime() < deadline) Thread.sleep(20);
        assertFalse(WorkerProcess.isRunning(), "测试计算子进程必须彻底退出后才结束用例");
    }

    private static void createProbe(Path root, Path jar, boolean realChunks, Scenario scenario) throws Exception {
        if (scenario.scene().standalone()) {
            // 直接按探针结果判断，不借用玩家移动、预热或分离计时来猜测机器处于哪个阶段。
            Class<?> probe = scenario.scene() == Scene.SECTION_ENCODING ? imsng.player_to_player.group.SectionEncodingProbe.class
                    : scenario.scene() == Scene.TURN ? TurnBoundaryProbe.class
                    : scenario.scene().endMachine() ? EndMachineProbe.class
                    : scenario.scene().machine() ? MachineEntityProbe.class : RedstoneProbe.class;
            String entry = probe.getName();
            String path = entry.replace('.', '/') + ".class";
            try (var bytes = probe.getResourceAsStream("/" + path);
                 var output = new JarOutputStream(Files.newOutputStream(jar))) {
                output.putNextEntry(new JarEntry("fabric.mod.json"));
                output.write("""
                        {"schemaVersion":1,"id":"%s","version":"1.0.0","environment":"server",
                         "entrypoints":{"main":["%s"]},"depends":{"fabricloader":">=0.15.0"}}
                        """.formatted("p2p_" + scenario.scene().name().toLowerCase(java.util.Locale.ROOT),
                        entry).getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
                output.putNextEntry(new JarEntry(path));
                java.util.Objects.requireNonNull(bytes).transferTo(output);
                output.closeEntry();
            }
            return;
        }
        Path source = root.resolve("fixture-source/SplitProbe.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package splitfixture;
                public final class SplitProbe implements net.fabricmc.api.ModInitializer,
                        imsng.player_to_player.api.ChunkDataAdapter {
                    /* IMPOSTER_PROBE */
                    /* DIRECTION_PROBE */
                    /* RESPAWN_PROBE */
                    /* INVENTORY_PROBE */
                    /* MINECART_PROBE */
                    /* COMBAT_PROBE */
                    /* MACHINE_SOURCES */
                    private static final boolean REAL_CHUNKS = %s, MOVE_HOST = %s;
                    private static final int INITIAL_X = %d, INITIAL_Z = %d, DESTINATION_X = %d, DESTINATION_Z = %d;
                    private static final int CLIENT_VIEW = %d;
                    private static final String SCENE = "%s";
                    private boolean installed;
                    private boolean deviceRemoved;
                    private boolean networkInstalled;

                    private void device(net.minecraft.server.level.ServerLevel level, int x, String name) {
                        var pos = new net.minecraft.core.BlockPos(x * 16 + 2, 112, 2);
                        var type = x == 0 ? net.minecraft.world.level.block.Blocks.BARREL : net.minecraft.world.level.block.Blocks.CHEST;
                        if (!level.getBlockState(pos).is(type)) level.setBlockAndUpdate(pos, type.defaultBlockState());
                        var entity = (net.minecraft.world.level.block.entity.BaseContainerBlockEntity) level.getBlockEntity(pos);
                        entity.setCustomName(net.minecraft.network.chat.Component.literal(name));
                        entity.setChanged();
                    }
                    private boolean moved;
                    private boolean removed;
                    private boolean sawFreeze;
                    private boolean sourceReload;
                    private boolean sourceResumed;
                    private boolean followerOnly;
                    private static final java.util.UUID CART = java.util.UUID.fromString("705aafc4-74d3-4b7d-bc52-1a3124cb0811");
                    private static final net.minecraft.core.BlockPos JOB =
                            new net.minecraft.core.BlockPos(INITIAL_X * 16 + 3, 140, INITIAL_Z * 16 + 3);
                    private boolean seeded;
                    // 仅保存在测试模组内存的机器状态，第二个 JVM 只能通过区块交接恢复。
                    private int energy;
                    private imsng.player_to_player.api.ChunkDocument machineBuffer;
                    private boolean machine(net.minecraft.server.level.ServerLevel level, net.minecraft.world.level.ChunkPos pos) {
                        if (!level.getServer().isSameThread()) throw new IllegalStateException("模组数据回调不在主线程");
                        return level == level.getServer().overworld() && pos.x == INITIAL_X && pos.z == INITIAL_Z;
                    }
                    public java.util.Optional<net.minecraft.nbt.CompoundTag> save(net.minecraft.server.level.ServerLevel level,
                            net.minecraft.world.level.ChunkPos pos) {
                        if (!machine(level, pos) || energy == 0) return java.util.Optional.empty();
                        var tag = new net.minecraft.nbt.CompoundTag();
                        tag.putInt("energy", energy);
                        return java.util.Optional.of(tag);
                    }
                    public void load(net.minecraft.server.level.ServerLevel level, net.minecraft.world.level.ChunkPos pos,
                            int version, java.util.Optional<net.minecraft.nbt.CompoundTag> tag) {
                        if (!machine(level, pos)) return;
                        if (tag.isPresent() && version != 3) throw new IllegalStateException("错误的模组数据版本");
                        energy = tag.map(value -> value.getInt("energy")).orElse(0);
                    }
                    public void unload(net.minecraft.server.level.ServerLevel level, net.minecraft.world.level.ChunkPos pos) {
                        if (machine(level, pos)) energy = 0;
                    }
                    private int machineTicks;
                    private final net.minecraft.core.BlockPos start =
                            new net.minecraft.core.BlockPos(INITIAL_X * 16 + 13, 178, INITIAL_Z * 16 + 8);
                    private void prepareMechanism(net.minecraft.server.level.ServerLevel level) {
                        var facing = net.minecraft.world.level.block.state.properties.BlockStateProperties.HORIZONTAL_FACING;
                        var repeater = net.minecraft.world.level.block.Blocks.REPEATER.defaultBlockState()
                                .setValue(facing, net.minecraft.core.Direction.WEST);
                        var stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
                        for (int i = 0; i <= 6; ++i) {
                            level.setBlockAndUpdate(start.east(i).below(), stone);
                            level.setBlockAndUpdate(start.east(i), net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                        }
                        level.setBlockAndUpdate(start.east(), repeater);
                        level.setBlockAndUpdate(start.east(2), repeater);
                        level.setBlockAndUpdate(start.east(3), net.minecraft.world.level.block.Blocks.STICKY_PISTON
                                .defaultBlockState().setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.FACING,
                                        net.minecraft.core.Direction.EAST));
                        level.setBlockAndUpdate(start.east(4), stone);

                        // 在另外一行交错放入 A、B、A 三个同刻同优先级的计划任务。
                        for (int i : new int[]{2, 3, 1}) {
                            var p = start.east(i).south(3);
                            level.setBlockAndUpdate(p.below(), stone);
                            level.setBlockAndUpdate(p, repeater);
                            level.getBlockTicks().schedule(new net.minecraft.world.ticks.ScheduledTick<>(
                                    net.minecraft.world.level.block.Blocks.REPEATER, p, level.getGameTime() + 6000,
                                    net.minecraft.world.ticks.TickPriority.HIGH, level.nextSubTickCount()));
                        }
                        for (int i : new int[]{3, 1}) {
                            level.getFluidTicks().schedule(new net.minecraft.world.ticks.ScheduledTick<>(
                                    net.minecraft.world.level.material.Fluids.WATER, start.east(i).south(4),
                                    level.getGameTime() + 6000, net.minecraft.world.ticks.TickPriority.NORMAL,
                                    level.nextSubTickCount()));
                        }
                    }
                    private boolean verifyMechanism(net.minecraft.server.level.ServerLevel level, java.nio.file.Path directory)
                            throws java.io.IOException {
                        if (machineTicks == 0) {
                            var times = new java.util.ArrayList<Long>();
                            var ranks = new java.util.ArrayList<Long>();
                            // 复制还原后的任务，在独立的原版 LevelTicks 上驱动到到期时刻。
                            // 不修改真实存档的计时，也不会在原世界重复执行这三条任务。
                            var scheduler = new net.minecraft.world.ticks.LevelTicks<net.minecraft.world.level.block.Block>(
                                    key -> true, () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
                            var fluids = new net.minecraft.world.ticks.LevelTicks<net.minecraft.world.level.material.Fluid>(
                                    key -> true, () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
                            for (int i : new int[]{1, 0}) {
                                var column = new net.minecraft.world.level.ChunkPos(INITIAL_X + i, INITIAL_Z);
                                scheduler.addContainer(column, new net.minecraft.world.ticks.LevelChunkTicks<>());
                                fluids.addContainer(column, new net.minecraft.world.ticks.LevelChunkTicks<>());
                            }
                            for (int i : new int[]{2,3,1}) {
                                var p = start.east(i).south(3);
                                var loaded = level.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4);
                                if (loaded == null) return false;
                                var ticks = (net.minecraft.world.ticks.LevelChunkTicks<net.minecraft.world.level.block.Block>)loaded.getBlockTicks();
                                var found = ticks.getAll().filter(t -> t.pos().equals(p)).findFirst().orElseThrow();
                                times.add(found.triggerTick());
                                ranks.add(found.subTickOrder());
                                scheduler.schedule(found);
                                if (i != 2) {
                                    var water = (net.minecraft.world.ticks.LevelChunkTicks<net.minecraft.world.level.material.Fluid>)
                                            loaded.getFluidTicks();
                                    fluids.schedule(water.getAll().filter(t -> t.pos().equals(p.south())).findFirst().orElseThrow());
                                }
                            }
                            if (!(ranks.get(0) < ranks.get(1) && ranks.get(1) < ranks.get(2)
                                    && ranks.get(2) < level.nextSubTickCount()) || new java.util.HashSet<>(times).size() != 1)
                                throw new IllegalStateException("同刻次序不一致 " + ranks + " times=" + times);
                            var sequence = new java.util.ArrayList<Integer>();
                            scheduler.tick(times.get(0), 10, (p,t) -> sequence.add(p.getX() - start.getX()));
                            var liquid = new java.util.ArrayList<Integer>();
                            fluids.tick(times.get(0), 10, (p,t) -> liquid.add(p.getX() - start.getX()));
                            if (!sequence.equals(java.util.List.of(2,3,1)) || !liquid.equals(java.util.List.of(3,1)))
                                throw new IllegalStateException("跨列调度顺序异常 " + sequence + " / " + liquid);
                            java.nio.file.Files.writeString(directory.resolve("redstone-order.txt"),
                                    ranks + " " + times + " blocks=" + sequence + " fluids=" + liquid);
                            level.setBlockAndUpdate(start, net.minecraft.world.level.block.Blocks.REDSTONE_BLOCK.defaultBlockState());
                        }
                        ++machineTicks;
                        if (machineTicks == 18) {
                            if (!level.getBlockState(start.east(5)).is(net.minecraft.world.level.block.Blocks.STONE))
                                throw new IllegalStateException("跨区块中继器未能推动黏性活塞");
                            level.setBlockAndUpdate(start, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                        }
                        if (machineTicks < 36) return false;
                        if (!level.getBlockState(start.east(4)).is(net.minecraft.world.level.block.Blocks.STONE)
                                || !level.getBlockState(start.east(5)).isAir())
                            throw new IllegalStateException("跨区块中继器断电后黏性活塞未复位");
                        return true;
                    }
                    private void prepareTransfer(net.minecraft.server.level.ServerLevel level) {
                        prepareMechanism(level);
                        energy = 2718;
                        // 另一列只用通用文档，不借当前适配器的手写保存/恢复逻辑。
                        var column = new net.minecraft.world.level.ChunkPos(INITIAL_X + 1, INITIAL_Z);
                        var missing = new net.minecraft.world.level.ChunkPos(20000, 10000);
                        var data = new net.minecraft.nbt.CompoundTag();
                        data.putInt("joules", 31415);
                        if (machineBuffer.readIfReady(level, missing).isPresent()
                                || machineBuffer.compareAndSet(level, missing, 0, java.util.Optional.of(data))
                                    != imsng.player_to_player.api.ChunkDocument.Status.UNAVAILABLE)
                            throw new IllegalStateException("未加载区域错误取得文档写权");
                        if (machineBuffer.compareAndSet(level, column, 0, java.util.Optional.of(data))
                                != imsng.player_to_player.api.ChunkDocument.Status.APPLIED)
                            throw new IllegalStateException("区块文档首次写入未成功");
                        data.putInt("joules", -1);
                        if (machineBuffer.compareAndSet(level, column, 0, java.util.Optional.of(data))
                                != imsng.player_to_player.api.ChunkDocument.Status.CONFLICT)
                            throw new IllegalStateException("过期任务不能重复写入区块文档");
                        var cart = new net.minecraft.world.entity.vehicle.MinecartChest(level,
                                JOB.getX() + 1.5, JOB.getY() + 1.0, JOB.getZ() + 0.5);
                        cart.setUUID(CART);
                        cart.setNoGravity(true);
                        cart.setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 7));
                        if (!level.addFreshEntity(cart)) throw new IllegalStateException("无法生成交接矿车");
                        level.setBlockAndUpdate(JOB, net.minecraft.world.level.block.Blocks.COMPOSTER.defaultBlockState());
                        seeded = true;
                    }
                    private void verifyTransfer(net.minecraft.server.level.ServerLevel level) {
                        if (energy != 2718) throw new IllegalStateException("模组机器状态在交接时丢失 " + energy);
                        var column = new net.minecraft.world.level.ChunkPos(INITIAL_X + 1, INITIAL_Z);
                        var document = machineBuffer.readIfReady(level, column).orElseThrow();
                        if (document.revision() != 1 || document.value().orElseThrow().getInt("joules") != 31415)
                            throw new IllegalStateException("通用区块文档交接丢失 " + document);
                        if (followerOnly && machineTicks == 0)
                            System.out.println("SPLIT_PROBE_DOCUMENT restored=31415 revision=1");
                        if (!(level.getEntity(CART) instanceof net.minecraft.world.entity.vehicle.MinecartChest cart)
                                || !cart.getItem(0).is(net.minecraft.world.item.Items.DIAMOND)
                                || cart.getItem(0).getCount() != 7)
                            throw new IllegalStateException("矿车身份或物品不符 follower=" + followerOnly
                                    + " cart=" + level.getEntity(CART) + " data="
                                    + (level.getEntity(CART) == null ? "missing" :
                                    level.getEntity(CART).saveWithoutId(new net.minecraft.nbt.CompoundTag())));
                        var poi = level.getPoiManager();
                        if (poi.getType(JOB).isEmpty() || poi.getFreeTickets(JOB) != 0)
                            throw new IllegalStateException("工作站丢失或已占用的票据被重置");
                    }
                    private boolean fullReadyWritten;
                    private boolean fringeChecked;
                    private long created;
                    private long lastDiagnostics;
                    private com.google.gson.JsonObject coverageBeforeTick;
                    private int previousClaims = -1, stableClaimTicks, createdTick;
                    private net.fabricmc.fabric.api.attachment.v1.AttachmentType<Integer> progress;
                    private net.minecraft.server.level.ServerPlayer host;
                    private net.minecraft.server.level.ServerPlayer departing;
                    private final java.util.List<net.minecraft.server.level.ServerPlayer> probePlayers = new java.util.ArrayList<>();
                    private final java.util.List<io.netty.channel.embedded.EmbeddedChannel> probeChannels = new java.util.ArrayList<>();
                    public void onInitialize() {
                        progress = net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry.createPersistent(
                                new net.minecraft.resources.ResourceLocation("independent_mod", "experience"),
                                com.mojang.serialization.Codec.INT);
                        if (MOVE_HOST) machineBuffer = imsng.player_to_player.api.ChunkDocument.register(
                                new net.minecraft.resources.ResourceLocation("p2p_split_probe", "buffer"));
                        if (MOVE_HOST) imsng.player_to_player.api.ChunkDataAdapter.register(
                                new net.minecraft.resources.ResourceLocation("p2p_split_probe", "machine"), 3, this);
                        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.START_SERVER_TICK.register(server -> {
                            if (installed && moved && !removed) {
                                coverageBeforeTick = ordinaryFullCoverage(server);
                                observeFullReady(server, coverageBeforeTick);
                            }
                        });
                        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
                            server.getPlayerList().getPlayers().removeAll(probePlayers);
                            probeChannels.forEach(io.netty.channel.embedded.EmbeddedChannel::finishAndReleaseAll);
                        });
                        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> {
                            if (!imsng.player_to_player.metadata.MetadataClient.isSimulationReady()) return;
                            if (installed) {
                                if (SCENE.equals("RESPAWN")) { verifyRespawn(server); return; }
                                if (!REAL_CHUNKS) verifyDirection();
                                var working = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
                                if (SCENE.equals("MACHINE_SOURCES") && moved && !deviceRemoved
                                        && java.nio.file.Files.exists(working.resolve("unlink-machine"))) {
                                    removeScheduledDevices(server.overworld());
                                    deviceRemoved = true;
                                }
                                if (SCENE.equals("MACHINE_NETWORK") && moved && !deviceRemoved) {
                                    var level = server.overworld();
                                    if (!networkInstalled && level.getChunkSource().getChunkNow(DESTINATION_X, 0) != null) {
                                        device(level, 0, "first");
                                        device(level, DESTINATION_X, "first");
                                        networkInstalled = true;
                                    } else if (networkInstalled && java.nio.file.Files.exists(working.resolve("unlink-machine"))) {
                                        device(level, DESTINATION_X, "second");
                                        deviceRemoved = true;
                                    }
                                }
                                if (SCENE.equals("MACHINE_LINK") && moved && !deviceRemoved
                                        && java.nio.file.Files.exists(working.resolve("unlink-machine"))) {
                                    server.overworld().removeBlock(new net.minecraft.core.BlockPos(2, 112, 2), false);
                                    deviceRemoved = true;
                                }
                                if (moved && !removed && !fullReadyWritten) observeFullReady(server, ordinaryFullCoverage(server));
                                if (System.currentTimeMillis() - lastDiagnostics >= 1000) {
                                    lastDiagnostics = System.currentTimeMillis();
                                    writeDiagnostics(server, working);
                                }
                                sawFreeze |= imsng.player_to_player.group.GroupRuntime.isTickFrozen();
                                if (!removed && java.nio.file.Files.isRegularFile(working.resolve("split-probe-depart"))) {
                                    try {
                                        var coverage = new com.google.gson.JsonObject();
                                        if (coverageBeforeTick != null) coverage.add("beforeTick", coverageBeforeTick);
                                        var beforeDeparture = ordinaryFullCoverage(server);
                                        coverage.add("beforeDeparture", beforeDeparture);
                                        java.nio.file.Files.writeString(working.resolve("before-prepare-live.json"), coverage.toString());
                                        var request = imsng.player_to_player.util.JsonUtil.parseObject(
                                                java.nio.file.Files.readString(working.resolve("split-probe-depart")));
                                        sourceReload = imsng.player_to_player.util.JsonUtil.getBoolean(request, "reloadSource", false);
                                        if (MOVE_HOST && !ordinaryFullReady(beforeDeparture)) {
                                            java.nio.file.Files.writeString(working.resolve("split-probe-premature.json"), coverage.toString());
                                            throw new IllegalStateException("整组重载在普通FULL或保存链未完成时开始卸载");
                                        }
                                        observeFullReady(server, beforeDeparture);
                                    } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
                                    removed = true;
                                    var leaving = sourceReload ? new java.util.ArrayList<>(server.getPlayerList().getPlayers())
                                            : java.util.List.of(departing);
                                    for (var player : leaving) {
                                        imsng.player_to_player.group.SplitMonitor.onPlayerDisconnect(server, player);
                                        server.getPlayerList().remove(player);
                                    }
                                    System.out.println("SPLIT_PROBE_DEPARTED claims=" +
                                            imsng.player_to_player.group.GroupRuntime.claims().trackedKeysSnapshot().size());
                                }
                                if (sourceReload && !sourceResumed && java.nio.file.Files.isRegularFile(working.resolve("split-probe-resume"))) {
                                    try {
                                        var context = imsng.player_to_player.core.NodeContext.get();
                                        host = createPlayer(server, new com.mojang.authlib.GameProfile(context.clientId(), "SplitHost"),
                                                savedPlayer(working.resolve("split-probe-resume")), INITIAL_X, INITIAL_Z, 37);
                                        verifyPlayer(host, DESTINATION_X, DESTINATION_Z, 37);
                                        sourceResumed = true;
                                        stableClaimTicks = 0; previousClaims = -1;
                                        System.out.println("SPLIT_PROBE_SOURCE_RESUMED freshPlayer=true");
                                    } catch (Exception failure) { throw new IllegalStateException(failure); }
                                }
                                int claims = imsng.player_to_player.group.GroupRuntime.claims().trackedKeysSnapshot().size();
                                stableClaimTicks = claims == previousClaims ? stableClaimTicks + 1 : 0;
                                previousClaims = claims;
                                if (removed && sawFreeze && !imsng.player_to_player.group.GroupRuntime.isTickFrozen()) {
                                    try {
                                        if (MOVE_HOST && ((sourceReload && !sourceResumed) || stableClaimTicks < 30 || !ordinaryFullReady(ordinaryFullCoverage(server))
                                                || server.overworld().getChunkSource().getChunkNow(DESTINATION_X, DESTINATION_Z) == null)) return;
                                        if (server.getPlayerList().getPlayers().size() != 1)
                                            throw new IllegalStateException("留组主客户端丢失");
                                        var request = imsng.player_to_player.util.JsonUtil.parseObject(
                                                java.nio.file.Files.readString(working.resolve("split-probe-depart")));
                                        var regions = new java.util.ArrayList<imsng.player_to_player.registry.SplitRegion>();
                                        for (var value : request.getAsJsonArray("regions"))
                                            regions.add(imsng.player_to_player.registry.SplitRegion.fromJson(value.getAsJsonObject()));
                                        var activeClaims = imsng.player_to_player.group.GroupRuntime.claims().trackedKeysSnapshot();
                                        if (!sourceReload && activeClaims.stream().anyMatch(key -> regions.stream().anyMatch(region -> region.protects(key))))
                                            throw new IllegalStateException("离组区域仍残留claim");
                                        if (MOVE_HOST) {
                                            if (server.getPlayerList().getPlayers().get(0) != host)
                                                throw new IllegalStateException("原组玩家被替换");
                                            verifyPlayer(host, DESTINATION_X, DESTINATION_Z, 37);
                                            var memberFullDemand = new imsng.player_to_player.registry.SplitRegion("minecraft:overworld",
                                                    INITIAL_X - CLIENT_VIEW - 2, INITIAL_X + CLIENT_VIEW + 2,
                                                    INITIAL_Z - CLIENT_VIEW - 2, INITIAL_Z + CLIENT_VIEW + 2);
                                            if (activeClaims.stream().anyMatch(memberFullDemand::protects))
                                                throw new IllegalStateException("恢复源主仍占用离组玩家的渲染/FULL边缘");
                                        }
                                        if (MOVE_HOST && !fringeChecked && claims <= 1000) {
                                            // 625 个 FULL、光照、雕刻和生物群系必须保留。只允许清理已完成的结构起点。
                                            var source = server.overworld().getChunkSource();
                                            var starts = net.minecraft.world.level.chunk.ChunkStatus.STRUCTURE_STARTS;
                                            var fringeX = DESTINATION_X - 22;
                                            var pos = net.minecraft.world.level.ChunkPos.asLong(fringeX, DESTINATION_Z);
                                            var map = (imsng.player_to_player.mixin.ChunkMapSplitAccess) source.chunkMap;
                                            var before = map.player_to_player$updatingChunks().get(pos);
                                            if (before == null || before.getLastAvailable() != null || claims < 961)
                                                throw new IllegalStateException("原版传播槽丢失、旧内容残留或活动地形被清理");
                                            java.nio.file.Files.writeString(working.resolve("split-probe-idle"), "idle");
                                            if (java.nio.file.Files.isRegularFile(working.resolve("split-probe-reload-fringe"))) {
                                                var read = source.getChunkFuture(fringeX, DESTINATION_Z, starts, true).join();
                                                if (read.left().isEmpty() || read.left().get().getStatus() != starts)
                                                    throw new IllegalStateException("原版结构起点未能按需恢复");
                                                fringeChecked = true;
                                                java.nio.file.Files.writeString(working.resolve("split-probe-reloaded"), "ok");
                                            }
                                        }
                                        java.nio.file.Files.writeString(working.resolve("split-probe-committed"), "committed");
                                    } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
                                }
                                if (followerOnly && stableClaimTicks >= 40 && claims > 0 && ordinaryFullReady(ordinaryFullCoverage(server))
                                        && server.overworld().getChunkSource().getChunkNow(INITIAL_X, INITIAL_Z) != null) {
                                    if (!server.overworld().areEntitiesLoaded(new net.minecraft.world.level.ChunkPos(JOB).toLong())) return;
                                    try {
                                        verifyPlayer(host, INITIAL_X, INITIAL_Z, 23);
                                        verifyTransfer(server.overworld());
                                        if (!verifyMechanism(server.overworld(), working)) return;
                                        java.nio.file.Files.writeString(working.resolve("split-probe-follower-ready"), "ready");
                                    } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
                                }
                                if (REAL_CHUNKS && !moved && stableClaimTicks >= 10
                                        && server.overworld().getChunkSource().getChunkNow(INITIAL_X, INITIAL_Z) != null
                                        && System.currentTimeMillis() - created >= 3000) {
                                    if (MOVE_HOST) {
                                        // FULL holder 可能先于原版实体索引完成。两端都等到该列确已可见。
                                        if (!server.overworld().areEntitiesLoaded(new net.minecraft.world.level.ChunkPos(JOB).toLong())) return;
                                        if (server.overworld().getChunkSource().getChunkNow(INITIAL_X + 1, INITIAL_Z) == null) return;
                                        if (!seeded) { prepareTransfer(server.overworld()); return; }
                                        var poi = server.overworld().getPoiManager();
                                        if (poi.getType(JOB).isEmpty()) return;
                                        if (poi.take(type -> true, (type, pos) -> pos.equals(JOB), JOB, 1).isEmpty())
                                            throw new IllegalStateException("工作站票据未被成功占用");
                                        verifyTransfer(server.overworld());
                                    }
                                    if (SCENE.equals("MACHINE_SOURCES")) installScheduledDevices(server.overworld());
                                    if (SCENE.equals("MACHINE_LINK"))
                                        server.overworld().setBlockAndUpdate(new net.minecraft.core.BlockPos(2, 112, 2),
                                                net.minecraft.world.level.block.Blocks.BEACON.defaultBlockState());
                                    moved = true;
                                    var mover = MOVE_HOST ? host : departing;
                                    var target = SCENE.equals("END_ISLAND")
                                            ? server.getLevel(net.minecraft.world.level.Level.END) : server.overworld();
                                    mover.teleportTo(target, DESTINATION_X * 16.0 + 8, 100,
                                            DESTINATION_Z * 16.0 + 8, 0, 0);
                                    // 图形客户端确认传送后，首个移动包会推进原版区块跟踪位置；
                                    // 此探针没有渲染端，因此显式执行相同的 ServerChunkCache.move 入口。
                                    target.getChunkSource().move(mover);
                                    if (SCENE.equals("END_ISLAND")) {
                                        imsng.player_to_player.metadata.MetadataRuntime.setDragonAuthority(server, true);
                                    }
                                    System.out.println("SPLIT_PROBE_TELEPORTED claims=" +
                                            imsng.player_to_player.group.GroupRuntime.claims().trackedKeysSnapshot().size());
                                }
                                return;
                            }
                            installed = true;
                            try {
                                var context = imsng.player_to_player.core.NodeContext.get();
                                var memberId = java.util.UUID.randomUUID();
                                var working = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
                                followerOnly = java.nio.file.Files.isRegularFile(working.resolve("split-probe-follower.json"));
                                var permissions = new com.google.gson.JsonObject();
                                permissions.addProperty("groupId", context.groupId().toString());
                                var members = new com.google.gson.JsonArray();
                                var profiles = followerOnly
                                        ? java.util.List.of(new com.mojang.authlib.GameProfile(context.clientId(), "SplitMember"))
                                        : java.util.List.of(new com.mojang.authlib.GameProfile(context.clientId(), "SplitHost"),
                                            new com.mojang.authlib.GameProfile(memberId, "SplitMember"));
                                for (var profile : profiles) {
                                    var row = new com.google.gson.JsonObject();
                                    row.addProperty("uuid", profile.getId().toString()); row.addProperty("name", profile.getName());
                                    row.addProperty("level", 0);
                                    // 两个测试进程代表同一次控制登录。固定编号只由本地夹具下发。
                                    row.addProperty("playSession", "72566909-c3e0-4022-b05a-cbafdfc83c69");
                                    members.add(row);
                                    boolean initial = REAL_CHUNKS || profile.getId().equals(context.clientId());
                                    int chunkX = initial ? INITIAL_X : DESTINATION_X, chunkZ = initial ? INITIAL_Z : DESTINATION_Z;
                                    var saved = followerOnly ? savedPlayer(working.resolve("split-probe-follower.json")) : null;
                                    var player = createPlayer(server, profile, saved, chunkX, chunkZ,
                                            profile.getName().equals("SplitHost") ? 37 : 23);
                                    if (profile.getId().equals(memberId)) departing = player;
                                    else host = player;
                                }
                                if (SCENE.equals("RESPAWN")) {
                                    departing.setServerLevel(server.getLevel(net.minecraft.world.level.Level.END));
                                    departing.setPos(96.0, -147.31, 2.5);
                                    departing.setHealth(2);
                                } else if (!REAL_CHUNKS) {
                                    verifyUnloadedBoundary();
                                    verifyImposter(server.overworld());
                                    // getChunkFuture 在服务端主线程调用时由原版 managedBlock 等到结果。
                                    // 读取失败不能创建一个空区块。第二次读取才允许使用中心明确的缺块应答。
                                    var source = server.overworld().getChunkSource();
                                    var empty = net.minecraft.world.level.chunk.ChunkStatus.EMPTY;
                                    if (source.getChunkFuture(80, 80, empty, true).join().left().isPresent()
                                            || source.getChunkFuture(80, 80, empty, true).join().left().isEmpty())
                                        throw new IllegalStateException("损坏区块必须拒绝交付，并可在中心修正后重新申请");
                                    System.out.println("SPLIT_PROBE_RETRY invalidRejected=true nextLoad=true");
                                }
                                if (followerOnly) moved = true;
                                permissions.add("members", members);
                                // 模拟游戏连接先于本机 IPC 成员名单进入 JOIN。此时不能消费待恢复的冷却。
                                if (MOVE_HOST && followerOnly) imsng.player_to_player.group.PlayerCooldowns.joined(host);
                                imsng.player_to_player.group.LocalPermissions.updateFromJson(permissions);
                                if (MOVE_HOST) verifyCooldowns(working);
                                created = System.currentTimeMillis();
                                createdTick = server.getTickCount();
                                System.out.println("SPLIT_PROBE_READY players=" + server.getPlayerList().getPlayers().size());
                            } catch (Exception error) { throw new IllegalStateException(error); }
                        });
                    }
                    // 嵌入式连接不会经过原版网络 JOIN，显式进入与真实 JOIN 相同的冷却恢复入口。
                    // 检查原版物品管理器的剩余比例和到期边界，不能只检查 NBT 标签是否存在。
                    private void verifyCooldowns(java.nio.file.Path working) throws Exception {
                        var player = followerOnly ? host : departing;
                        var timers = player.getCooldowns();
                        var item = net.minecraft.world.item.Items.SHIELD;
                        if (!followerOnly) {
                            imsng.player_to_player.group.PlayerCooldowns.joined(player);
                            // 无图形客户端的源组探针直接模拟首登保护到期。
                            ((imsng.player_to_player.group.PlayerCooldowns.Holder) player).player_to_player$limitSpawnTicks(0);
                            timers.addCooldown(item, 2400);
                            for (int i = 0; i < 65; i++) timers.tick();
                            return;
                        }
                        var saved = savedPlayer(working.resolve("split-probe-follower.json"));
                        var span = saved.getCompound("player_to_player:cooldowns")
                                .getCompound("items").getIntArray("minecraft:shield");
                        if (span.length != 2 || span[0] != 2400 || span[1] <= 0 || span[1] > 2335)
                            throw new IllegalStateException("分离检查点缺少真实的部分冷却");
                        if (timers.getCooldownPercent(item, 0) != (float) span[1] / span[0])
                            throw new IllegalStateException("冷却显示比例发生跳变");
                        for (int i = 1; i < span[1]; ++i) timers.tick();
                        imsng.player_to_player.group.PlayerCooldowns.joined(player);
                        if (!timers.isOnCooldown(item)) throw new IllegalStateException("物品提前一刻可用");
                        timers.tick();
                        if (timers.isOnCooldown(item)) throw new IllegalStateException("物品冷却被延长或重复应用");
                        verifyProtection(player, saved);
                    }
                    private void verifyUnloadedBoundary() {
                        // 此场景只登记了两个玩家脚下的区块，未向原版挂任何玩家加载票据。
                        // 位移 9 格低于原版速度阈值，跨过东边界须由受管世界的检查主动纠正。
                        var claims = imsng.player_to_player.group.GroupRuntime.claims();
                        var before = claims.trackedKeysSnapshot();
                        var origin = host.position();
                        var channel = probeChannels.get(0);
                        host.connection.handleMovePlayer(new net.minecraft.network.protocol.game.ServerboundMovePlayerPacket.Pos(
                                origin.x + 9, origin.y, origin.z, false));
                        channel.runPendingTasks();
                        if (!host.position().equals(origin) || !before.equals(claims.trackedKeysSnapshot())
                                || channel.outboundMessages().stream().noneMatch(packet ->
                                   packet instanceof net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket correction
                                   && correction.getX() == origin.x && correction.getZ() == origin.z))
                            throw new IllegalStateException("越界移动未被纠正，或检查额外申请了区块");
                        System.out.println("SPLIT_PROBE_MOVEMENT corrected=true extraClaims=false");
                    }
                    private net.minecraft.nbt.CompoundTag savedPlayer(java.nio.file.Path marker) throws Exception {
                        var value = imsng.player_to_player.util.JsonUtil.parseObject(java.nio.file.Files.readString(marker));
                        return imsng.player_to_player.group.PlayerStateNbt.decodeValidated(
                                java.util.Base64.getDecoder().decode(value.get("playerData").getAsString()));
                    }
                    private net.minecraft.server.level.ServerPlayer createPlayer(net.minecraft.server.MinecraftServer server,
                            com.mojang.authlib.GameProfile profile, net.minecraft.nbt.CompoundTag saved, int chunkX, int chunkZ, int diamonds) {
                        var information = new net.minecraft.server.level.ClientInformation("en_us", CLIENT_VIEW,
                                net.minecraft.world.entity.player.ChatVisiblity.FULL, true, 0,
                                net.minecraft.world.entity.HumanoidArm.RIGHT, false, false);
                        var player = new net.minecraft.server.level.ServerPlayer(server, server.overworld(), profile, information);
                        var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
                        var channel = new io.netty.channel.embedded.EmbeddedChannel(connection);
                        probeChannels.add(channel);
                        channel.attr(net.minecraft.network.Connection.ATTRIBUTE_SERVERBOUND_PROTOCOL).set(
                                net.minecraft.network.ConnectionProtocol.PLAY.codec(net.minecraft.network.protocol.PacketFlow.SERVERBOUND));
                        channel.attr(net.minecraft.network.Connection.ATTRIBUTE_CLIENTBOUND_PROTOCOL).set(
                                net.minecraft.network.ConnectionProtocol.PLAY.codec(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND));
                        player.connection = new net.minecraft.server.network.ServerGamePacketListenerImpl(server, connection,
                                player, new net.minecraft.server.network.CommonListenerCookie(profile, 0, information));
                        if (saved != null) player.load(saved);
                        else {
                            player.setPos(chunkX * 16.0 + 8, 100, chunkZ * 16.0 + 8);
                            player.getInventory().setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, diamonds));
                            ((net.fabricmc.fabric.api.attachment.v1.AttachmentTarget) player).setAttached(progress, diamonds * 10 + 7);
                        }
                        server.getPlayerList().getPlayers().add(player); probePlayers.add(player);
                        if (REAL_CHUNKS) server.overworld().addNewPlayer(player);
                        else {
                            String dimension = SCENE.equals("RESPAWN") && profile.getName().equals("SplitMember")
                                    ? "minecraft:the_end" : "minecraft:overworld";
                            imsng.player_to_player.group.GroupRuntime.claims().claimWithRetry(
                                    new imsng.player_to_player.registry.ChunkKey(dimension, chunkX, chunkZ));
                        }
                        return player;
                    }
                    private void verifyPlayer(net.minecraft.server.level.ServerPlayer player, int chunkX, int chunkZ, int diamonds) {
                        if (player.chunkPosition().x != chunkX || player.chunkPosition().z != chunkZ)
                            throw new IllegalStateException("重建玩家位置未恢复: " + player.chunkPosition());
                        var item = player.getInventory().getItem(0);
                        if (!item.is(net.minecraft.world.item.Items.DIAMOND) || item.getCount() != diamonds)
                            throw new IllegalStateException("重建玩家背包哨兵未恢复");
                        int experience = ((net.fabricmc.fabric.api.attachment.v1.AttachmentTarget) player).getAttachedOrElse(progress, -1);
                        if (experience != diamonds * 10 + 7) throw new IllegalStateException("重建玩家持久附件丢失 " + experience);
                    }
                    private com.google.gson.JsonObject ordinaryFullCoverage(net.minecraft.server.MinecraftServer server) {
                        var result = new com.google.gson.JsonObject();
                        result.addProperty("tick", server.getTickCount());
                        int radius = server.getPlayerList().getViewDistance() + 2;
                        for (var player : server.getPlayerList().getPlayers()) {
                            var row = new com.google.gson.JsonObject();
                            int cx = player.chunkPosition().x, cz = player.chunkPosition().z, full = 0, saveFull = 0;
                            var missing = new com.google.gson.JsonArray();
                            var access = (imsng.player_to_player.mixin.ChunkMapSplitAccess) player.serverLevel().getChunkSource().chunkMap;
                            for (int x = cx - radius; x <= cx + radius; x++) for (int z = cz - radius; z <= cz + radius; z++) {
                                var holder = access.player_to_player$updatingChunks().get(net.minecraft.world.level.ChunkPos.asLong(x, z));
                                String reason = "missing_holder";
                                if (holder != null) {
                                    if (holder.getFullChunk() != null) full++;
                                    var saved = holder.getChunkToSave();
                                    if (!saved.isDone()) reason = "save_pending";
                                    else if (saved.isCompletedExceptionally() || saved.isCancelled()) reason = "save_failed";
                                    else {
                                        var chunk = saved.getNow(null);
                                        reason = chunk == null ? "no_chunk_to_save" : chunk.getStatus().toString();
                                        if (chunk != null && chunk.getStatus() == net.minecraft.world.level.chunk.ChunkStatus.FULL) saveFull++;
                                    }
                                    if (holder.getFullChunk() == null) reason += "/not_full_holder";
                                }
                                if (!reason.equals("minecraft:full")) missing.add(x + "," + z + ":" + reason);
                            }
                            row.addProperty("center", cx + "," + cz); row.addProperty("radius", radius);
                            row.addProperty("fullHolders", full); row.addProperty("fullChunkToSave", saveFull);
                            row.add("notReady", missing); result.add(player.getGameProfile().getName(), row);
                        }
                        return result;
                    }
                    private boolean ordinaryFullReady(com.google.gson.JsonObject coverage) {
                        int participants = 0;
                        for (var entry : coverage.entrySet()) {
                            if (!entry.getValue().isJsonObject()) continue;
                            participants++;
                            if (!entry.getValue().getAsJsonObject().getAsJsonArray("notReady").isEmpty()) return false;
                        }
                        return participants == (sourceResumed || followerOnly || (removed && !sourceReload && sawFreeze) ? 1 : 2);
                    }
                    private void observeFullReady(net.minecraft.server.MinecraftServer server, com.google.gson.JsonObject coverage) {
                        if (fullReadyWritten || followerOnly || !moved || !ordinaryFullReady(coverage)) return;
                        try {
                            var working = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
                            var ready = coverage.deepCopy();
                            ready.addProperty("fullReadyAt", System.currentTimeMillis());
                            if (MOVE_HOST) {
                                // 等原版完整视距稳定后再取边缘，避免把正在生成的相邻列误判为矿车触发。
                                verifyMinecartBoundary(server.overworld());
                                // 冷生成实测：即使将结构引用完全改成只读投影，后面的生物群系阶段仍会
                                // 取得自己的原版生成邻域。按真实完成阶段算并集，不能把整圈结构起点都算进收益。
                                var biome = net.minecraft.world.level.chunk.ChunkStatus.BIOMES;
                                var map = (imsng.player_to_player.mixin.ChunkMapSplitAccess) server.overworld().getChunkSource().chunkMap;
                                var covered = new java.util.HashSet<Long>();
                                int anchors = 0;
                                for (var holder : map.player_to_player$updatingChunks().values()) {
                                    var status = holder.getLastAvailableStatus();
                                    if (status == null || !status.isOrAfter(biome)) continue;
                                    anchors++;
                                    var pos = holder.getPos();
                                    int r = biome.getRange();
                                    for (int x = pos.x - r; x <= pos.x + r; x++)
                                        for (int z = pos.z - r; z <= pos.z + r; z++)
                                            covered.add(net.minecraft.world.level.ChunkPos.asLong(x, z));
                                }
                                var claims = imsng.player_to_player.group.GroupRuntime.claims().trackedKeysSnapshot();
                                long outside = claims.stream().filter(key -> !key.dimension().equals("minecraft:overworld")
                                        || !covered.contains(net.minecraft.world.level.ChunkPos.asLong(key.x(), key.z()))).count();
                                ready.addProperty("biomeCenters", anchors);
                                ready.addProperty("biomeFootprint", covered.size());
                                ready.addProperty("claimedOutsideBiomeFootprint", outside);
                            }
                            java.nio.file.Files.writeString(working.resolve("split-probe-full-ready.tmp"), ready.toString());
                            java.nio.file.Files.move(working.resolve("split-probe-full-ready.tmp"),
                                    working.resolve("split-probe-full-ready.json"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                            fullReadyWritten = true;
                        } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
                    }
                    private void writeDiagnostics(net.minecraft.server.MinecraftServer server, java.nio.file.Path working) {
                        try {
                            var output = new com.google.gson.JsonObject();
                            output.addProperty("moved", moved);
                            output.addProperty("elapsedMs", System.currentTimeMillis() - created);
                            output.addProperty("elapsedTicks", server.getTickCount() - createdTick);
                            output.addProperty("singleGroup", imsng.player_to_player.core.NodeContext.get().config().singleComputeGroup);
                            output.addProperty("frozen", imsng.player_to_player.group.GroupRuntime.isTickFrozen());
                            output.addProperty("serverView", server.getPlayerList().getViewDistance());
                            output.add("ordinaryFullCoverage", ordinaryFullCoverage(server));
                            var players = new com.google.gson.JsonArray();
                            for (var player : server.getPlayerList().getPlayers()) {
                                var row = new com.google.gson.JsonObject();
                                row.addProperty("name", player.getGameProfile().getName());
                                row.addProperty("chunkX", player.chunkPosition().x); row.addProperty("chunkZ", player.chunkPosition().z);
                                row.addProperty("requestedView", player.requestedViewDistance());
                                row.addProperty("spectator", player.isSpectator());
                                int radius = server.getPlayerList().getViewDistance()
                                        + net.minecraft.world.level.chunk.ChunkStatus.maxDistance() + 2;
                                row.addProperty("expandedDemand", (player.chunkPosition().x - radius) + ".."
                                        + (player.chunkPosition().x + radius) + "," + (player.chunkPosition().z - radius)
                                        + ".." + (player.chunkPosition().z + radius));
                                players.add(row);
                            }
                            output.add("players", players);
                            var holders = new java.util.HashMap<imsng.player_to_player.registry.ChunkKey,
                                    net.minecraft.server.level.ChunkHolder>();
                            var ticketStats = new java.util.TreeMap<String, int[]>();
                            int pendingUnloads = 0;
                            for (var level : server.getAllLevels()) {
                                String dimension = level.dimension().location().toString();
                                var access = (imsng.player_to_player.mixin.ChunkMapSplitAccess) level.getChunkSource().chunkMap;
                                pendingUnloads += access.player_to_player$pendingUnloads().size();
                                for (var holder : access.player_to_player$updatingChunks().values())
                                    holders.put(new imsng.player_to_player.registry.ChunkKey(dimension,
                                            holder.getPos().x, holder.getPos().z), holder);
                                for (var entry : ((imsng.player_to_player.mixin.DistanceManagerAccess)
                                        level.getChunkSource().chunkMap.getDistanceManager()).player_to_player$tickets().long2ObjectEntrySet()) {
                                    var position = new net.minecraft.world.level.ChunkPos(entry.getLongKey());
                                    for (var ticket : entry.getValue()) {
                                        String key = dimension + "/" + ticket.getType() + "/level=" + ticket.getTicketLevel();
                                        var stats = ticketStats.computeIfAbsent(key,
                                                ignored -> new int[]{0, position.x, position.x, position.z, position.z});
                                        stats[0]++; stats[1] = Math.min(stats[1], position.x); stats[2] = Math.max(stats[2], position.x);
                                        stats[3] = Math.min(stats[3], position.z); stats[4] = Math.max(stats[4], position.z);
                                    }
                                }
                            }
                            var tickets = new com.google.gson.JsonObject();
                            ticketStats.forEach((key, value) -> tickets.addProperty(key, java.util.Arrays.toString(value)));
                            output.add("ticketsCountMinXMaxXMinZMaxZ", tickets);
                            output.addProperty("updatingHolders", holders.size()); output.addProperty("pendingUnloads", pendingUnloads);
                            var remaining = new java.util.HashSet<>(imsng.player_to_player.group.GroupRuntime.claims().trackedKeysSnapshot());
                            output.addProperty("trackedClaims", remaining.size());
                            var islands = new com.google.gson.JsonArray();
                            while (!remaining.isEmpty()) {
                                var seed = remaining.iterator().next(); remaining.remove(seed);
                                var queue = new java.util.ArrayDeque<imsng.player_to_player.registry.ChunkKey>(); queue.add(seed);
                                int count = 0, full = 0, proto = 0, missing = 0;
                                int minX = seed.x(), maxX = seed.x(), minZ = seed.z(), maxZ = seed.z();
                                var statuses = new java.util.TreeMap<String, Integer>();
                                while (!queue.isEmpty()) {
                                    var key = queue.removeFirst(); count++;
                                    minX = Math.min(minX, key.x()); maxX = Math.max(maxX, key.x());
                                    minZ = Math.min(minZ, key.z()); maxZ = Math.max(maxZ, key.z());
                                    var holder = holders.get(key);
                                    if (holder == null) missing++;
                                    else {
                                        if (holder.getFullChunk() != null) full++; else proto++;
                                        String status = String.valueOf(holder.getLastAvailableStatus()) + "/ticket=" + holder.getTicketLevel();
                                        statuses.merge(status, 1, Integer::sum);
                                    }
                                    for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                                        if (dx == 0 && dz == 0) continue;
                                        var neighbor = new imsng.player_to_player.registry.ChunkKey(key.dimension(), key.x() + dx, key.z() + dz);
                                        if (remaining.remove(neighbor)) queue.add(neighbor);
                                    }
                                }
                                var island = new com.google.gson.JsonObject();
                                island.addProperty("dimension", seed.dimension()); island.addProperty("count", count);
                                island.addProperty("bounds", minX + ".." + maxX + "," + minZ + ".." + maxZ);
                                island.addProperty("fullHolders", full); island.addProperty("protoOrPendingHolders", proto);
                                island.addProperty("claimsWithoutUpdatingHolder", missing);
                                var histogram = new com.google.gson.JsonObject(); statuses.forEach(histogram::addProperty);
                                island.add("statusAndTicketLevel", histogram); islands.add(island);
                            }
                            output.add("eightNeighborClaimIslands", islands);
                            // Windows 上父进程 Files.copy 打开的源文件可能暂时禁止写入和替换。
                            // 每秒一个不可变快照，先关闭临时文件再发布。探针运行时间有上限。
                            var name = String.format(java.util.Locale.ROOT, "split-probe-diagnostics-%%010d.json",
                                    server.getTickCount());
                            var temporary = java.nio.file.Files.writeString(working.resolve("split-probe-diagnostics.tmp"), output.toString());
                            java.nio.file.Files.move(temporary, working.resolve(name), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                        } catch (Exception failure) { throw new IllegalStateException("分离探针状态采集失败", failure); }
                    }
                }
                """.formatted(realChunks, scenario.moveHost(), scenario.initialX(), scenario.initialZ(),
                        scenario.destinationX(), scenario.destinationZ(), scenario.viewDistance(), scenario.scene())
                        .replace("/* IMPOSTER_PROBE */", ImposterProbe.SOURCE)
                        .replace("/* DIRECTION_PROBE */", DirectionProbe.SOURCE)
                        .replace("/* RESPAWN_PROBE */", RespawnProbe.SOURCE)
                        .replace("/* INVENTORY_PROBE */", InventoryProbe.SOURCE)
                        .replace("/* MACHINE_SOURCES */", MachineSourcesFixture.SOURCE)
                .replace("/* COMBAT_PROBE */", CombatProbe.SOURCE)
                        .replace("/* MINECART_PROBE */", MinecartBoundaryProbe.SOURCE), StandardCharsets.UTF_8);
        RuntimeLaunchCommand.DevelopmentSpec development = JsonUtil.readFile(
                Path.of(System.getProperty("p2p.worker.developmentSpec")), RuntimeLaunchCommand.DevelopmentSpec.class);
        Path classes = root.resolve("fixture-classes");
        Files.createDirectories(classes);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "17", "-encoding", "UTF-8",
                "-classpath", development.classpath(), "-d", classes.toString(), source.toString()));
        List<String> deviceMixins = switch (scenario.scene()) {
            case MACHINE_LINK -> List.of("RemoteMachineProbe");
            case MACHINE_SOURCES -> List.of("ScheduledDeviceProbe", "FluidDeviceProbe", "MobileDeviceProbe", "BeeLookupProbe");
            default -> List.of();
        };
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry("fabric.mod.json"));
            output.write("""
                    {"schemaVersion":1,"id":"p2p_split_probe","version":"1.0.0","environment":"server",
                     "entrypoints":{"main":["splitfixture.SplitProbe"]},"depends":{"fabricloader":">=0.15.0"}%s}
                    """.formatted(!deviceMixins.isEmpty()
                    ? ",\"mixins\":[\"test-device.mixins.json\"]" : "").getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
            if (!deviceMixins.isEmpty()) {
                output.putNextEntry(new JarEntry("test-device.mixins.json"));
                output.write("""
                        {"required":true,"package":"imsng.player_to_player.runtime.probe","compatibilityLevel":"JAVA_17",
                         "mixins":%s,"injectors":{"defaultRequire":1}}
                        """.formatted(JsonUtil.GSON.toJson(deviceMixins)).getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
                for (String mixin : deviceMixins) {
                    String path = "imsng/player_to_player/runtime/probe/" + mixin + ".class";
                    output.putNextEntry(new JarEntry(path));
                    try (var probe = SplitMonitorProcessSmokeTest.class.getResourceAsStream("/" + path)) {
                        java.util.Objects.requireNonNull(probe).transferTo(output);
                    }
                    output.closeEntry();
                }
            }
            output.putNextEntry(new JarEntry("splitfixture/SplitProbe.class"));
            output.write(Files.readAllBytes(classes.resolve("splitfixture/SplitProbe.class")));
            output.closeEntry();
        }
    }
}
