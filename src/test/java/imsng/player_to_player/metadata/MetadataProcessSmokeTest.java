package imsng.player_to_player.metadata;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.env.EnvironmentPreflightInfo;
import imsng.player_to_player.env.EnvironmentScanner;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.runtime.*;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 三个真实 Fabric/Minecraft JVM 的元数据冒烟。中心与两个 WorkerBootstrap 均运行生产
 * 代码；测试仅模拟图形客户端父进程的控制连接及 IPC 桥，并用 server-only 观测模组
 * 在服务器线程读取实际运行对象。不会把本机网络延迟描述为逐 tick 全网一致。
 */
@EnabledIfSystemProperty(named = "p2p.metadata.smoke", matches = "true")
class MetadataProcessSmokeTest {
    private final Path root = Path.of("build", "metadata-smoke", Long.toString(System.currentTimeMillis())).toAbsolutePath();
    private RuntimeLaunchCommand.DevelopmentSpec development;
    private Class<?> machineProbe;
    private String portalRoute;
    private int portalStacks;

    @Test void liveMergeKeepsHostAndIncomingRedstoneClocksDistinct() throws Exception {
        machineProbe = MergeClockProbe.class;
        runTwoGroups(true, false);
    }

    @ParameterizedTest(name = "跨组下界门同时接收 {0} 个掉落物实体")
    @ValueSource(ints = {1, 64})
    void portalItemTriggersARealMergeWithTheOtherGroupsNetherExit(int stacks) throws Exception {
        runPortal("nether", stacks);
    }

    @ParameterizedTest(name = "下界返回主世界同时接收 {0} 个掉落物实体")
    @ValueSource(ints = {1, 64})
    void returningPortalItemsUseTheOverworldSearchArea(int stacks) throws Exception {
        runPortal("reverse", stacks);
    }

    @ParameterizedTest(name = "跨组末地门同时接收落沙和 {0} 个掉落物实体")
    @ValueSource(ints = {1, 64})
    void sandAndItemsDriveAnEndReceiverThroughARealGroupMerge(int stacks) throws Exception {
        runPortal("end", stacks);
    }

    @ParameterizedTest(name = "末地门触地分支、源端漏斗和目标端同时接收 {0} 个掉落物实体")
    @ValueSource(ints = {1, 64})
    void landingSandAndSourceComparatorSurviveARealGroupMerge(int stacks) throws Exception {
        runPortal("landing", stacks);
    }

    private void runPortal(String route, int stacks) throws Exception {
        machineProbe = PortalBridgeProbe.class;
        portalRoute = route;
        portalStacks = stacks;
        runTwoGroups(true, false);
    }

    /**
     * 用原版 chunks.dat 发起无人接管。观察模组只在原版已加载且允许实体 tick 后投放
     * 掉落物，不能用测试代码先 getChunk 或加票据把接管逻辑的缺陷掩盖掉。
     */
    @Test
    void centerTicksForcedChunkWithoutPlayersAndReturnsItOnRoleRequest() throws Exception {
        checkIdleSimulation(false, true);
    }

    @Test
    void mismatchedComputeModsKeepForcedTicketsWithoutGeneratingOrSimulatingAtTheCenter() throws Exception {
        checkIdleSimulation(true, true);
    }

    @Test
    void explicitlyPausedCenterStillAssignsTheSavedForcedChunkToTheReturningPlayer() throws Exception {
        checkIdleSimulation(false, false);
    }

    private void checkIdleSimulation(boolean differentMods, boolean enabled) throws Exception {
        Files.createDirectories(root);
        development = JsonUtil.readFile(Path.of(System.getProperty("p2p.worker.developmentSpec")),
                RuntimeLaunchCommand.DevelopmentSpec.class);
        Path fixture = createObserverFixture();
        Path centerRoot = root.resolve("idle-center");
        Files.createDirectories(centerRoot.resolve("mods"));
        if (differentMods) {
            // 用无入口的元数据样本区分计算服与中心的角色清单。观察游戏的探针仍由两端共用。
            imsng.player_to_player.env.pack.PackPlanTest.mod(centerRoot,
                    "server_client-machines", "worker_machines", "server", "");
        }
        Files.copy(fixture, centerRoot.resolve("mods/metadata-observer.jar"));
        Files.writeString(centerRoot.resolve("eula.txt"), "eula=true\n");
        Files.writeString(centerRoot.resolve("server.properties"), "server-ip=127.0.0.1\nserver-port=0"
                + "\nonline-mode=false\nview-distance=2\nsimulation-distance=2\nmax-tick-time=-1\nlevel-seed=817024\n");
        Files.createDirectories(centerRoot.resolve("player-to-player"));
        GlobalConfig config = new GlobalConfig();
        config.mode = "server";
        config.controlPort = 0;
        config.serverActsAsRelay = false;
        config.geekbenchLookupEnabled = false;
        config.simulateWhenEmpty = enabled;
        config.nonEnvironmentPaths.addAll(List.of("metadata-smoke-status.json", "metadata-smoke-status.tmp",
                "metadata-idle-probe", "console.log"));
        config.save(centerRoot.resolve("player-to-player/config.json"));
        Path data = Files.createDirectories(centerRoot.resolve("world/data"));
        long chunk = ChunkPos.asLong(57, -43);
        CompoundTag forced = new CompoundTag();
        forced.putLongArray("Forced", new long[]{chunk});
        CompoundTag file = new CompoundTag();
        file.putInt("DataVersion", 3700); // 1.20.4
        file.put("data", forced);
        NbtIo.writeCompressed(file, data.resolve("chunks.dat"));
        Files.writeString(centerRoot.resolve("metadata-idle-probe"), Long.toString(chunk));

        Path log = centerRoot.resolve("console.log");
        Path status = centerRoot.resolve("metadata-smoke-status.json");
        Process center = launchCenter(centerRoot);
        try {
            if (differentMods || !enabled) {
                waitUntil("中心服完成清单检查与空服观测", Duration.ofSeconds(90), () -> {
                    if (!center.isAlive()) throw new IllegalStateException("中心提前退出 " + center.exitValue());
                    return observed(centerRoot, "sample") >= 24;
                });
                var initial = JsonUtil.readFile(status, JsonObject.class);
                assertTrue(initial.get("forced").getAsBoolean());
                assertEquals(0, initial.get("itemTicks").getAsInt(), "中心无权接管时不得演算未知机器");
                assertFalse(tail(log).contains("[idle-start]"), "中心不得在首份角色清单就绪前接管");
                int port = boundControlPort(centerRoot);
                try (WorkerNode joining = new WorkerNode("returning", port, preflight(port), fixture)) {
                    joining.reconnect();
                    var query = new JsonObject();
                    query.addProperty("groupId", joining.id.toString());
                    query.addProperty("dimension", "minecraft:overworld");
                    query.addProperty("x", 57);
                    query.addProperty("z", -43);
                    var reply = joining.remote.request(ControlMessage.of(MessageType.IDLE_TICKETS, query))
                            .get(15, TimeUnit.SECONDS);
                    assertFalse(reply.json().get("retry").getAsBoolean());
                    assertEquals("minecraft:overworld;57;-43", reply.json().getAsJsonArray("forced").get(0).getAsString());
                    var claim = joining.remote.request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, query))
                            .get(15, TimeUnit.SECONDS);
                    assertTrue(claim.json().get("granted").getAsBoolean());
                    assertFalse(claim.json().get("hasServerData").getAsBoolean(), "不能用中心的地形生成器先创建此列");
                }
                return;
            }
            waitUntil("中心服接管无人区块并推进原版掉落物", Duration.ofSeconds(150), () -> {
                if (!center.isAlive()) throw new IllegalStateException("中心提前退出 " + center.exitValue());
                try {
                    JsonObject sample = JsonUtil.readFile(status, JsonObject.class);
                    return sample != null && JsonUtil.getLong(sample, "itemTicks", 0) >= 15
                            && JsonUtil.getBoolean(sample, "forced", false)
                            && JsonUtil.getInt(sample, "players", -1) == 0;
                } catch (IOException busy) {
                    return false;
                }
            });
            String started = tail(log);
            assertTrue(started.contains("[idle-start]") || started.contains("中心服已接管无人区块"), started);
            JsonObject report = JsonUtil.readFile(status, JsonObject.class);
            assertTrue(report.get("loginColumnIsolated").getAsBoolean(),
                    "挂起中心的临时实体列应在接管前卸载，不能向磁盘回写空列");
            center.getOutputStream().write("forceload query\n".getBytes(StandardCharsets.UTF_8));
            center.getOutputStream().flush();
            waitUntil("控制台查询包含无人强加载区块", Duration.ofSeconds(10),
                    () -> tail(log).contains("[57, -43]"));
            int controlPort = boundControlPort(centerRoot);
            EnvironmentPreflightInfo environment = preflight(controlPort);
            try (WorkerNode joining = new WorkerNode("returning", controlPort, environment, fixture)) {
                // 建立正式控制会话并请求角色，确认无需游戏客户端也能完成中心交回。
                joining.reconnect();
                waitUntil("中心服完成交回", Duration.ofSeconds(90), () -> {
                    String output = tail(log);
                    return output.contains("[idle-return]") || output.contains("中心服已交回无人区块");
                });
                // 不能仅根据日志判定成功。使用真正的归属、下发路径读回持久化的同一个实体。
                var query = new JsonObject();
                query.addProperty("groupId", joining.id.toString());
                query.addProperty("dimension", "minecraft:overworld");
                query.addProperty("x", 57);
                query.addProperty("z", -43);
                var assigned = joining.remote.request(ControlMessage.of(MessageType.IDLE_TICKETS, query))
                        .get(15, TimeUnit.SECONDS);
                assertEquals(MessageType.IDLE_TICKETS, assigned.type());
                assertFalse(assigned.json().get("retry").getAsBoolean());
                assertEquals("minecraft:overworld;57;-43", assigned.json().getAsJsonArray("forced").get(0).getAsString());
                var claim = joining.remote.request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, query))
                        .get(15, TimeUnit.SECONDS);
                assertTrue(claim.json().get("granted").getAsBoolean());
                assertTrue(claim.json().get("hasServerData").getAsBoolean());
                var dataReply = joining.remote.request(ControlMessage.of(MessageType.CHUNK_DATA_REQUEST, query))
                        .get(15, TimeUnit.SECONDS);
                assertEquals(MessageType.CHUNK_DATA, dataReply.type());
                CompoundTag saved = NbtIo.readCompressed(new ByteArrayInputStream(dataReply.binary()),
                        net.minecraft.nbt.NbtAccounter.create(64L * 1024 * 1024));
                var state = saved.getCompound("player_to_player:state");
                assertTrue(state.getCompound("tickets").getBoolean("forced"));
                var portals = state.getCompound("tickets").getList("portals", 10);
                assertEquals(1, portals.size());
                int remaining = portals.getCompound(0).getInt("remaining");
                assertTrue(remaining > 0 && remaining <= 285);
                report.addProperty("portalRemaining", remaining);
                var entities = state.getCompound("entities").getList("Entities", 10);
                UUID item = UUID.fromString(report.get("itemId").getAsString());
                var stored = entities.stream().map(CompoundTag.class::cast)
                        .filter(entity -> entity.getUUID("UUID").equals(item)).findFirst().orElseThrow();
                assertTrue(stored.getShort("Age") >= 15);
                // 这件物品由无人接管探针全新生成且从未合堆。真实存档年龄与内存实体刻数
                // 应当来自同一完整刻，不能在撤掉活动票据之后才查找实体顺序和运动相位。
                var actor = state.getCompound("timing").getList("actors", 10).stream().map(CompoundTag.class::cast)
                        .filter(row -> row.getUUID("uuid").equals(item)).findFirst().orElseThrow();
                assertEquals(stored.getShort("Age"), actor.getInt("ticks"));
                assertTrue(actor.contains("groundPhase", net.minecraft.nbt.Tag.TAG_BYTE)
                        && actor.getByte("groundPhase") >= 0 && actor.getByte("groundPhase") < 4);
                report.addProperty("returnedItemTicks", actor.getInt("ticks"));
                report.addProperty("groundPhase", actor.getByte("groundPhase"));
                report.addProperty("result", "passed");
                Files.writeString(root.resolve("idle-result.json"), report.toString(), StandardCharsets.UTF_8);
            }
        } catch (Throwable failure) {
            throw new AssertionError("无人强加载冒烟失败，日志目录 " + root + "\n" + tail(log), failure);
        } finally {
            try { center.getOutputStream().write("stop\n".getBytes(StandardCharsets.UTF_8)); center.getOutputStream().flush(); }
            catch (IOException ignored) { }
            stopProcess(center);
        }
    }

    @Test
    void centerAndTwoComputeGroupsConvergeRecoverGapsAndFreezeOnDisconnect() throws Exception {
        runTwoGroups(false);
    }

    @Test
    void failedPresyncFallsBackToFrozenTransferWithOnlyDeadPlayer() throws Exception {
        runTwoGroups(true);
    }

    private void runTwoGroups(boolean testBoundary) throws Exception {
        runTwoGroups(testBoundary, false);
    }

    /** 使用真实世界、原版保存器和独立的 Fabric 附件，不在测试进程里伪造缓存。 */
    @Test void authorizedSavedDataSurvivesConcurrentGroupsCenterSaveAndColdTakeover() throws Exception {
        runTwoGroups(false, true);
    }

    /** 单独开启实时共享以核对地图号段、计分板和命令存储，同时保留默认关闭的兼容性用例。 */
    private boolean sharedDocuments;
    @Test void sharedSavedDataSurvivesConcurrentGroupsCenterSaveAndColdTakeover() throws Exception {
        sharedDocuments = true;
        runTwoGroups(false, true);
        verifyDocumentsAfterRestart();
    }

    @Test void sharedDocumentsAlsoAllowFrozenBoundaryHandoff() throws Exception {
        sharedDocuments = true;
        runTwoGroups(true, false);
    }

    private void verifyDocumentsAfterRestart() throws Exception {
        Path center = root.resolve("center");
        Path world = center.resolve("world");
        int reserved = saved(world, "data/idcounts.dat").getInt("map");
        assertEquals(21, saved(world, "data/data.dat").getInt("progress"));
        assertEquals(77, saved(world, "data/last_minute.dat").getInt("progress"));
        Files.move(center.resolve("metadata-smoke-status.json"), root.resolve("before-restart.json"));
        Files.move(center.resolve("console.log"), root.resolve("before-restart.log"));
        Process restarted = launchCenter(center);
        try {
            waitUntil("中心重启后再次接管原存档", Duration.ofSeconds(120), () -> {
                if (!restarted.isAlive()) throw new IllegalStateException("中心重启失败");
                return observed(center, "controlPort") > 0;
            });
            int port = boundControlPort(center);
            try (var node = new WorkerNode("restored", port, preflight(port), root.resolve("metadata-observer.jar"))) {
                node.start(true);
                waitUntil("重启后重建原版命名空间和计分项", Duration.ofSeconds(10),
                        () -> observed(node.working, "score") == 77 && observed(node.working, "storage") == 31
                                && observed(node.working, "data") == 21 && observed(node.working, "side") == 1);
                assertEquals(2688, queryMap(node.working, 0));
                perform(node.working, 1042);
                assertTrue(observed(node.working, "mapId") > reserved, "不能重新分配停服前已经下发的号段");
            }
        } finally {
            try {
                restarted.getOutputStream().write("stop\n".getBytes(StandardCharsets.UTF_8));
                restarted.getOutputStream().flush();
            } catch (IOException ignored) { }
            stopProcess(restarted);
        }
    }

    private void runTwoGroups(boolean testBoundary, boolean documents) throws Exception {
        Files.createDirectories(root);
        development = JsonUtil.readFile(Path.of(System.getProperty("p2p.worker.developmentSpec")),
                RuntimeLaunchCommand.DevelopmentSpec.class);
        Path fixture = createObserverFixture(documents);
        Path centerRoot = root.resolve("center");
        Files.createDirectories(centerRoot.resolve("mods"));
        Files.copy(fixture, centerRoot.resolve("mods/metadata-observer.jar"));
        createScheduledFunction(centerRoot.resolve("world/datapacks/smoke"));
        Files.writeString(centerRoot.resolve("eula.txt"), "eula=true\n");
        Files.writeString(centerRoot.resolve("server.properties"), "server-ip=127.0.0.1\nserver-port=0"
                + "\nonline-mode=false\nview-distance=2\nsimulation-distance=2\nmax-tick-time=-1\nlevel-seed=817024\n");
        Files.createDirectories(centerRoot.resolve("player-to-player"));
        GlobalConfig config = new GlobalConfig();
        config.mode = "server"; config.controlPort = 0; config.serverActsAsRelay = false;
        config.geekbenchLookupEnabled = false;
        config.nonEnvironmentPaths.add("metadata-smoke-status.json");
        config.nonEnvironmentPaths.add("metadata-smoke-status.tmp");
        config.nonEnvironmentPaths.add("console.log");
        config.nonEnvironmentPaths.add("metadata-split-probe");
        config.sharedWorldDocuments = sharedDocuments;
        if (documents) {
            config.nonEnvironmentPaths.add("audit.request");
            config.environmentUploadPaths = List.of("world/data/data.dat", "world/data/fabric_attachments.dat",
                    "world/data/last_minute.dat", "world/data/remote_counter.dat",
                    "world/DIM-1/data", "world/data/map_widgets.dat");
            config.environmentSingleWriterPaths = List.of("world/data", "world/DIM-1/data");
            // 只由计算服安装的模组，中心世界上只有落盘内容，没有任何对应的 Java 对象。
            var file = new CompoundTag();
            file.putInt("DataVersion", 3700);
            var original = new CompoundTag();
            original.putInt("progress", 10);
            original.putInt("side", 0);
            file.put("data", original);
            NbtIo.writeCompressed(file, Files.createDirectories(centerRoot.resolve("world/data")).resolve("remote_counter.dat"));
        }
        config.save(centerRoot.resolve("player-to-player/config.json"));

        Process center = launchCenter(centerRoot);
        WorkerNode first = null, second = null;
        JsonObject report = new JsonObject();
        try {
            waitUntil("中心服务端启动", Duration.ofSeconds(120), () -> {
                if (!center.isAlive()) throw new IllegalStateException("中心服务端提前退出: " + center.exitValue());
                return Files.isRegularFile(centerRoot.resolve("metadata-smoke-status.json"));
            });
            int controlPort = boundControlPort(centerRoot);
            EnvironmentPreflightInfo environment = preflight(controlPort);
            first = new WorkerNode("first", controlPort, environment, fixture);
            second = new WorkerNode("second", controlPort, environment, fixture);
            // 无图形玩家的夹具不会自动产生首次落点。让两个独立组使用真实的远端玩家存档，
            // 不以绕开相邻冷启动协调的方式强制创建两个占用同一出生点的组。
            var location = net.minecraft.nbt.TagParser.parseTag(
                    "{Dimension:\"minecraft:overworld\",Pos:[8192.5d,74.0d,8192.5d]}");
            location.putUUID("UUID", second.id);
            var playerFiles = Files.createDirectories(centerRoot.resolve("world/playerdata"));
            net.minecraft.nbt.NbtIo.writeCompressed(location, playerFiles.resolve(second.id + ".dat"));
            first.start(documents || sharedDocuments);
            second.start(documents || sharedDocuments);
            WorkerNode a = first, b = second;
            assertNotEquals(a.id, b.id);
            a.sync(); b.sync();
            if (documents) {
                verifySharedDocuments(a, b, centerRoot, controlPort, fixture, playerFiles);
                return;
            }
            if (testBoundary) {
                verifyBoundaryTransfer(a, b);
                return;
            }
            a.command("gamerule doDaylightCycle false");
            a.command("time set 1000");
            waitUntil("两组初始昼夜一致", Duration.ofSeconds(20), () -> a.dayTime() == 1000 && b.dayTime() == 1000);
            // 两个真实 worker 从版本 0 竞争一次余额转移，先后顺序不固定，但只能有一个成功。
            UUID left = UUID.randomUUID(), right = UUID.randomUUID();
            String firstWrite = globalOperation(a, left, 0, 43);
            String secondWrite = globalOperation(b, right, 0, 75);
            String outcomeA = globalResult(a, firstWrite);
            String outcomeB = globalResult(b, secondWrite);
            assertEquals(Set.of("COMMITTED", "CONFLICT"), Set.of(outcomeA, outcomeB));
            boolean firstWon = outcomeA.equals("COMMITTED");
            WorkerNode loser = firstWon ? b : a;
            int balance = firstWon ? 43 : 75;
            waitUntil("两个计算服都应用了同一份全局文档", Duration.ofSeconds(15),
                    () -> globalBalance(a) == balance && globalBalance(b) == balance);
            String duplicate = globalOperation(loser, firstWon ? left : right, 0, balance);
            assertEquals("REPLAYED", globalResult(loser, duplicate));
            UUID combined = UUID.randomUUID();
            String updated = globalOperation(loser, combined, 1, 61);
            assertEquals("COMMITTED", globalResult(loser, updated));
            waitUntil("输掉竞争的一方可以在最新版本提交新值", Duration.ofSeconds(15),
                    () -> globalBalance(a) == 61 && globalBalance(b) == 61);
            // 两份文档不能部分生效。另一个真实计算端用相同操作重试，必须得到原回执。
            var winner = firstWon ? a : b;
            assertEquals("REPLAYED", globalResult(winner, globalOperation(winner, combined, 1, 61)));
            assertEquals("CONFLICT", globalResult(winner, globalOperation(winner, UUID.randomUUID(), 1, 59)));
            assertEquals(61, globalBalance(a));
            assertEquals(61, globalBalance(b));
            // 最新修订号正确且单份金额非负，但 62 + 已支付的 39 不守恒。
            // 只发一份文档也必须走中心登记的联合校验，随后仍能原样重放之前的成功事务。
            String invalid = globalResult(winner, globalOperation(winner, UUID.randomUUID(), 2, 62));
            assertTrue(invalid.contains("InvariantViolation") && invalid.contains("testmod:conservation"), invalid);
            assertEquals("REPLAYED", globalResult(loser, globalOperation(loser, combined, 1, 61)));
            assertEquals(61, globalBalance(a));
            assertEquals(61, globalBalance(b));
            report.addProperty("modInvariantChecked", true);
            report.addProperty("modBatchChecked", true);
            report.addProperty("modLedgerBalance", 61);

            // 在计算服执行原版计数，检查线上采样，不允许测试代理替换 METADATA_EVENT 的任何字段。
            Files.createFile(a.working.resolve("many-zombies"));
            Files.createFile(a.working.resolve("sample-spawns"));
            Files.createFile(b.working.resolve("sample-spawns"));
            waitUntil("原版采样排除了持久实体，且两个计算进程都已上报", Duration.ofSeconds(18),
                    () -> a.observedMonsters == 155 && b.observedMonsters == 0);
            Files.createFile(b.working.resolve("require-spawn-limit"));
            waitUntil("另一组超额后本组主世界不能继续生成怪物", Duration.ofSeconds(18),
                    () -> Files.exists(b.working.resolve("spawn-limited")));
            Files.delete(a.working.resolve("many-zombies"));
            waitUntil("本轮重新计数后只剩不占自然上限的持久实体", Duration.ofSeconds(18),
                    () -> a.observedMonsters == 0);
            waitUntil("释放额度后能重新自然生成", Duration.ofSeconds(18),
                    () -> Files.exists(b.working.resolve("spawn-restored")));
            Files.delete(a.working.resolve("sample-spawns"));
            Files.delete(b.working.resolve("sample-spawns"));
            report.addProperty("spawnCountedZombies", 155);
            report.addProperty("spawnQuotaChecked", true);
            waitUntil("两端首次强加载清单", Duration.ofSeconds(20), () -> a.ticketsReady && b.ticketsReady);
            center.getOutputStream().write("forceload query -1 -17\n".getBytes(StandardCharsets.UTF_8));
            center.getOutputStream().flush();
            waitUntil("控制台查询并等待两个真实计算端答复", Duration.ofSeconds(12), () ->
                    a.queries.get() > 0 && b.queries.get() > 0
                            && tail(centerRoot.resolve("console.log")).contains("[-1, -2]"));

            long started = System.nanoTime();
            ControlMessage add = a.commandRequest("time add 1000");
            assertAccepted(a.remote.request(add).get(15, TimeUnit.SECONDS));
            assertAccepted(a.remote.request(add).get(15, TimeUnit.SECONDS));
            waitUntil("非幂等指令仅执行一次并传播两组", Duration.ofSeconds(20), () -> a.dayTime() == 2000 && b.dayTime() == 2000);
            report.addProperty("twoGroupPropagationMillis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            assertEquals(2000, a.snapshot().data().getLong("DayTime"));

            int beforeSnapshots = a.snapshotRequests.get();
            int beforeCatchup = a.catchupRequests.get();
            int beforeCatchupReplies = a.catchupReplies.get();
            int beforeFallbacks = a.catchupSnapshotFallbacks.get();
            a.dropNextPatch.set(true);
            b.command("time add 100");
            waitUntil("注入丢弃一个元数据补丁", Duration.ofSeconds(10), () -> !a.dropNextPatch.get());
            b.command("time add 100");
            waitUntil("版本缺口发起补齐请求并恢复", Duration.ofSeconds(20),
                    () -> a.catchupRequests.get() > beforeCatchup && a.catchupReplies.get() > beforeCatchupReplies
                            && a.dayTime() == 2200 && b.dayTime() == 2200 && a.ready() && b.ready());
            MetadataSnapshot gapState = a.snapshot();
            waitUntil("缺口补齐后两组确认同一任期和连续版本", Duration.ofSeconds(15),
                    () -> a.version() >= gapState.version() && a.version() == b.version()
                            && a.term() == gapState.term() && b.term() == gapState.term()
                            && a.ready() && b.ready());
            report.addProperty("gapSnapshotRequests", a.snapshotRequests.get() - beforeSnapshots);
            report.addProperty("gapCatchupRequests", a.catchupRequests.get() - beforeCatchup);
            report.addProperty("gapSnapshotFallbacks", a.catchupSnapshotFallbacks.get() - beforeFallbacks);

            // 两组建立时已经推进过任期，版本0不在当前连续补丁窗口内；单独验证服务端
            // 回退完整快照，而不是让一次成功的近距离补齐掩盖日志窗口不足的恢复路径。
            assertTrue(gapState.version() > 0);
            JsonObject oldHistory = MetadataService.header(gapState);
            oldHistory.addProperty("worldId", gapState.worldId());
            oldHistory.addProperty("term", gapState.term());
            oldHistory.addProperty("version", 0L);
            ControlMessage fallback = a.remote.request(ControlMessage.of(MessageType.METADATA_CATCHUP, oldHistory))
                    .get(15, TimeUnit.SECONDS);
            assertEquals(MessageType.METADATA_SNAPSHOT, fallback.type(), fallback.json().toString());
            MetadataSnapshot fallbackState = MetadataWire.snapshotFromTag(MetadataWire.decode(fallback.binary()));
            assertEquals(gapState.worldId(), fallbackState.worldId());
            assertEquals(gapState.term(), fallbackState.term());
            assertTrue(fallbackState.version() >= gapState.version());
            assertEquals(2200, fallbackState.data().getLong("DayTime"));
            report.addProperty("oldHistorySnapshotFallback", true);

            a.command("bossbar add p2p:smoke \"Metadata smoke\"");
            waitUntil("Boss 血条在两组创建运行对象", Duration.ofSeconds(15),
                    () -> a.bossCount() == 1 && b.bossCount() == 1);
            b.command("bossbar remove p2p:smoke");
            a.sync(); b.sync();
            waitUntil("删除 Boss 血条后快照不会复活", Duration.ofSeconds(15),
                    () -> a.bossCount() == 0 && b.bossCount() == 0);
            report.addProperty("bossDeletionSurvivesSnapshot", true);

            a.command("worldborder set 100");
            a.command("worldborder set 200 4");
            waitUntil("两组开始同一边界渐变", Duration.ofSeconds(10),
                    () -> a.borderRemaining() > 0 && b.borderRemaining() > 0);
            long initialRemaining = a.borderRemaining();
            long borderSample = a.status().get("sample").getAsLong();
            waitUntil("渐变已经前进", Duration.ofSeconds(10),
                    () -> a.status().get("sample").getAsLong() >= borderSample + 5);
            a.sync(); b.sync();
            waitUntil("重发快照保留已消耗的边界渐变时间", Duration.ofSeconds(5),
                    () -> a.borderRemaining() < initialRemaining - 500 && b.borderRemaining() < initialRemaining - 500);
            report.addProperty("borderLerpSurvivesSnapshot", true);

            long scheduledAt = System.nanoTime();
            a.command("schedule function smoke:once 5t append");
            waitUntil("计划函数只在目标组运行一次并转交全局变更", Duration.ofSeconds(20),
                    () -> a.dayTime() == 2277 && b.dayTime() == 2277);
            long scheduledMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - scheduledAt);
            report.addProperty("scheduledFunctionMillis", scheduledMillis);
            assertTrue(scheduledMillis < 5000, "计划函数不能在计算主线程等待完整请求超时: " + scheduledMillis);
            assertEquals(2277, a.snapshot().data().getLong("DayTime"));
            var pendingFunctions = a.snapshot().data().getCompound("__p2pSchedulePending");
            assertTrue(pendingFunctions.getAllKeys().stream().anyMatch(key ->
                    "completed".equals(pendingFunctions.getCompound(key).getString("status"))),
                    "计划函数成功回执必须持久化，不能仅凭最终字段变化推断执行完成");
            long scheduledSamples = a.status().get("sample").getAsLong();
            waitUntil("同步计划队列不会再次执行函数", Duration.ofSeconds(10),
                    () -> a.status().get("sample").getAsLong() >= scheduledSamples + 6);
            assertEquals(2277, a.dayTime()); assertEquals(2277, b.dayTime());
            report.addProperty("scheduledFunctionGlobalDelta", 77);

            // 经真实网络入口运行两阶段分离；只注入检查点磁盘完成的时机，不替换
            // transferAllowed、元数据版本屏障或SplitCoordinator的任何生产判断。
            verifySplitWaitsForCheckpointPublication(a, centerRoot, environment, controlPort);
            report.addProperty("splitWaitsForCheckpointPublication", true);

            MetadataSnapshot old = a.snapshot();
            a.remote.close();
            waitUntil("控制断线暂停计算", Duration.ofSeconds(10), () -> !a.ready());
            long frozenTime = a.gameTime();
            long initialSamples = a.status().get("sample").getAsLong();
            waitUntil("暂停期间控制循环仍存活", Duration.ofSeconds(10),
                    () -> a.status().get("sample").getAsLong() >= initialSamples + 6);
            assertEquals(frozenTime, a.gameTime(), "断线后实际组模拟时钟不能继续推进");
            a.reconnect();
            a.sync();
            waitUntil("重连补齐并重新确认任期", Duration.ofSeconds(20), () -> a.ready() && a.term() > old.term());
            ControlMessage stale = a.commandRequest("time add 9999");
            stale.json().addProperty("term", old.term());
            assertEquals(MessageType.ERROR, a.remote.request(stale).get(15, TimeUnit.SECONDS).type());
            assertEquals(2277, a.snapshot().data().getLong("DayTime"));
            report.addProperty("oldTerm", old.term()); report.addProperty("newTerm", a.term());
            report.addProperty("disconnectPausedGameTime", frozenTime);
            report.addProperty("result", "passed");
            Files.writeString(root.resolve("result.json"), report.toString(), StandardCharsets.UTF_8);
        } catch (Throwable failure) {
            report.addProperty("result", "failed"); report.addProperty("failure", failure.toString());
            Files.writeString(root.resolve("result.json"), report.toString(), StandardCharsets.UTF_8);
            throw new AssertionError("多进程元数据冒烟失败，日志目录: " + root + "\n中心尾日志:\n"
                    + tail(centerRoot.resolve("console.log")), failure);
        } finally {
            if (first != null) first.close();
            if (second != null) second.close();
            try { center.getOutputStream().write("stop\n".getBytes(StandardCharsets.UTF_8)); center.getOutputStream().flush(); }
            catch (IOException ignored) { }
            stopProcess(center);
        }
        verifyRecoveryAfterStop(centerRoot);
    }

    /** 观测文件由各进程主线程原子替换。读取失败时等待下一次采样，不能把缺席当成真实的零。 */
    private static int observed(Path directory, String name) {
        try {
            var status = JsonUtil.readFile(directory.resolve("metadata-smoke-status.json"), JsonObject.class);
            return JsonUtil.getInt(status, name, -999);
        } catch (Exception transientWrite) {
            return -999;
        }
    }

    private static void perform(Path directory, int action) throws Exception {
        int sequence = observed(directory, "seq");
        assertTrue(sequence >= 0);
        Files.move(Files.writeString(directory.resolve("audit.tmp"), Integer.toString(action)),
                directory.resolve("audit.request"), StandardCopyOption.ATOMIC_MOVE);
        waitUntil("等待服务端主线程完成测试操作 " + action, Duration.ofSeconds(20),
                () -> observed(directory, "seq") > sequence);
    }

    private static CompoundTag saved(Path world, String path) throws IOException {
        return NbtIo.readCompressed(world.resolve(path), net.minecraft.nbt.NbtAccounter.create(1 << 20))
                .getCompound("data");
    }

    private void verifySharedDocuments(WorkerNode a, WorkerNode b, Path center, int port,
                                       Path fixture, Path players) throws Exception {
        Path world = center.resolve("world");
        if (!sharedDocuments) {
            // 旧版原版世界还没有金织的进度标签。中心读取该档案只为原版登录，不能把在线占位
            // 玩家重新序列化后的内容抢先写回，否则主端第一次拉取时已经丢失第三方扩展。
            var id = UUID.nameUUIDFromBytes("legacy-lobby".getBytes(StandardCharsets.UTF_8));
            var original = net.minecraft.nbt.TagParser.parseTag(
                    "{DataVersion:3700,Dimension:\"minecraft:overworld\",Pos:[89.5d,75.0d,12.5d]}");
            original.putUUID("UUID", id);
            original.putInt("worker_only:level", 91);
            var file = players.resolve(id + ".dat");
            NbtIo.writeCompressed(original, file);
            var bytes = Files.readAllBytes(file);
            perform(center, -4);
            var after = NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.create(1 << 20));
            assertEquals(91, after.getInt("worker_only:level"), "中心临时玩家覆盖了旧版的模组扩展");
            assertArrayEquals(bytes, Files.readAllBytes(file), "初始化计算服之前旧玩家文件必须保持原样");
        }
        waitUntil("两组主世界和下界均已读取初始值", Duration.ofSeconds(15),
                () -> observed(a.working, "data") == 10 && observed(b.working, "nether") == 110);
        perform(a.working, 21);
        Path save = a.folder.resolve("data/world");
        var warnings = new ArrayList<String>();
        var uploads = new imsng.player_to_player.env.EnvironmentUploads(
                EnvironmentScanner.scan(a.env, List.of()), "world", warnings::add);
        UUID instance = UUID.randomUUID();
        for (int i = 0; i < 2; i++) uploads.poll(a.remote, instance, a.working, save, () -> true, () -> true);
        assertEquals(List.of(), warnings);
        assertEquals(21, saved(world, "data/data.dat").getInt("progress"));
        assertEquals(121, saved(world, "DIM-1/data/data.dat").getInt("progress"));
        assertEquals(21, saved(world, "data/remote_counter.dat").getInt("progress"));
        perform(center, 0);
        assertEquals(21, saved(world, "data/fabric_attachments.dat")
                .getCompound("fabric:attachments").getInt("audit:value"), "中心全量保存覆盖了已确认的持久附件");
        perform(center, -1);
        assertEquals(21, saved(world, "data/data.dat").getInt("progress"), "中心旧对象覆盖了已提交的进度");
        assertEquals(1, saved(world, "data/data.dat").getInt("side"));
        assertEquals(21, observed(center, "data"));
        assertEquals(21, observed(center, "fabric"));
        assertEquals(707, observed(center, "session"), "中心热更新持久附件时丢失了其他模组的临时运行数据");
        assertEquals(808, observed(center, "netherSession"), "下界临时附件必须按维度保留");
        if (sharedDocuments) {
            waitUntil("运行中的另一组已应用文档、计分板和命令存储", Duration.ofSeconds(20),
                    () -> observed(b.working, "data") == 21 && observed(b.working, "nether") == 121
                            && observed(a.working, "side") == 1 && observed(b.working, "side") == 1
                            && observed(b.working, "remoteCounter") == 21
                            && observed(b.working, "fabric") == 21 && observed(b.working, "score") == 21
                            && observed(b.working, "storage") == 21);
            assertEquals(707, observed(b.working, "session"), "跟随组热更新不能清除临时附件");
            assertEquals(808, observed(b.working, "netherSession"));
            // 同一份已确认的持久附件会被原版再次保存。镜像跟随者的相同字节不应抢写或报冲突。
            perform(b.working, 0);
            var followerNotices = new ArrayList<String>();
            var follower = new imsng.player_to_player.env.EnvironmentUploads(
                    EnvironmentScanner.scan(b.env, List.of()), "world", followerNotices::add);
            follower.flush(b.remote, UUID.randomUUID(), b.working, b.folder.resolve("data/world"), null, () -> true);
            assertEquals(List.of(), followerNotices, "跟随者原样保存的权威副本不能制造冲突");
            int firstMap = observed(a.working, "mapId");
            perform(b.working, 1031);
            int secondMap = observed(b.working, "mapId");
            assertTrue(firstMap >= 0 && secondMap >= 0);
            assertNotEquals(firstMap, secondMap, "两个组不能分到同一个地图编号");
            waitUntil("跨组地图写回、相同计分项和命令存储顺序更新", Duration.ofSeconds(20),
                    () -> Files.isRegularFile(world.resolve("data/map_" + firstMap + ".dat"))
                            && Files.isRegularFile(world.resolve("data/map_" + secondMap + ".dat"))
                            && observed(a.working, "score") == 31 && observed(a.working, "storage") == 31);
            assertEquals(2688, saved(world, "data/map_" + firstMap + ".dat").getInt("xCenter"));
            assertEquals(3968, saved(world, "data/map_" + secondMap + ".dat").getInt("xCenter"));
            assertTrue(saved(world, "data/idcounts.dat").getInt("map") >= secondMap);
            // 两端读取对侧创作的地图，同号检测不足以证明图像已经可用。
            assertEquals(2688, queryMap(b.working, firstMap));
            assertEquals(3968, queryMap(a.working, secondMap));
        } else {
            // 第二个计算组用同一初始值做不同修改。旧基线只允许产生冲突副本，不能抹掉中心结果。
            perform(b.working, 31);
            var otherWarnings = new ArrayList<String>();
            var otherUploads = new imsng.player_to_player.env.EnvironmentUploads(
                    EnvironmentScanner.scan(b.env, List.of()), "world", otherWarnings::add);
            var otherInstance = UUID.randomUUID();
            otherUploads.flush(b.remote, otherInstance, b.working, b.folder.resolve("data/world"), null, () -> true);
            assertFalse(otherWarnings.isEmpty(), "不同组写同一文档必须得到冲突通知");
            assertEquals(31, saved(b.working.resolveSibling("environment-conflicts/files/world"),
                    "data/data.dat").getInt("progress"));
            assertEquals(21, saved(world, "data/data.dat").getInt("progress"));
        }
        try (var c = new WorkerNode("cold", port, preflight(port), fixture)) {
            var pos = net.minecraft.nbt.TagParser.parseTag(
                    "{Dimension:\"minecraft:overworld\",Pos:[-8192.5d,74.0d,-8192.5d]}");
            pos.putUUID("UUID", c.id);
            NbtIo.writeCompressed(pos, players.resolve(c.id + ".dat"));
            c.start(true);
            waitUntil("冷启动组读取中心最终进度", Duration.ofSeconds(15),
                    () -> observed(c.working, "data") == 21 && observed(c.working, "side") == 1
                            && observed(c.working, "nether") == 121 && observed(c.working, "fabric") == 21
                            && observed(c.working, "netherFabric") == 121 && observed(c.working, "map_widgets") == 21
                            && observed(c.working, "remoteCounter") == 21
                            && (!sharedDocuments || (observed(c.working, "storage") == 31 && observed(c.working, "score") == 31)));
            if (sharedDocuments) {
                // 禁止下一次定时上报，先在内存新增一个只标脏、未保存的扩展文档及计分项。
                // 退出应等两类文档都取得中心回执，不能依靠 10 秒文件轮询碰巧赶上。
                a.sync();
                var freeze = new JsonObject();
                freeze.addProperty("frozen", true);
                a.rpc.request("freeze", freeze).get(10, TimeUnit.SECONDS);
                perform(a.working, -2);
                assertFalse(Files.exists(world.resolve("data/last_minute.dat")));
                a.rpc.request("stop", null).get(40, TimeUnit.SECONDS);
                assertEquals(77, saved(world, "data/last_minute.dat").getInt("progress"));
                waitUntil("另一组看到冻结后的最后计分", Duration.ofSeconds(12),
                        () -> observed(c.working, "score") == 77);
                // 故意等同步完成才首次打开这个存档键，不能要求所有模组在启动时预加载。
                perform(c.working, -3);
                assertEquals(77, observed(c.working, "lateRead"), "首次查询应使用收到的最新文档");
            }
        }
    }

    private static int queryMap(Path directory, int id) throws Exception {
        Files.move(Files.writeString(directory.resolve("map.tmp"), Integer.toString(id)),
                directory.resolve("map.request"), StandardCopyOption.ATOMIC_MOVE);
        waitUntil("读取对端持久地图 " + id, Duration.ofSeconds(10),
                () -> observed(directory, "mapQuery") == id && observed(directory, "mapCenter") > 0);
        return observed(directory, "mapCenter");
    }

    private static String globalOperation(WorkerNode node, UUID operation, long revision, int balance) throws Exception {
        var body = new JsonObject();
        String id = UUID.randomUUID().toString();
        body.addProperty("id", id);
        body.addProperty("operation", operation.toString());
        body.addProperty("revision", revision);
        body.addProperty("balance", balance);
        // 这是单请求信箱。上一次请求在回复前已经移出，不能让 Windows 上每刻打开的
        // 旧文件和下一次原子替换抢同一个句柄。写完临时文件再投递，不在发布后重新开写。
        Path request = Files.writeString(node.working.resolve(id + ".request.tmp"), JsonUtil.GSON.toJson(body));
        Files.move(request, node.working.resolve("mod-ledger.json"), StandardCopyOption.ATOMIC_MOVE);
        return id;
    }

    private static String globalResult(WorkerNode node, String id) throws Exception {
        Path response = node.working.resolve(id + ".result");
        waitUntil("等待模组事务回执", Duration.ofSeconds(20),
                () -> Files.isRegularFile(response));
        return Files.readString(response);
    }

    private static int globalBalance(WorkerNode node) {
        Path file = node.working.resolve("mod-value.json");
        try {
            return !Files.isRegularFile(file) ? -1 : JsonUtil.readFile(file, JsonObject.class).get("balance").getAsInt();
        } catch (java.io.IOException pending) { return -1; }
    }

    /** 从真实停服产生的档案验证离线修改，并复现同实例旧备份配上新日志的冲突。 */
    private void verifyRecoveryAfterStop(Path center) throws Exception {
        Path level = center.resolve("world/level.dat");
        byte[] backup = Files.readAllBytes(level);
        var data = NbtIo.readCompressed(level, net.minecraft.nbt.NbtAccounter.unlimitedHeap());
        var fields = data.getCompound("Data");
        assertTrue(fields.contains(MetadataRecovery.DISK_TOKEN));
        fields.putLong("DayTime", 12345L);
        fields.putString("example:unregistered", "retained");
        NbtIo.writeCompressed(data, level);
        Path status = center.resolve("metadata-smoke-status.json");
        Files.move(status, root.resolve("previous-status.json"));
        Files.move(center.resolve("console.log"), root.resolve("first-boot.log"));
        Files.move(center.resolve("metadata-split-probe"), root.resolve("completed-split"));
        Process reboot = launchCenter(center);
        try {
            waitUntil("离线修改后重新启动", Duration.ofSeconds(120), () -> {
                if (!reboot.isAlive()) throw new IllegalStateException(tail(center.resolve("console.log")));
                return Files.isRegularFile(status);
            });
            assertEquals(12345L, JsonUtil.readFile(status, JsonObject.class).get("dayTime").getAsLong());
        } finally {
            if (reboot.isAlive()) {
                reboot.getOutputStream().write("stop\n".getBytes(StandardCharsets.UTF_8));
                reboot.getOutputStream().flush();
            }
            stopProcess(reboot);
        }
        var saved = NbtIo.readCompressed(level, net.minecraft.nbt.NbtAccounter.unlimitedHeap()).getCompound("Data");
        assertEquals("retained", saved.getString("example:unregistered"));
        assertEquals(12345L, saved.getLong("DayTime"));
        assertNotEquals(fields.getString(MetadataRecovery.DISK_TOKEN), saved.getString(MetadataRecovery.DISK_TOKEN));
        Files.move(status, root.resolve("offline-status.json"));
        Files.move(center.resolve("console.log"), root.resolve("offline-boot.log"));
        Files.copy(level, root.resolve("after-edit.dat"));
        Files.write(level, backup);
        Process conflict = launchCenter(center);
        try {
            assertTrue(conflict.waitFor(120, TimeUnit.SECONDS), "旧备份冲突未停止启动");
            assertFalse(Files.exists(status));
            assertTrue(tail(center.resolve("console.log")).contains("recovery.txt"));
            assertArrayEquals(backup, Files.readAllBytes(level), "遇到回档冲突时原版关闭流程也不能覆盖原件");
        } finally {
            if (conflict.isAlive()) conflict.destroyForcibly();
        }
    }

    /**
     * 仅控制连接的成员不加载区块，因此可以独立验证分离协调器在准备/提交处的发布屏障。
     * 完整玩家移动与旧holder排空仍由分离专用冒烟覆盖，不能把本用例表述为图形联机验收。
     */
    private void verifySplitWaitsForCheckpointPublication(WorkerNode source, Path centerRoot,
                                                         EnvironmentPreflightInfo environment,
                                                         int controlPort) throws Exception {
        Path probe = centerRoot.resolve("metadata-split-probe");
        Files.createDirectories(probe);
        UUID member = UUID.randomUUID(), split = UUID.randomUUID();
        ControlClient follower = new ControlClient("127.0.0.1", controlPort);
        CompletableFuture<ControlMessage> assigned = new CompletableFuture<>();
        follower.on(MessageType.PERMISSION_RELAY, (connection, message) -> { });
        follower.on(MessageType.SPLIT_PREPARE, (connection, message) -> { });
        follower.on(MessageType.ROLE_ASSIGN, (connection, message) -> assigned.complete(message));
        try {
            ControlConnection remote = follower.connect();
            JsonObject hello = new JsonObject();
            hello.addProperty("version", Protocol.VERSION); hello.addProperty("clientId", member.toString());
            hello.addProperty("playerName", "splitmember"); hello.addProperty("mode", "client");
            hello.addProperty("runtimeHash", environment.runtimeHash());
            assertAccepted(remote.request(ControlMessage.of(MessageType.HELLO, hello)).get(15, TimeUnit.SECONDS));
            JsonObject membership = new JsonObject();
            membership.addProperty("source", source.id.toString()); membership.addProperty("member", member.toString());
            JsonUtil.writeFileAtomic(probe.resolve("member.json"), membership);
            waitUntil("检查点分离探针成员已加入原组", Duration.ofSeconds(10),
                    () -> Files.isRegularFile(probe.resolve("member-added")));
            source.sync();

            for (String phase : List.of("prepare", "commit")) {
                MetadataSnapshot snapshot = source.snapshot();
                JsonObject request = new JsonObject();
                request.addProperty("phase", phase); request.addProperty("splitId", split.toString());
                request.addProperty("groupId", source.id.toString());
                request.addProperty("metadataWorldId", snapshot.worldId());
                request.addProperty("metadataVersion", snapshot.version());
                request.addProperty("metadataTerm", snapshot.term());
                var members = new com.google.gson.JsonArray(); members.add(member.toString());
                request.add("departingClientIds", members);
                var regions = new com.google.gson.JsonArray();
                regions.add(new imsng.player_to_player.registry.SplitRegion("minecraft:overworld",
                        2048, 2048, 2048, 2048).toJson());
                request.add("regions", regions);
                Files.writeString(probe.resolve(phase + "-arm"), "arm");
                waitUntil("中心真实检查点进入可控写入等待: " + phase, Duration.ofSeconds(10),
                        () -> Files.isRegularFile(probe.resolve(phase + "-armed")));
                CompletableFuture<ControlMessage> reply = source.remote.request(
                        ControlMessage.of(MessageType.SPLIT_REQUEST, request));
                reply.whenComplete((message, failure) -> {
                    if (message != null) source.trace("split_probe_" + phase + "_reply", message);
                    else source.traceFailure(failure);
                });
                try {
                    assertThrows(TimeoutException.class, () -> reply.get(500, TimeUnit.MILLISECONDS),
                            () -> "检查点在途应排队等待；过早返回的实际响应: "
                                    + reply.handle((message, failure) -> failure != null ? failure.toString()
                                            : message == null ? "null" : message.type() + " " + message.json())
                                    .getNow("pending"));
                } finally {
                    Files.writeString(probe.resolve(phase + "-release"), "release");
                }
                ControlMessage result = reply.get(15, TimeUnit.SECONDS);
                assertEquals(MessageType.SPLIT_ACK, result.type(), result.json().toString());
                assertEquals(phase.equals("prepare") ? "prepared" : "committed",
                        result.json().get("phase").getAsString(), result.json().toString());
            }
            assertEquals("primary", assigned.get(15, TimeUnit.SECONDS).json().get("role").getAsString());
        } finally {
            // 失败也必须解除测试注入的写入等待，否则后续停服会卡在同一个检查点。
            Files.writeString(probe.resolve("prepare-release"), "release");
            Files.writeString(probe.resolve("commit-release"), "release");
            follower.close();
        }
        source.sync();
    }

    /**
     * 用两个真实的计算 JVM 与中心服完成零区块回退、重号计划刻或跨组传送门交接。父端只代替图形客户端转发
     * 控制报文和本地双向字节流，组表、申请冲突、元数据屏障及存档发布都走生产路径。
     */
    private void verifyBoundaryTransfer(WorkerNode source, WorkerNode target) throws Exception {
        boolean machines = machineProbe != null;
        boolean portal = machineProbe == PortalBridgeProbe.class;
        if (machines) {
            for (var node : List.of(target, source)) {
                String role = node == source ? "source" : "host";
                if (portal) role += "-" + portalRoute + "-" + portalStacks;
                // 探针每刻轮询。不能让另一进程读到只创建了空文件、尚未写完角色的中间状态。
                var arm = Files.writeString(node.working.resolve("machine-arm.tmp"), role);
                Files.move(arm, node.working.resolve("machine-arm"), StandardCopyOption.ATOMIC_MOVE);
                waitUntil("机器与两个计算进程准备完毕", Duration.ofSeconds(75), () ->
                        Files.exists(node.working.resolve("machine-ready")) || Files.exists(node.working.resolve("machine-result")));
                assertTrue(Files.exists(node.working.resolve("machine-ready")), "机器初始化失败 " + node.working);
            }
        }
        Files.createFile(source.working.resolve("dead-player"));
        waitUntil("注入等待重生的末地玩家", Duration.ofSeconds(10),
                () -> Files.exists(source.working.resolve("dead-ready")));
        assertTrue(source.rpc.request("presync_check", null).get(5, TimeUnit.SECONDS).json().get("ready").getAsBoolean(),
                "不能要求死者重新占用原末地列");
        JsonObject claim = new JsonObject();
        claim.addProperty("dimension", "minecraft:overworld");
        claim.addProperty("x", 0); claim.addProperty("z", 0);
        claim.addProperty("groupId", target.id.toString());
        if (!portal) assertTrue(target.remote.request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, claim))
                .get(10, TimeUnit.SECONDS).json().get("granted").getAsBoolean());
        claim.addProperty("groupId", source.id.toString());
        for (int attempt = 0; attempt < (machines ? 1 : 2); attempt++) {
            JsonObject request;
            if (portal) {
                // 不注入任何区块冲突。必须由进门物品在源端排队、实际被拒，再转发相同的两格证据。
                var trigger = source.mergeTrigger.get(15, TimeUnit.SECONDS);
                var contact = imsng.player_to_player.registry.MergeContact.fromRequest(trigger);
                String expected = switch (portalRoute) {
                    case "nether" -> "minecraft:the_nether";
                    case "reverse" -> "minecraft:overworld";
                    case "end", "landing" -> "minecraft:the_end";
                    default -> throw new IllegalStateException("未知的传送门探针场景");
                };
                assertEquals(expected, contact.requested().dimension());
                assertEquals(target.id.toString(), trigger.get("blockingGroup").getAsString());
                request = contact.toJson();
            } else {
                assertFalse(source.remote.request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, claim))
                        .get(10, TimeUnit.SECONDS).json().get("granted").getAsBoolean());
                request = new JsonObject();
                request.addProperty("blockingChunk", "minecraft:overworld;0;0");
            }
            request.addProperty("targetGroupId", target.id.toString());
            // 角色分配会推进任期。等待两个真实 worker 的首轮安全报告，保留生产安全门禁。
            ControlMessage reply;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            // 第一轮刻意把合并申请放在中心自然采样提交和发布之间。此时不能立刻返回
            // metadata_transfer_unsafe，要先等同一条检查点发布，再复查证据和真实的安全报告。
            boolean probeNext = attempt == 0;
            do {
                if (probeNext) {
                    probeNext = false;
                    Path probe = root.resolve("center/metadata-split-probe");
                    Files.createDirectories(probe);
                    var pair = new JsonObject();
                    pair.addProperty("source", source.id.toString());
                    pair.addProperty("target", target.id.toString());
                    JsonUtil.writeFileAtomic(probe.resolve("merge-arm"), pair);
                    CompletableFuture<ControlMessage> blocked;
                    try {
                        waitUntil("中心真实合并检查点进入可控等待", Duration.ofSeconds(10),
                                () -> Files.isRegularFile(probe.resolve("merge-armed")));
                        blocked = source.remote.request(ControlMessage.of(MessageType.MERGE_REQUEST, request));
                        assertThrows(TimeoutException.class, () -> blocked.get(500, TimeUnit.MILLISECONDS),
                                "检查点尚未发布时不能提前拒绝请求或登记合并计划");
                    } finally {
                        Files.writeString(probe.resolve("merge-release"), "release");
                    }
                    reply = blocked.get(10, TimeUnit.SECONDS);
                    assertEquals(MessageType.MERGE_PLAN, reply.type(),
                            () -> "两个组已经安全就绪，放行后应由原请求取得计划 " + blocked.join().json());
                } else {
                    reply = source.remote.request(ControlMessage.of(MessageType.MERGE_REQUEST, request)).get(10, TimeUnit.SECONDS);
                }
                String code = JsonUtil.getString(reply.json(), "code", "");
                if (!"metadata_transfer_unsafe".equals(code) && !"cooldown".equals(code)) break;
                Thread.sleep(200);
            } while (System.nanoTime() < deadline);
            assertEquals(MessageType.MERGE_PLAN, reply.type(), reply.json().toString());
            JsonObject plan = reply.json();
            assertEquals(source.id.toString(), plan.get("oldPrimaryClientId").getAsString());
            String id = plan.get("mergeId").getAsString();
            source.progress(id, "transport_ready", null);
            target.progress(id, "transport_ready", null);
            for (var node : List.of(source, target)) {
                var start = node.nextMergeEvent(MessageType.MERGE_START, id);
                assertEquals(attempt == 1, JsonUtil.getBoolean(start, "boundarySync", false));
            }
            if (attempt == 0 && !machines) {
                // 模拟追赶中途通道中断。中心必须先撤销，又在重新确认占用时下发全新事务。
                source.progress(id, "failed", null);
                source.nextMergeEvent(MessageType.MERGE_ABORT, id);
                target.nextMergeEvent(MessageType.MERGE_ABORT, id);
                continue;
            }
            try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                 var a = new java.net.Socket(listener.getInetAddress(), listener.getLocalPort());
                 var b = listener.accept()) {
                source.stream = a; target.stream = b;
                JsonObject args = new JsonObject();
                args.addProperty("streamId", id);
                args.addProperty("boundarySync", !machines);
                args.add("sourceMembers", plan.get("sourceMembers"));
                var receiving = target.rpc.request("presync_receive", args.deepCopy());
                var sent = source.rpc.request("presync_send", args.deepCopy()).get(20, TimeUnit.SECONDS).json();
                var received = receiving.get(10, TimeUnit.SECONDS).json();
                if (machines) assertTrue(sent.get("checkpointChunks").getAsInt() >= 2);
                else assertEquals(0, sent.get("checkpointChunks").getAsInt());
                assertEquals(sent.get("tailDigest"), received.get("tailDigest"));
                waitUntil("交权方冻结，边界回退时接收端也冻结", Duration.ofSeconds(4),
                        () -> source.frozen() && (machines || target.frozen()));
                target.progress(id, "caught_up", received);
                source.progress(id, "switched", sent);
                var commit = target.nextMergeEvent(MessageType.MERGE_COMMIT, id);
                var sourceCommit = source.nextMergeEvent(MessageType.MERGE_COMMIT, id);
                assertTrue(JsonUtil.getBoolean(sourceCommit, "detachedLogin", false));
                assertFalse(JsonUtil.getBoolean(commit, "detachedLogin", false));
                assertEquals(!machines, commit.getAsJsonArray("inheritedChunks").isEmpty());
                var retired = new JsonObject();
                retired.addProperty("groupId", source.id.toString());
                source.rpc.request("retire", retired).get(10, TimeUnit.SECONDS);
                commit.addProperty("streamId", id);
                target.rpc.request("presync_commit", commit).get(10, TimeUnit.SECONDS);
                waitUntil("接管端恢复演算", Duration.ofSeconds(5), () -> !target.frozen());
                assertTrue(source.frozen(), "不能同时恢复旧主");
                Path file = target.folder.resolve("data/world/playerdata/" + source.id + ".dat");
                var player = imsng.player_to_player.group.PlayerStateNbt.decodeValidated(Files.readAllBytes(file));
                assertTrue(player.getBoolean("player_to_player:respawn_requested"));
                assertEquals("minecraft:the_end", player.getString("Dimension"));
                assertEquals(0, player.getFloat("Health"));
                source.progress(id, "redirected", null);
                if (machines) {
                    Files.createFile(target.working.resolve("machine-adopt"));
                    var output = target.working.resolve("machine-result");
                    waitUntil("核对接管后的真实机器结果", Duration.ofSeconds(55), () -> Files.isRegularFile(output));
                    var result = Files.readString(output);
                    var early = source.working.resolve("machine-result");
                    if (Files.isRegularFile(early)) fail(Files.readString(early));
                    Files.writeString(root.resolve("machine-result.txt"), result);
                    assertTrue(result.startsWith("OK "), result);
                }
            }
        }
    }

    /** 每个实例对应一位父客户端；没有借用 WorkerProcess 的进程级单例，两个计算 JVM 真正并行运行。 */
    private final class WorkerNode implements AutoCloseable {
        final UUID id = UUID.randomUUID();
        final String name;
        final int controlPort;
        final EnvironmentPreflightInfo environment;
        final Path folder, env;
        final ControlServer ipc = new ControlServer("127.0.0.1", 0);
        final CompletableFuture<Void> started = new CompletableFuture<>();
        final AtomicInteger snapshotRequests = new AtomicInteger();
        final AtomicInteger queries = new AtomicInteger();
        volatile boolean ticketsReady;
        final AtomicInteger catchupRequests = new AtomicInteger();
        final AtomicInteger catchupReplies = new AtomicInteger();
        final AtomicInteger catchupSnapshotFallbacks = new AtomicInteger();
        final AtomicBoolean dropNextPatch = new AtomicBoolean();
        final WorkerRpc rpc;
        final CompletableFuture<JsonObject> mergeTrigger = new CompletableFuture<>();
        final BlockingQueue<ControlMessage> mergeEvents = new LinkedBlockingQueue<>();
        volatile int observedMonsters = -1;

        private void observeSpawnSample(ControlMessage request) {
            if (request.type() != MessageType.METADATA_EVENT
                    || !"state".equals(JsonUtil.getString(request.json(), "action", ""))) return;
            try {
                var state = MetadataWire.decode(request.binary());
                if (!state.contains("NaturalSpawns")) return;
                var dimensions = SpawnLedger.read(state.getCompound("NaturalSpawns"));
                var over = dimensions.get("minecraft:overworld");
                var nether = dimensions.get("minecraft:the_nether");
                if (over != null && nether != null && over.chunks() == 289 && nether.chunks() == 289)
                    observedMonsters = over.get(net.minecraft.world.entity.MobCategory.MONSTER);
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }
        volatile java.net.Socket stream;
        volatile ControlConnection remote;
        ControlClient control;
        Process process;
        Path working;

        WorkerNode(String name, int controlPort, EnvironmentPreflightInfo environment, Path fixture) throws Exception {
            this.name = name; this.controlPort = controlPort; this.environment = environment;
            folder = root.resolve(name); env = folder.resolve("environment");
            Files.createDirectories(env.resolve("mods"));
            Files.copy(fixture, env.resolve("mods/metadata-observer.jar"));
            createScheduledFunction(env.resolve("world/datapacks/smoke"));
            rpc = new WorkerRpc(message -> {
                String op = JsonUtil.getString(message.json(), "op", "");
                if (op.startsWith("stream_")) return CompletableFuture.supplyAsync(() -> {
                    try {
                        if (op.equals("stream_abort")) stream.close();
                        else if (op.equals("stream_write")) stream.getOutputStream().write(message.binary());
                        else {
                            byte[] bytes = new byte[message.json().get("length").getAsInt()];
                            int count = stream.getInputStream().read(bytes);
                            if (count < 0) throw new EOFException();
                            return ControlMessage.of(MessageType.WORKER_EVENT, new JsonObject(), Arrays.copyOf(bytes, count));
                        }
                        return WorkerRpc.ok();
                    } catch (IOException error) { throw new UncheckedIOException(error); }
                });
                if (op.equals("flush_world_documents")) {
                    return CompletableFuture.supplyAsync(() -> {
                        try {
                            var queue = new imsng.player_to_player.env.EnvironmentUploads(
                                    EnvironmentScanner.scan(env, List.of()), "world", messageText -> { });
                            queue.flushDocuments(remote, id, working, folder.resolve("data/world"),
                                    process::isAlive, remote::isOpen);
                            return WorkerRpc.ok();
                        } catch (Exception error) { throw new CompletionException(error); }
                    });
                }
                if (op.equals("remote_request")) {
                    ControlMessage request = WorkerEnvelope.unwrap(message);
                    observeSpawnSample(request);
                    trace("worker_request", request);
                    if (request.type() == MessageType.METADATA_SNAPSHOT_REQUEST) snapshotRequests.incrementAndGet();
                    if (request.type() == MessageType.METADATA_CATCHUP) catchupRequests.incrementAndGet();
                    return remote.request(request).whenComplete((reply, failure) -> {
                        if (reply != null) {
                            trace("center_reply", reply);
                            if (reply.type() == MessageType.IDLE_TICKETS
                                    && !JsonUtil.getBoolean(reply.json(), "retry", true)) ticketsReady = true;
                            if (request.type() == MessageType.METADATA_CATCHUP) {
                                if (reply.type() == MessageType.METADATA_CATCHUP || reply.type() == MessageType.METADATA_SNAPSHOT)
                                    catchupReplies.incrementAndGet();
                                if (reply.type() == MessageType.METADATA_SNAPSHOT) catchupSnapshotFallbacks.incrementAndGet();
                            }
                        }
                        else traceFailure(failure);
                    }).thenApply(reply -> WorkerEnvelope.wrap("remote_reply", reply));
                }
                if (op.equals("remote_send")) { var request = WorkerEnvelope.unwrap(message); trace("worker_send", request); remote.send(request); }
                return CompletableFuture.completedFuture(WorkerRpc.ok());
            }, (connection, message) -> {
                String op = JsonUtil.getString(message.json(), "op", "");
                if ("ready".equals(op)) started.complete(null);
                if ("merge_trigger".equals(op)) mergeTrigger.complete(message.json().deepCopy());
            });
        }

        void reconnect() throws Exception {
            if (control != null) control.close();
            control = new ControlClient("127.0.0.1", controlPort);
            for (var type : List.of(MessageType.MERGE_START, MessageType.MERGE_COMMIT, MessageType.MERGE_ABORT))
                control.on(type, (connection, message) -> mergeEvents.add(message));
            for (MessageType type : List.of(MessageType.METADATA_PATCH, MessageType.METADATA_SNAPSHOT,
                    MessageType.METADATA_EVENT, MessageType.PERMISSION_RELAY, MessageType.COMMAND_RELAY,
                    MessageType.FORCELOAD_QUERY)) {
                control.on(type, (c, m) -> {
                    if (type == MessageType.FORCELOAD_QUERY) queries.incrementAndGet();
                    trace("center_push", m);
                    if (type == MessageType.METADATA_PATCH && dropNextPatch.compareAndSet(true, false)) return;
                    if (rpc.connection() != null) rpc.request(WorkerEnvelope.wrap("remote_push", m));
                });
            }
            control.onDisconnect(connection -> {
                if (connection == remote && rpc.connection() != null) rpc.request("metadata_disconnect", null);
            });
            remote = control.connect();
            JsonObject hello = new JsonObject();
            hello.addProperty("version", Protocol.VERSION); hello.addProperty("clientId", id.toString());
            hello.addProperty("playerName", name); hello.addProperty("mode", "client");
            hello.addProperty("runtimeHash", environment.runtimeHash()); hello.addProperty("commandRouting", 1);
            assertAccepted(remote.request(ControlMessage.of(MessageType.HELLO, hello)).get(15, TimeUnit.SECONDS));
            ControlMessage role = remote.request(ControlMessage.of(MessageType.ROLE_REQUEST)).get(20, TimeUnit.SECONDS);
            assertEquals(MessageType.ROLE_ASSIGN, role.type(), role.json().toString());
            assertEquals("primary", role.json().get("role").getAsString());
        }

        void start(boolean documents) throws Exception {
            reconnect();
            MetadataSnapshot snapshot = snapshot();
            var sync = new imsng.player_to_player.env.EnvSyncClient(remote, new GlobalConfig());
            if (documents) sync.syncTo(env, imsng.player_to_player.env.ModPrefixResolver.Target.PRIMARY_CLIENT)
                    .get(30, TimeUnit.SECONDS);
            EnvironmentManifest manifest = EnvironmentScanner.scan(env, List.of());
            // 此探针只用控制连接和 IPC，不需要预知 MC 游戏端口。让操作系统在实际
            // bind 时选择临时端口，避免先探测再释放，子进程启动期间被其他实例抢占。
            working = RuntimeInstallation.install(env, folder.resolve("runtime"), "world",
                    Map.of("eula", "true", "p2p.local-port", "0", "view-distance", "2", "simulation-distance", "2"));
            Path saves = folder.resolve("data");
            MetadataFiles.prepareSave(env.resolve("world"), saves.resolve("world"), snapshot, System.currentTimeMillis());
            Path staleMap = saves.resolve("world/data/map_2034000000.dat");
            if (sharedDocuments && name.equals("cold")) {
                Files.createDirectories(staleMap.getParent());
                Files.copy(saves.resolve("world/data/data.dat"), staleMap);
            }
            var dynamic = documents ? sync.syncWorkerData(env, saves.resolve("world"), "world", manifest,
                    folder.resolve("dynamic-data"), () -> true) : null;
            if (documents) assertEquals(sharedDocuments, dynamic.documentSession() != null);
            if (sharedDocuments && name.equals("cold")) {
                assertFalse(Files.exists(staleMap), "旧计算组残留的独立地图不得复活");
                assertTrue(Files.isDirectory(saves.resolve("world/.p2p-saved-data-conflicts")));
            }
            String token = UUID.randomUUID().toString();
            UUID runtimeId = UUID.randomUUID();
            rpc.register(ipc);
            ipc.on(MessageType.HELLO, (connection, message) -> {
                boolean valid = token.equals(JsonUtil.getString(message.json(), "token", ""))
                        && runtimeId.toString().equals(JsonUtil.getString(message.json(), "runtimeId", ""));
                JsonObject ack = new JsonObject(); ack.addProperty("accepted", valid);
                if (valid) { connection.setPeerId(runtimeId); rpc.attach(connection); }
                connection.send(message.reply(MessageType.HELLO_ACK, ack, null));
            });
            ipc.start();
            JsonObject spec = new JsonObject();
            spec.addProperty("ipcPort", ipc.boundPort()); spec.addProperty("token", token);
            spec.addProperty("runtimeId", runtimeId.toString()); spec.addProperty("clientId", id.toString());
            spec.addProperty("playerName", name); spec.addProperty("groupId", id.toString());
            spec.addProperty("worldIdentity", snapshot.worldId()); spec.addProperty("claimRetrySeconds", 2);
            spec.addProperty("runtimeHash", environment.runtimeHash()); spec.addProperty("manifestHash", manifest.globalHash());
            if (dynamic != null && dynamic.documentSession() != null)
                spec.addProperty("worldDocuments", dynamic.documentSession().toString());
            spec.add("primaryManifest", manifest.toJson());
            spec.addProperty("metadataSnapshot", Base64.getEncoder().encodeToString(MetadataWire.encode(MetadataWire.snapshotToTag(snapshot))));
            Path session = folder.resolve("session.json"); JsonUtil.writeFileAtomic(session, spec);
            List<String> command = new ArrayList<>(RuntimeLaunchCommand.build(javaExecutable(), working, saves, "world", session));
            command.add(1, "-Xmx1G");
            process = new ProcessBuilder(command).directory(working.toFile()).redirectErrorStream(true)
                    .redirectOutput(folder.resolve("console.log").toFile()).start();
            process.onExit().thenAccept(exit -> started.completeExceptionally(new IOException("计算进程提前退出: " + exit.exitValue())));
            try { started.get(120, TimeUnit.SECONDS); sync(); }
            catch (Exception error) { throw new IOException("计算进程 " + name + " 启动失败:\n" + tail(folder.resolve("console.log")), error); }
        }

        void sync() throws Exception { rpc.request("metadata_sync", null).get(30, TimeUnit.SECONDS); }
        boolean frozen() { return JsonUtil.getBoolean(status(), "frozen", false); }
        JsonObject nextMergeEvent(MessageType type, String id) throws Exception {
            var event = mergeEvents.poll(10, TimeUnit.SECONDS);
            assertNotNull(event, "未收到 " + type);
            assertEquals(type, event.type(), event.json().toString());
            assertEquals(id, event.json().get("mergeId").getAsString());
            return event.json();
        }
        void progress(String id, String phase, JsonObject proof) {
            JsonObject body = proof == null ? new JsonObject() : proof.deepCopy();
            body.addProperty("phase", phase);
            body.addProperty("mergeId", id);
            body.addProperty("success", !"failed".equals(phase));
            body.addProperty("boundarySync", true);
            remote.send(ControlMessage.of(MessageType.MERGE_PROGRESS, body));
        }
        MetadataSnapshot snapshot() throws Exception { return MetadataClient.requestSnapshot(remote, "").get(15, TimeUnit.SECONDS); }
        ControlMessage commandRequest(String command) throws Exception {
            MetadataSnapshot snapshot = snapshot();
            JsonObject json = MetadataService.header(snapshot);
            json.addProperty("baseVersion", snapshot.version());
            json.addProperty("term", snapshot.term()); json.addProperty("operationId", UUID.randomUUID().toString());
            json.addProperty("action", "command"); json.addProperty("command", command);
            json.addProperty("permission", 2); json.addProperty("source", "MetadataSmoke");
            json.addProperty("dimension", "minecraft:overworld");
            return ControlMessage.of(MessageType.METADATA_CHANGE, json);
        }
        void command(String command) throws Exception { assertAccepted(remote.request(commandRequest(command)).get(15, TimeUnit.SECONDS)); }
        JsonObject status() {
            try { return JsonUtil.parseObject(Files.readString(working.resolve("metadata-smoke-status.json"))); }
            catch (Exception ignored) { JsonObject empty = new JsonObject(); empty.addProperty("sample", -1); return empty; }
        }
        long dayTime() { return JsonUtil.getLong(status(), "dayTime", -1); }
        long gameTime() { return JsonUtil.getLong(status(), "gameTime", -1); }
        long term() { return JsonUtil.getLong(status(), "term", -1); }
        long version() { return JsonUtil.getLong(status(), "version", -1); }
        long bossCount() { return JsonUtil.getLong(status(), "bossCount", -1); }
        long borderRemaining() { return JsonUtil.getLong(status(), "borderRemaining", -1); }
        boolean ready() { return JsonUtil.getBoolean(status(), "ready", false); }
        synchronized void trace(String direction, ControlMessage message) {
            try { Files.writeString(folder.resolve("control-trace.log"), System.currentTimeMillis() + " " + direction
                    + " " + message.type() + " " + message.json() + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        }
        synchronized void traceFailure(Throwable failure) {
            try { Files.writeString(folder.resolve("control-trace.log"), System.currentTimeMillis() + " request_failed " + failure + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
            catch (IOException problem) { throw new UncheckedIOException(problem); }
        }
        @Override public void close() {
            if (process != null && process.isAlive()) {
                try { rpc.request("stop", null).get(5, TimeUnit.SECONDS); rpc.request("dispose", null); }
                catch (Exception ignored) { }
                stopProcess(process);
            }
            if (control != null) control.close();
            ipc.stop();
        }
    }

    private Process launchCenter(Path working) throws IOException {
        List<String> args = new ArrayList<>(); args.add(javaExecutable().toString());
        args.addAll(development.jvmArguments()); args.add("-Xmx1G");
        args.add("-cp"); args.add(development.classpath()); args.add(development.mainClass());
        args.add("nogui");
        return new ProcessBuilder(args).directory(working.toFile()).redirectErrorStream(true)
                .redirectOutput(working.resolve("console.log").toFile()).start();
    }

    private EnvironmentPreflightInfo preflight(int port) throws Exception {
        ControlClient probe = new ControlClient("127.0.0.1", port);
        try {
            ControlConnection connection = probe.connect();
            JsonObject request = new JsonObject(); request.addProperty("version", Protocol.VERSION);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                var info = EnvironmentPreflightInfo.fromJson(connection.request(ControlMessage.of(MessageType.ENV_PREFLIGHT, request))
                        .get(10, TimeUnit.SECONDS).json());
                if (info.ready()) return info;
                Thread.sleep(100);
            }
            throw new IOException("中心环境快照未就绪");
        } finally { probe.close(); }
    }

    private Path createObserverFixture() throws Exception { return createObserverFixture(false); }

    private Path createObserverFixture(boolean documents) throws Exception {
        Path source = root.resolve("fixture-source/MetadataObserver.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, documents ? SavedDataProbe.SOURCE : """
                package metadatafixture;
                public final class MetadataObserver implements net.fabricmc.api.ModInitializer {
                    private long samples;
                    private net.minecraft.world.entity.item.ItemEntity idleItem;
                    private int loginPhase;
                    private java.util.UUID storedId;

                    // 模拟物理登录创建一列可见实体区，再让原版管理器自然卸载。
                    // 不给地形添加任何票据，以便单独验证实体列仍在时不能启动无人接管。
                    private void loginColumn(net.minecraft.server.MinecraftServer server) {
                        var file = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("metadata-idle-probe");
                        if (loginPhase == 3 || !java.nio.file.Files.isRegularFile(file)) return;
                        var level = server.overworld();
                        long key;
                        try { key = Long.parseLong(java.nio.file.Files.readString(file)); }
                        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                        var pos = new net.minecraft.world.level.ChunkPos(key);
                        var manager = ((imsng.player_to_player.mixin.LevelStateAccess) level).player_to_player$entityManager();
                        var storage = ((imsng.player_to_player.mixin.EntityManagerAccess) manager).player_to_player$storage();
                        var io = ((imsng.player_to_player.group.EntityColumnCache) storage).player_to_player$entityWorker();
                        if (loginPhase == 0) {
                            var item = new net.minecraft.world.entity.item.ItemEntity(level,
                                    pos.getMiddleBlockX() + 0.5, 280, pos.getMiddleBlockZ() + 0.5,
                                    new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND));
                            storedId = item.getUUID();
                            var entity = new net.minecraft.nbt.CompoundTag();
                            if (!item.save(entity)) throw new IllegalStateException("测试实体序列化失败");
                            var list = new net.minecraft.nbt.ListTag();
                            list.add(entity);
                            var column = net.minecraft.nbt.NbtUtils.addCurrentDataVersion(new net.minecraft.nbt.CompoundTag());
                            column.putIntArray("Position", new int[] {pos.x, pos.z});
                            column.put("Entities", list);
                            io.store(pos, column).join();
                            manager.updateChunkStatus(pos, net.minecraft.world.level.entity.Visibility.TRACKED);
                            loginPhase++;
                        } else if (loginPhase == 1) {
                            if (imsng.player_to_player.server.IdleSimulation.owns(level))
                                throw new IllegalStateException("临时实体列尚未卸载，中心已开始接管");
                            if (!manager.areEntitiesLoaded(key)) return;
                            if (manager.isLoaded(storedId)) throw new IllegalStateException("临时登录读入权威实体");
                            manager.updateChunkStatus(pos, net.minecraft.world.level.entity.Visibility.HIDDEN);
                            loginPhase++;
                        } else if (!manager.areEntitiesLoaded(key)) {
                            var read = io.loadAsync(pos).join().orElseThrow();
                            if (!storedId.equals(read.getList("Entities", 10).getCompound(0).getUUID("UUID")))
                                throw new IllegalStateException("临时实体列覆盖了已有实体");
                            loginPhase++;
                        }
                    }

                    private final net.minecraft.resources.ResourceLocation ledger =
                            new net.minecraft.resources.ResourceLocation("testmod", "balance");
                    private final net.minecraft.resources.ResourceLocation payout =
                            new net.minecraft.resources.ResourceLocation("testmod", "payout");
                    // 在真实模拟进程内创建只用于生成判断的计数器，不发新票也不实际生成实体。
                    /* SPAWN_COUNTING */
                    private void checkSpawns(net.minecraft.server.MinecraftServer server, java.nio.file.Path root)
                            throws Exception {
                        if (!java.nio.file.Files.exists(root.resolve("require-spawn-limit"))
                                || java.nio.file.Files.exists(root.resolve("spawn-restored"))) return;
                        var mob = net.minecraft.world.entity.MobCategory.MONSTER;
                        boolean allow = imsng.player_to_player.metadata.NaturalSpawnBudget.allows("minecraft:overworld", mob, 0);
                        if (!imsng.player_to_player.metadata.NaturalSpawnBudget.allows("minecraft:overworld",
                                net.minecraft.world.entity.MobCategory.CREATURE, 0)
                                || !imsng.player_to_player.metadata.NaturalSpawnBudget.allows("minecraft:the_nether", mob, 0))
                            return; // 等到收到完整新额度，不能把未收到回复时的暂停当成成功。
                        boolean limited = java.nio.file.Files.exists(root.resolve("spawn-limited"));
                        if (allow != limited) return;
                        var level = server.overworld();
                        var chunk = new net.minecraft.world.level.chunk.LevelChunk(level, new net.minecraft.world.level.ChunkPos(0, 0));
                        var state = net.minecraft.world.level.NaturalSpawner.createState(289,
                                java.util.List.of(), (pos, use) -> {},
                                new net.minecraft.world.level.LocalMobCapCalculator(level.getChunkSource().chunkMap));
                        var canSpawn = state.getClass().getDeclaredMethod("canSpawn", net.minecraft.world.entity.EntityType.class,
                                net.minecraft.core.BlockPos.class, net.minecraft.world.level.chunk.ChunkAccess.class);
                        canSpawn.setAccessible(true);
                        var zombie = net.minecraft.world.entity.EntityType.ZOMBIE;
                        var pos = new net.minecraft.core.BlockPos(0, 64, 0);
                        if (!Boolean.TRUE.equals(canSpawn.invoke(state, zombie, pos, chunk)))
                            throw new IllegalStateException("原版生成基线意外失败");
                        net.minecraft.world.level.NaturalSpawner.spawnForChunk(level, chunk, state, false, false, false);
                        if (!Boolean.valueOf(allow).equals(canSpawn.invoke(state, zombie, pos, chunk)))
                            throw new IllegalStateException("实际原版生成入口未执行全局额度");
                        java.nio.file.Files.createFile(root.resolve(limited ? "spawn-restored" : "spawn-limited"));
                    }

                    private int reported = -1;

                    private void ledgerTick(net.minecraft.server.MinecraftServer server, java.nio.file.Path root)
                            throws Exception {
                        if (!imsng.player_to_player.group.GroupRuntime.isManagedServer(server)) return;
                        // 元数据确认与换任期通知可能夹在同一个主线程回调中的两次读取之间。
                        // 暂停时不消费待提交文件；恢复后两份文档必须来自同一个已应用的镜像。
                        var batch = imsng.player_to_player.api.GlobalData.snapshotsIfReady(
                                server, java.util.Set.of(ledger, payout));
                        if (batch.isEmpty()) return;
                        var snapshot = batch.get().get(ledger);
                        if (snapshot.value().isPresent()) {
                            int value = snapshot.value().orElseThrow().getInt("balance");
                            var paired = batch.get().get(payout);
                            if (value == 61 ? (paired.revision() != 1
                                    || paired.value().orElseThrow().getInt("paid") != 39) : paired.value().isPresent())
                                throw new IllegalStateException("模组文档没有在同一补丁中传播");
                            if (value != reported) {
                                var update = new com.google.gson.JsonObject();
                                update.addProperty("balance", value);
                                try {
                                    imsng.player_to_player.util.JsonUtil.writeFileAtomic(root.resolve("mod-value.json"), update);
                                    reported = value;
                                } catch (java.nio.file.AccessDeniedException reading) {
                                    // 父进程仍在采样上一版文件，下一个观察刻再尝试发布，不改变事务逻辑。
                                    return;
                                }
                            }
                        }
                        var input = root.resolve("mod-ledger.json");
                        if (!java.nio.file.Files.isRegularFile(input)) return;
                        var req = imsng.player_to_player.util.JsonUtil.readFile(input, com.google.gson.JsonObject.class);
                        String key = req.get("id").getAsString();
                        java.nio.file.Files.move(input, root.resolve(key + ".request"),
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                        var value = new net.minecraft.nbt.CompoundTag();
                        value.putInt("balance", req.get("balance").getAsInt());
                        var revision = req.get("revision").getAsLong();
                        var operation = java.util.UUID.fromString(req.get("operation").getAsString());
                        java.util.concurrent.CompletableFuture<imsng.player_to_player.api.GlobalData.Status> response;
                        if (revision == 0 || revision == 2) {
                            response = imsng.player_to_player.api.GlobalData.compareAndSet(server, ledger, revision,
                                    operation, java.util.Optional.of(value)).thenApply(result -> result.status());
                        } else {
                            var paid = new net.minecraft.nbt.CompoundTag();
                            paid.putInt("paid", 100 - value.getInt("balance"));
                            response = imsng.player_to_player.api.GlobalData.compareAndSetAll(server, operation,
                                    java.util.Map.of(ledger, new imsng.player_to_player.api.GlobalData.Update(
                                            revision, java.util.Optional.of(value)),
                                            payout, new imsng.player_to_player.api.GlobalData.Update(
                                            0, java.util.Optional.of(paid)))).thenApply(result -> {
                                var snapshots = result.snapshots();
                                if (snapshots.size() != 2 || snapshots.get(ledger).revision() != 2
                                        || snapshots.get(payout).revision() != 1
                                        || snapshots.get(ledger).value().orElseThrow().getInt("balance") != 61
                                        || snapshots.get(payout).value().orElseThrow().getInt("paid") != 39)
                                    throw new IllegalStateException("两份模组文档回执不一致");
                                return result.status();
                            });
                        }
                        response.whenComplete((receipt, failure) -> {
                            try {
                                var temp = root.resolve(key + ".pending");
                                java.nio.file.Files.writeString(temp,
                                        failure == null ? receipt.name() : failure.toString());
                                java.nio.file.Files.move(temp, root.resolve(key + ".result"));
                            } catch (Exception e) { throw new IllegalStateException(e); }
                        });
                    }

                    public void onInitialize() {
                        imsng.player_to_player.api.GlobalData.register(ledger, 1, (group, before, after) ->
                                after.isPresent() && after.get().getInt("balance") >= 0);
                        imsng.player_to_player.api.GlobalData.register(payout, 2, (group, before, after) ->
                                after.isPresent() && after.get().getInt("paid") >= 0);
                        imsng.player_to_player.api.GlobalData.registerInvariant(
                                new net.minecraft.resources.ResourceLocation("testmod", "conservation"),
                                java.util.Set.of(ledger, payout), (group, before, after) -> {
                                    var paid = after.get(payout).value();
                                    return paid.isEmpty() || after.get(ledger).value().orElseThrow().getInt("balance")
                                            + paid.get().getInt("paid") == 100;
                                });
                        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.START_SERVER_TICK.register(this::loginColumn);
                        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_WORLD_TICK.register(this::prepareSpawnSample);
                        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(server -> {
                            try {
                                var root = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
                                splitCheckpointProbe(root);
                                ledgerTick(server, root);
                                checkSpawns(server, root);
                                if (java.nio.file.Files.exists(root.resolve("dead-player"))
                                        && !java.nio.file.Files.exists(root.resolve("dead-ready"))) {
                                    var context = imsng.player_to_player.core.NodeContext.get();
                                    var profile = new com.mojang.authlib.GameProfile(context.clientId(), "first");
                                    var player = new net.minecraft.server.level.ServerPlayer(server, server.overworld(),
                                            profile, net.minecraft.server.level.ClientInformation.createDefault());
                                    var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
                                    var channel = new io.netty.channel.embedded.EmbeddedChannel(connection);
                                    channel.attr(net.minecraft.network.Connection.ATTRIBUTE_SERVERBOUND_PROTOCOL).set(
                                            net.minecraft.network.ConnectionProtocol.PLAY.codec(net.minecraft.network.protocol.PacketFlow.SERVERBOUND));
                                    channel.attr(net.minecraft.network.Connection.ATTRIBUTE_CLIENTBOUND_PROTOCOL).set(
                                            net.minecraft.network.ConnectionProtocol.PLAY.codec(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND));
                                    player.connection = new net.minecraft.server.network.ServerGamePacketListenerImpl(server, connection,
                                            player, new net.minecraft.server.network.CommonListenerCookie(profile, 0, player.clientInformation()));
                                    player.setServerLevel(server.getLevel(net.minecraft.world.level.Level.END));
                                    player.setPos(99, -295, 0);
                                    player.setHealth(0);
                                    ((imsng.player_to_player.group.RespawnGate.Request) player).player_to_player$setWaitingForRespawn(true);
                                    server.getPlayerList().getPlayers().add(player);
                                    java.nio.file.Files.createFile(root.resolve("dead-ready"));
                                }
                                if (server.overworld() == null || ++samples % 5 != 0) return;
                                var json = new com.google.gson.JsonObject();
                                var idle = root.resolve("metadata-idle-probe");
                                if (java.nio.file.Files.isRegularFile(idle)) {
                                    long key = Long.parseLong(java.nio.file.Files.readString(idle));
                                    var position = new net.minecraft.world.level.ChunkPos(key);
                                    var level = server.overworld();
                                    var block = new net.minecraft.core.BlockPos(position.getMiddleBlockX(), 280,
                                            position.getMiddleBlockZ());
                                    json.addProperty("players", server.getPlayerCount());
                                    json.addProperty("loginColumnIsolated", loginPhase == 3);
                                    json.addProperty("forced", level.getForcedChunks().contains(key));
                                    if (idleItem == null && level.getChunkSource().getChunkNow(position.x, position.z) != null
                                            && level.isPositionEntityTicking(block)) {
                                        var item = new net.minecraft.world.entity.item.ItemEntity(level,
                                                block.getX() + 0.5, 280, block.getZ() + 0.5,
                                                new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE));
                                        item.setNoGravity(true);
                                        if (level.addFreshEntity(item)) {
                                            idleItem = item;
                                            // 同一坐标新增原版出口票，确认交回时保留的是运行后的剩余时间。
                                            level.getChunkSource().addRegionTicket(
                                                    net.minecraft.server.level.TicketType.PORTAL, position, 3, block);
                                        }
                                    }
                                    if (idleItem != null) json.addProperty("itemId", idleItem.getUUID().toString());
                                    json.addProperty("itemTicks", idleItem == null ? 0 : idleItem.tickCount);
                                }
                                json.addProperty("sample", samples / 5);
                                json.addProperty("controlPort", imsng.player_to_player.server.PortSyncServer.publishedControlPort());
                                json.addProperty("frozen", imsng.player_to_player.group.GroupRuntime.isTickFrozen());
                                json.addProperty("dayTime", server.overworld().getDayTime());
                                json.addProperty("gameTime", server.overworld().getGameTime());
                                json.addProperty("bossCount", server.getCustomBossEvents().getEvents().size());
                                json.addProperty("borderRemaining", server.overworld().getWorldBorder().getLerpRemainingTime());
                                json.addProperty("ready", imsng.player_to_player.metadata.MetadataClient.isSimulationReady());
                                var state = imsng.player_to_player.metadata.MetadataClient.snapshot();
                                if (state != null) { json.addProperty("version", state.version()); json.addProperty("term", state.term()); }
                                java.nio.file.Files.writeString(root.resolve("metadata-smoke-status.tmp"), json.toString());
                                // Windows 下测试进程恰好在读上一帧时可能拒绝原子替换。
                                // 只重试探针文件发布，仍然要求原子更新；持续失败则保留原始异常。
                                for (int attempt = 0; ; attempt++) {
                                    try {
                                        java.nio.file.Files.move(root.resolve("metadata-smoke-status.tmp"),
                                                root.resolve("metadata-smoke-status.json"),
                                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                        break;
                                    } catch (java.nio.file.AccessDeniedException busy) {
                                        if (attempt >= 5) throw busy;
                                        Thread.sleep(2);
                                    }
                                }
                            } catch (Exception failure) { throw new IllegalStateException(failure); }
                        });
                    }

                    // 测试专用：只控制真实checkpoint的完成时机，并准备一个没有区块的离组成员。
                    // 合并和分离请求都走 ControlServer 注册的生产入口，不替换迁移许可。
                    private static void splitCheckpointProbe(java.nio.file.Path root) throws Exception {
                        var probe = root.resolve("metadata-split-probe");
                        if (!java.nio.file.Files.isDirectory(probe)) return;
                        var current = imsng.player_to_player.metadata.MetadataService.class.getDeclaredField("current");
                        current.setAccessible(true);
                        var service = current.get(null);
                        if (service == null) return;
                        if (java.nio.file.Files.isRegularFile(probe.resolve("member.json"))
                                && !java.nio.file.Files.exists(probe.resolve("member-added"))) {
                            var member = imsng.player_to_player.util.JsonUtil.parseObject(
                                    java.nio.file.Files.readString(probe.resolve("member.json")));
                            var groupsField = service.getClass().getDeclaredField("groups"); groupsField.setAccessible(true);
                            var groups = (imsng.player_to_player.server.GroupTable) groupsField.get(service);
                            if (!groups.addSecondary(java.util.UUID.fromString(member.get("source").getAsString()),
                                    java.util.UUID.fromString(member.get("member").getAsString())))
                                throw new IllegalStateException("probe source group missing");
                            java.nio.file.Files.writeString(probe.resolve("member-added"), "ready");
                        }
                        for (String phase : java.util.List.of("prepare", "commit", "merge")) {
                            if (!java.nio.file.Files.exists(probe.resolve(phase + "-arm"))
                                    || java.nio.file.Files.exists(probe.resolve(phase + "-submitted"))) continue;
                            var field = service.getClass().getDeclaredField("checkpoints"); field.setAccessible(true);
                            Object writer = field.get(service);
                            var drain = writer.getClass().getDeclaredMethod("drain"); drain.setAccessible(true); drain.invoke(writer);
                            if ("merge".equals(phase)) {
                                // 两个新组首轮安全报告都已抵达才能注入磁盘等待，排除真实未就绪这一独立因素。
                                var pair = imsng.player_to_player.util.JsonUtil.parseObject(
                                        java.nio.file.Files.readString(probe.resolve("merge-arm")));
                                if (!imsng.player_to_player.metadata.MetadataService.transferAllowed(
                                        java.util.UUID.fromString(pair.get("source").getAsString()))
                                        || !imsng.player_to_player.metadata.MetadataService.transferAllowed(
                                        java.util.UUID.fromString(pair.get("target").getAsString()))) continue;
                            }
                            var storeField = service.getClass().getDeclaredField("store"); storeField.setAccessible(true);
                            var store = (imsng.player_to_player.metadata.MetadataStore) storeField.get(service);
                            var writeType = Class.forName("imsng.player_to_player.metadata.MetadataCheckpointWriter$Write");
                            Object write = java.lang.reflect.Proxy.newProxyInstance(writeType.getClassLoader(),
                                    new Class<?>[] { writeType }, (proxy, method, args) -> {
                                        if (!method.getName().equals("run")) throw new UnsupportedOperationException(method.getName());
                                        java.nio.file.Files.writeString(probe.resolve(phase + "-armed"), "waiting");
                                        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
                                        while (!java.nio.file.Files.exists(probe.resolve(phase + "-release"))) {
                                            if (System.nanoTime() >= deadline) throw new java.io.IOException("split checkpoint probe timed out");
                                            Thread.sleep(10);
                                        }
                                        var changes = new net.minecraft.nbt.CompoundTag();
                                        changes.putString("__p2pSplitCheckpointProbe", phase);
                                        return store.checkpointChanges(changes, java.util.Set.of());
                                    });
                            var submit = writer.getClass().getDeclaredMethod("submit", writeType); submit.setAccessible(true);
                            java.nio.file.Files.writeString(probe.resolve(phase + "-submitted"), "submitted");
                            if (!Boolean.TRUE.equals(submit.invoke(writer, write))) throw new IllegalStateException("probe checkpoint not submitted");
                        }
                    }
                }
                """.replace("/* SPAWN_COUNTING */", SpawnCountingProbe.SOURCE), StandardCharsets.UTF_8);
        Path classes = root.resolve("fixture-classes"); Files.createDirectories(classes);
        int code = ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "17", "-encoding", "UTF-8",
                "-classpath", development.classpath(), "-d", classes.toString(), source.toString());
        assertEquals(0, code, "真实运行观测模组编译失败");
        Path jarPath = root.resolve("metadata-observer.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jar.putNextEntry(new JarEntry("fabric.mod.json"));
            jar.write("""
                    {"schemaVersion":1,"id":"metadata_smoke_observer","version":"1.0.0","environment":"server",
                    "entrypoints":{"main":["metadatafixture.MetadataObserver"%s]},"depends":{"fabricloader":">=0.15.0"}}
                    """.formatted(machineProbe != null ? ",\"" + machineProbe.getName() + "\"" : "").getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
            jar.putNextEntry(new JarEntry("metadatafixture/MetadataObserver.class"));
            jar.write(Files.readAllBytes(classes.resolve("metadatafixture/MetadataObserver.class"))); jar.closeEntry();
            if (machineProbe != null) {
                String path = machineProbe.getName().replace('.', '/') + ".class";
                jar.putNextEntry(new JarEntry(path));
                try (var data = machineProbe.getResourceAsStream("/" + path)) {
                    Objects.requireNonNull(data).transferTo(jar);
                }
                jar.closeEntry();
            }
        }
        return jarPath;
    }

    private static void createScheduledFunction(Path pack) throws IOException {
        Files.createDirectories(pack.resolve("data/smoke/functions"));
        Files.writeString(pack.resolve("pack.mcmeta"),
                "{\"pack\":{\"pack_format\":26,\"description\":\"Metadata schedule smoke\"}}", StandardCharsets.UTF_8);
        // @s 不存在是原版计划函数的服务端源语义，测试不依赖任何登录玩家实体。
        Files.writeString(pack.resolve("data/smoke/functions/once.mcfunction"),
                "time add 77\nexecute if entity @s run time add 9999\n", StandardCharsets.UTF_8);
    }

    private static void assertAccepted(ControlMessage message) {
        assertTrue(message.type() != MessageType.ERROR && JsonUtil.getBoolean(message.json(), "accepted", false), message.json().toString());
    }
    /** 先绑定再读取真实端口。旧的“探测后释放”在密集回环联测中会与游戏监听器或其他测试抢占。 */
    private static int boundControlPort(Path center) throws IOException {
        var status = JsonUtil.readFile(center.resolve("metadata-smoke-status.json"), JsonObject.class);
        int port = JsonUtil.getInt(status, "controlPort", 0);
        if (port < 1 || port > 65535) throw new IOException("中心尚未发布实际控制端口");
        return port;
    }
    private static Path javaExecutable() { return Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").contains("Windows") ? "java.exe" : "java"); }
    private static void waitUntil(String description, Duration timeout, BooleanSupplier condition) throws Exception {
        long until = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < until) { if (condition.getAsBoolean()) return; Thread.sleep(50); }
        fail("等待超时: " + description);
    }
    private static void stopProcess(Process process) {
        try { if (!process.waitFor(20, TimeUnit.SECONDS)) { process.destroy(); if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS); } }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); process.destroyForcibly(); }
    }
    private static String tail(Path log) {
        try {
            // 开发启动器可能按 Windows native.encoding 输出；坏字符不能掩盖真正的失败堆栈。
            String value = new String(Files.readAllBytes(log), java.nio.charset.Charset.forName(
                    System.getProperty("native.encoding", StandardCharsets.UTF_8.name())));
            return value.substring(Math.max(0, value.length() - 12000));
        }
        catch (IOException ignored) { return "尚无日志"; }
    }
}
