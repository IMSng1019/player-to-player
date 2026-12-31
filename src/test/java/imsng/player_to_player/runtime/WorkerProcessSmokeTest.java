package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.core.*;
import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.env.EnvironmentPreflightInfo;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.metadata.*;
import net.fabricmc.api.ModInitializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import javax.tools.ToolProvider;
import java.io.*;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式开启的真实独立Fabric服务端冒烟验收。无需图形客户端或公网中心服，可使用本次
 * 构建的开发描述，或只读现场环境的启动依赖与正式 remap JAR。两个模式均检查
 * server-only模组真实加载、同步配置真实读取、零出生点申请、身份桥接与持久化退出。
 */
@EnabledIfSystemProperty(named = "p2p.worker.smoke", matches = "true")
class WorkerProcessSmokeTest {
    @TempDir Path temporary;

    @Test void cancellingBeforeReadyNeverLeavesARunningWorkerOrPublishesAWorld() throws Exception {
        Path environment = temporary.resolve("cancel-environment"); Files.createDirectories(environment);
        Path folder = temporary.resolve("cancel-session"); Files.createDirectories(folder);
        NodeContext context = NodeContext.get();
        P2PPaths paths = new P2PPaths(temporary.resolve("cancel-game")); paths.ensureBaseDirs();
        context.setPaths(paths); context.setConfig(GlobalConfig.loadOrCreate(paths.globalConfig(), NodeMode.CLIENT));
        context.setMode(NodeMode.CLIENT); context.setClientRole(ClientRole.PRIMARY);
        context.setClientId(UUID.randomUUID()); context.setGroupId(context.clientId()); context.setPlayerName("CancelProbe");
        ControlConnection remote = new ControlConnection() {
            public void send(ControlMessage message) { }
            public CompletableFuture<ControlMessage> request(ControlMessage message) { return new CompletableFuture<>(); }
            public SocketAddress remoteAddress() { return null; }
            public UUID peerId() { return null; }
            public void setPeerId(UUID peer) { }
            public boolean isOpen() { return true; }
            public void close() { }
        };
        var manifest = new imsng.player_to_player.env.EnvironmentManifest(Map.of());
        var launched = CompletableFuture.supplyAsync(() -> {
            try { return WorkerProcess.start(folder, environment, "world", folder.resolve("data"), "world", "",
                    context.groupId(), remote, Map.of("eula", "true"), manifest, manifest.globalHash()); }
            catch (Exception error) { throw new CompletionException(error); }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!WorkerProcess.isStarting() && !launched.isDone() && System.nanoTime() < deadline) Thread.sleep(1);
        assertTrue(WorkerProcess.isStarting());
        WorkerProcess.closeSession();
        assertThrows(ExecutionException.class, () -> launched.get(40, TimeUnit.SECONDS));
        assertFalse(WorkerProcess.isRunning(), "取消完成前必须等待本代安装及子JVM清理，之后不得自动切入世界");
    }

    @Test void startsDedicatedFabricWithServerOnlyModAndStopsThroughIpc() throws Exception {
        exerciseWorker(false, false);
    }

    @Test void parkedWorkerCannotOpenTheWorldBeforePromotionAndIsReusedAfterwards() throws Exception {
        exerciseWorker(true, false);
    }

    @Test void configurationChangedWhileParkedFallsBackToVerifiedColdLaunch() throws Exception {
        exerciseWorker(true, true);
    }

    @Test void expiredRecoveryStopsOfflineWithoutAdoptingOrSendingMetadata() throws Exception {
        exerciseWorker(false, false, ExitMode.ISOLATED, false);
    }

    @Test void stoppedBeforeManifestCannotPromiseALocalBundle() throws Exception {
        exerciseWorker(false, false, ExitMode.STOPPED_EARLY, false);
    }

    private void exerciseWorker(boolean warm, boolean invalidate) throws Exception {
        exerciseWorker(warm, invalidate, ExitMode.NORMAL, false);
    }

    @Test void parkedWorkerWithStaleCustomRootDataMustRestartBeforeTakingOver() throws Exception {
        exerciseWorker(true, false, ExitMode.NORMAL, true);
    }

    private enum ExitMode { NORMAL, ISOLATED, STOPPED_EARLY }

    private void exerciseWorker(boolean warm, boolean invalidate, ExitMode exitMode, boolean customRoot) throws Exception {
        boolean isolate = exitMode == ExitMode.ISOLATED;
        Path environment = temporary.resolve("environment");
        Files.createDirectories(environment.resolve("mods"));
        Files.createDirectories(environment.resolve("config"));
        prepareProductionEnvironment(environment);
        Files.writeString(environment.resolve("config/worker-fixture.txt"), "authority-config-17", StandardCharsets.UTF_8);
        createServerOnlyFixture(environment.resolve("mods/worker-fixture.jar"));
        var synthetic = SyntheticModPack.requested();
        synthetic.generate(temporary, environment);
        NodeContext context = NodeContext.get();
        P2PPaths paths = new P2PPaths(temporary.resolve("game"));
        paths.ensureBaseDirs();
        // 沿用真实的世界目录分隔符。两种启动都必须从转义后的目录加载 JAR，
        // 而会话、退出包、进程锁和实际存档要继续归属原世界。
        Path folder = paths.worldFolder("realm", "town+east");
        Path installation = P2PPaths.workerInstallation(folder);
        Files.createDirectories(folder);
        context.setPaths(paths);
        context.setConfig(GlobalConfig.loadOrCreate(paths.globalConfig(), NodeMode.CLIENT));
        context.setMode(NodeMode.CLIENT);
        context.setClientRole(ClientRole.PRIMARY);
        context.setClientId(UUID.randomUUID());
        context.setGroupId(context.clientId());
        context.setPlayerName("WorkerProbe");
        AtomicInteger claims = new AtomicInteger();
        var returnTickets = new java.util.concurrent.atomic.AtomicBoolean();
        var attempted = new CompletableFuture<JsonObject>();
        MetadataSnapshot metadata = metadataFixture(synthetic);
        MetadataLineage lineage = MetadataLineage.require(metadata.data());
        byte[] metadataBytes = MetadataWire.encode(MetadataWire.snapshotToTag(metadata));
        AtomicInteger metadataAcks = new AtomicInteger();
        // 成功预热后实际晋升的用例走正式准备入口，模拟中心还在维持旧版静态环境，
        // 但另一主端已经交付了更新后的模组数据。子服启动前应只替换动态文件。
        boolean promotion = warm && !invalidate;
        // 新建的测试配置只模拟两种启动时的重写。指定真实整合包时只检查整合包自身的文件。
        boolean generatedConfigs = promotion && !customRoot && System.getProperty("p2p.worker.fixture", "").isBlank();
        String vmp = "#Configuration file for VMP\n#Wed Dec 30 02:53:25 CST 2026\nuse_async_chunks_on_login=true\n";
        String c2me = "version = 3\n[ioSystem]\n# (Default: false)\nreplaceImpl = \"default\"\nasync = false\n";
        if (generatedConfigs) {
            Files.writeString(environment.resolve("config/vmp.properties"), vmp);
            Files.writeString(environment.resolve("config/c2me.toml"), c2me);
        }
        String savedPath = "world/data/worker-fixture.dat";
        byte[] latestBytes = "current-data".getBytes(StandardCharsets.UTF_8);
        String customPath = "ExampleMod/progress.json";
        var currentEntry = new EnvironmentManifest.Entry(Sha256.hex(latestBytes), latestBytes.length);
        var latest = new EnvironmentManifest(customRoot ? Map.of(savedPath, currentEntry, customPath, currentEntry)
                : Map.of(savedPath, currentEntry));
        if (customRoot) {
            Files.createDirectories(environment.resolve("ExampleMod"));
            Files.writeString(environment.resolve(customPath), "initial-data");
            Files.writeString(environment.resolve("ExampleMod/removed.json"), "removed");
        }
        if (promotion) {
            Files.createDirectories(environment.resolve("world/data"));
            Files.writeString(environment.resolve(savedPath), "initial-data");
        }
        ControlConnection remote = new ControlConnection() {
            public void send(ControlMessage message) { }
            public CompletableFuture<ControlMessage> request(ControlMessage message) {
                if (promotion && message.type() == MessageType.ENV_CHANGED) {
                    assertEquals("saved_data", message.json().get("action").getAsString());
                    var info = new EnvironmentPreflightInfo(1, 0, "world", "world",
                            latest.globalHash(), "a".repeat(64), Map.of());
                    var descriptor = info.toJson();
                    var dynamic = new com.google.gson.JsonArray();
                    if (customRoot) dynamic.add("ExampleMod");
                    descriptor.add("dynamicPaths", dynamic);
                    return CompletableFuture.completedFuture(message.reply(MessageType.ENV_CHANGED, descriptor, null));
                }
                if (promotion && message.type() == MessageType.ENV_MANIFEST_REQUEST) {
                    assertEquals(latest.globalHash(), message.json().get("snapshotId").getAsString());
                    var json = new JsonObject();
                    json.addProperty("snapshotId", latest.globalHash());
                    json.addProperty("filteredHash", latest.globalHash());
                    json.add("manifest", latest.toJson());
                    return CompletableFuture.completedFuture(message.reply(MessageType.ENV_MANIFEST, json, null));
                }
                if (promotion && message.type() == MessageType.ENV_FILE_REQUEST) {
                    var json = message.json().deepCopy();
                    String requested = json.get("path").getAsString();
                    assertTrue(requested.equals(savedPath) || (customRoot && requested.equals(customPath)));
                    assertEquals(latest.globalHash(), json.get("snapshotId").getAsString());
                    json.addProperty("total", latestBytes.length);
                    json.addProperty("last", true);
                    return CompletableFuture.completedFuture(message.reply(MessageType.ENV_FILE_DATA, json, latestBytes));
                }
                if (message.type() == MessageType.METADATA_SNAPSHOT_REQUEST) {
                    JsonObject header = new JsonObject();
                    lineage.putInto(header);
                    return CompletableFuture.completedFuture(message.reply(MessageType.METADATA_SNAPSHOT, header, metadataBytes));
                }
                if (message.type() == MessageType.METADATA_ACK) {
                    metadataAcks.incrementAndGet();
                    JsonObject ack = new JsonObject(); ack.addProperty("accepted", true);
                    lineage.putInto(ack);
                    return CompletableFuture.completedFuture(message.reply(MessageType.METADATA_ACK, ack, null));
                }
                if (message.type() == MessageType.IDLE_TICKETS && returnTickets.get()) {
                    var chunks = new com.google.gson.JsonArray();
                    chunks.add("minecraft:overworld;500;-500");
                    JsonObject body = new JsonObject();
                    body.add("chunks", chunks);
                    body.add("forced", chunks.deepCopy());
                    return CompletableFuture.completedFuture(message.reply(MessageType.IDLE_TICKETS, body, null));
                }
                if (message.type() == MessageType.CHUNK_CLAIM_REQUEST) {
                    claims.incrementAndGet();
                    attempted.complete(message.json());
                    JsonObject denied = new JsonObject();
                    denied.addProperty("granted", false);
                    return CompletableFuture.completedFuture(message.reply(MessageType.CHUNK_CLAIM_RESPONSE, denied, null));
                }
                JsonObject error = new JsonObject(); error.addProperty("code", "SMOKE_NO_WORLD_DEMAND");
                return CompletableFuture.completedFuture(message.reply(MessageType.ERROR, error, null));
            }
            public SocketAddress remoteAddress() { return null; }
            public UUID peerId() { return context.clientId(); }
            public void setPeerId(UUID peer) { }
            public boolean isOpen() { return true; }
            public void close() { }
        };
        WorkerProcess.setStopListener(() -> { });
        WorkerProcess.setStoppedFlush(path -> CompletableFuture.completedFuture(null));
        var manifest = imsng.player_to_player.env.EnvironmentScanner.scan(environment, java.util.List.of());
        boolean checkShadow = promotion && !customRoot;
        // 控制中心用本测试的有界应答，计算 JVM、匿名管道、回环复制与 Fabric 初始化均走正式实现。
        if (checkShadow) WorkerProcess.registerForwarders(new ControlClient("127.0.0.1", 1), remote,
                true, true, true);
        try {
            var settings = Map.of("view-distance", "2", "simulation-distance", "2", "eula", "true");
            if (warm) {
                context.setClientRole(ClientRole.SECONDARY);
                WorkerProcess.prewarm(folder, environment, "world", folder.resolve("data"), "world",
                        remote, settings, manifest, manifest.globalHash());
                Path console = folder.resolve("runtime/worker-console.log");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                while (!Files.exists(console) || !Files.readString(console, StandardCharsets.ISO_8859_1)
                        .contains("event=worker_parked")) {
                    assertTrue(System.nanoTime() < deadline, "预热计算进程没有到达授权等待点");
                    Thread.sleep(50);
                }
                if (checkShadow) {
                    var sample = new TickRelayTest();
                    var lease = UUID.randomUUID();
                    var pipe = WorkerProcess.shadowFor(remote);
                    assertNotNull(pipe);
                    while (!pipe.ready() && System.nanoTime() < deadline) Thread.sleep(10);
                    assertTrue(pipe.ready());
                    for (int tick = 1; tick <= 32; ++tick) {
                        var state = sample.sample(tick, tick == 1, 512);
                        var applied = pipe.publish(lease, sample.host, state.wire());
                        assertNotNull(applied);
                        assertEquals(tick, applied.sequence());
                        assertEquals(1, applied.chunks());
                    }
                }
                assertFalse(WorkerProcess.isRunning());
                assertFalse(Files.exists(folder.resolve("data/world")));
                assertEquals(0, claims.get());
                assertEquals(0, metadataAcks.get());
                if (invalidate) Files.writeString(installation.resolve("config/worker-fixture.txt"),
                        "changed-before-activation");
                if (generatedConfigs) {
                    var config = installation.resolve("config");
                    Files.writeString(config.resolve("vmp.properties"), vmp.replace("02:53:25", "03:04:25"));
                    Files.writeString(config.resolve("c2me.toml"),
                            "version = 3\n[ioSystem]\nasync = false\n# (Default: true)\nreplaceImpl = \"default\"\n");
                }
                context.setClientRole(ClientRole.PRIMARY);
            }
            if (promotion) {
                MetadataFiles.prepareSave(environment.resolve("world"), folder.resolve("data/world"),
                        metadata, System.currentTimeMillis());
                assertEquals("initial-data", Files.readString(folder.resolve("data").resolve(savedPath)));
            }
            int port = WorkerProcess.start(folder, environment, "world", folder.resolve("data"),
                    "world", metadata.worldId(), promotion ? lineage : null, context.groupId(), remote,
                    settings, manifest, manifest.globalHash(), phase -> { });
            assertTrue(port > 0);
            assertEquals(folder, WorkerProcess.currentWorldFolder());
            assertEquals(installation, WorkerProcess.currentDirectory());
            assertTrue(Files.isRegularFile(installation.resolve(RuntimeInstallation.CACHE_IDENTITY)),
                    "不能因实际安装目录与会话目录分开而漏发 Loader 缓存标记");
            if (generatedConfigs) {
                var config = WorkerProcess.currentDirectory().resolve("config");
                assertEquals(vmp, Files.readString(config.resolve("vmp.properties")));
                assertEquals(c2me, Files.readString(config.resolve("c2me.toml")));
                assertTrue(Files.readString(folder.resolve("runtime/worker-console.log"), StandardCharsets.ISO_8859_1)
                        .contains("event=worker_unparked"), "仅格式变化的预热服不应退回冷启动");
            }
            if (promotion) {
                assertArrayEquals(latestBytes, Files.readAllBytes(WorkerProcess.currentSaveDirectory()
                        .resolve("data/worker-fixture.dat")));
                assertEquals("initial-data", Files.readString(environment.resolve(savedPath)));
            }
            if (customRoot) {
                assertArrayEquals(latestBytes, Files.readAllBytes(WorkerProcess.currentDirectory().resolve(customPath)));
                assertFalse(Files.exists(WorkerProcess.currentDirectory().resolve("ExampleMod/removed.json")));
                assertEquals(currentEntry, WorkerProcess.installedManifest().files().get(customPath));
                assertEquals("initial-data", Files.readString(environment.resolve(customPath)));
            }
            assertTrue(WorkerProcess.isManagedWorld());
            synthetic.verify(WorkerProcess.currentDirectory());
            assertTrue(metadataAcks.get() > 0, "子服启动后必须应用快照并完成元数据版本确认");
            assertEquals(metadata.version(), WorkerProcess.metadataVersion());
            assertEquals(metadata.term(), WorkerProcess.metadataTerm());
            assertEquals("SERVER|authority-config-17", Files.readString(
                    WorkerProcess.currentDirectory().resolve("worker-fixture-result.txt"), StandardCharsets.UTF_8));
            if (exitMode == ExitMode.STOPPED_EARLY) {
                // 复现计算服崩溃之后的事件顺序，不故意破坏原版世界。SERVER_STOPPED 已到，
                // 但 detach 时没有清单，图形端随后开启的退出事务不可能等到任何最终包。
                WorkerProcess.stopForExit().get(45, TimeUnit.SECONDS);
                UUID shutdown = UUID.randomUUID();
                assertThrows(ExecutionException.class, () -> WorkerProcess.beginExitDrain(shutdown).get(5, TimeUnit.SECONDS));
                assertThrows(ExecutionException.class, () -> WorkerProcess.stopForLocalExit(shutdown).get(5, TimeUnit.SECONDS),
                        "仅凭计算服已停止不能让图形端继续等待不会生成的退出包");
                return;
            }
            // 直接接子服即使伪造正确玩家名也必须拒绝；走父进程授权桥时，服务端返回
            // 的UUID必须为权威会话UUID，不能信任客户端hello里自报的UUID或离线算法。
            try (Socket unauthorized = new Socket("127.0.0.1", port)) {
                unauthorized.setSoTimeout(10000);
                loginHello(unauthorized, port, context.playerName(), context.clientId());
                assertEquals(0, readVarInt(new DataInputStream(new ByteArrayInputStream(readFrame(unauthorized)))));
            }
            int bridge = WorkerProcess.openLocalPlayerBridge();
            // 用中心服同格式的已认证资料驱动父进程缓存、IPC授权与真实原版登录包。
            // 此处不访问真实账号；验证签名原样传输，签名真伪仍由原版客户端负责校验。
            var profile = new com.mojang.authlib.GameProfile(context.clientId(), context.playerName());
            profile.getProperties().put("textures", new com.mojang.authlib.properties.Property(
                    "textures", "signed-skin-fixture", "mojang-signature-fixture"));
            JsonObject member = new JsonObject();
            member.addProperty("uuid", context.clientId().toString());
            member.addProperty("name", context.playerName());
            member.addProperty("level", 2);
            member.add("properties", PlayerProfileWire.properties(profile));
            var members = new com.google.gson.JsonArray(); members.add(member);
            JsonObject permissions = new JsonObject();
            permissions.addProperty("groupId", context.groupId().toString()); permissions.add("members", members);
            JsonObject oldGroup = permissions.deepCopy();
            oldGroup.addProperty("groupId", UUID.randomUUID().toString());
            WorkerProcess.updatePermissions(oldGroup);
            try (Socket authorized = new Socket("127.0.0.1", bridge)) {
                authorized.setSoTimeout(300);
                loginHello(authorized, bridge, context.playerName(), UUID.randomUUID());
                assertThrows(java.net.SocketTimeoutException.class, () -> authorized.getInputStream().read(),
                        "新主不能用旧组名单或空profile先行登录；应等待本组已认证资料");
                WorkerProcess.updatePermissions(permissions);
                authorized.setSoTimeout(15000);
                var loginProfile = readLoginProfile(authorized);
                assertEquals(context.clientId(), loginProfile.getId());
                assertEquals(context.playerName(), loginProfile.getName());
                var textures = loginProfile.getProperties().get("textures");
                assertEquals(1, textures.size(), "真实登录包必须保留签名皮肤属性");
                assertEquals("signed-skin-fixture", textures.iterator().next().value());
                assertEquals("mojang-signature-fixture", textures.iterator().next().signature());
            }
            assertEquals(0, claims.get(), "没有玩家时子服不得申请原版出生点常加载区块");
            // 前半段中心不支持票据请求；启用后即使远端无人观看，也应从普通归属申请开始。
            // 中心始终拒绝所有权，任何依赖区块都不能被错误登记进退出清单。
            returnTickets.set(true);
            JsonObject requested = attempted.get(30, TimeUnit.SECONDS);
            assertEquals("minecraft:overworld", requested.get("dimension").getAsString());
            assertTrue(Math.abs(requested.get("x").getAsInt() - 500) <= 16);
            assertTrue(Math.abs(requested.get("z").getAsInt() + 500) <= 16);
            // 用已持久化的权威玩家文件驱动真正的child退出尾部发布，核对stop事件和
            // 最终数据是两个屏障，父进程收到/验证bundle后子服才得到发布确认。
            var player = new net.minecraft.nbt.CompoundTag();
            player.putString("Dimension", "minecraft:overworld");
            var position = new net.minecraft.nbt.ListTag();
            position.add(net.minecraft.nbt.DoubleTag.valueOf(1.5));
            position.add(net.minecraft.nbt.DoubleTag.valueOf(80));
            position.add(net.minecraft.nbt.DoubleTag.valueOf(-3.5));
            player.put("Pos", position); player.putLong("ProbeValue", 170024L);
            Path playerDir = WorkerProcess.currentSaveDirectory().resolve("playerdata"); Files.createDirectories(playerDir);
            Files.write(playerDir.resolve(context.clientId() + ".dat"), imsng.player_to_player.group.PlayerStateNbt.encode(player));
            var bundle = new CompletableFuture<imsng.player_to_player.group.ExitBundle>();
            WorkerProcess.setExitBundleListener(bundle::complete);
            var exit = WorkerProcess.beginExitDrain(UUID.randomUUID()).get(15, TimeUnit.SECONDS);
            assertTrue(exit.chunks().isEmpty(), "交回意向不能在 claim 之前变成占用");
            // 模拟中心重启：替换连接只允许核对同一世界的新任期快照。首次由父进程
            // 在 EXIT_BEGIN 前确认身份，第二次必须由冻结后的子进程按真实 IPC 请求。
            AtomicInteger exitReads = new AtomicInteger();
            var restarted = new MetadataSnapshot(metadata.worldId(), metadata.version(),
                    metadata.term() + 1, metadata.data());
            byte[] restartedBytes = MetadataWire.encode(MetadataWire.snapshotToTag(restarted));
            ControlConnection replacement = new ControlConnection() {
                public void send(ControlMessage message) { fail("退出连接不能发送普通事件"); }
                public CompletableFuture<ControlMessage> request(ControlMessage message) {
                    assertEquals(MessageType.METADATA_SNAPSHOT_REQUEST, message.type());
                    assertEquals(metadata.worldId(), message.json().get("worldId").getAsString());
                    exitReads.incrementAndGet();
                    return CompletableFuture.completedFuture(message.reply(MessageType.METADATA_SNAPSHOT,
                            new JsonObject(), restartedBytes));
                }
                public SocketAddress remoteAddress() { return null; }
                public UUID peerId() { return context.clientId(); }
                public void setPeerId(UUID peer) { }
                public boolean isOpen() { return true; }
                public void close() { }
            };
            if (isolate) {
                // 旧组已解散，退出保护被拒绝。不要伪造中心授权或重放最终包。
                WorkerProcess.stopForLocalExit(exit.shutdownId()).get(45, TimeUnit.SECONDS);
                assertEquals(0, exitReads.get());
            } else {
                assertThrows(IOException.class, () -> WorkerProcess.verifyExitConnection(replacement, UUID.randomUUID()));
                WorkerProcess.verifyExitConnection(replacement, context.clientId());
                assertSame(remote, WorkerProcess.connection(), "退出通路不能恢复普通写入权");
                WorkerProcess.adoptExitManifest(exit);
                WorkerProcess.stopForExit().get(45, TimeUnit.SECONDS);
                assertEquals(2, exitReads.get());
            }
            assertThrows(ExecutionException.class, () -> WorkerProcess.awaitExitBundle(UUID.randomUUID(), bundle)
                    .get(3, TimeUnit.SECONDS), "其他退出编号不能消费本次计算进程的包");
            var finalBundle = WorkerProcess.awaitExitBundle(exit.shutdownId(), bundle).get(30, TimeUnit.SECONDS);
            assertEquals(exit, finalBundle.manifest());
            assertEquals(170024L, imsng.player_to_player.group.PlayerStateNbt.decodeValidated(
                    finalBundle.playerData(context.clientId())).getLong("ProbeValue"));
        } catch (Exception failure) {
            Path log = folder.resolve("runtime/worker-console.log");
            // 开发启动器在 Windows 上使用 native.encoding；诊断读取不能以 UTF-8 解码失败
            // 覆盖真正的启动/登录错误。解码允许替代字符，原异常始终保留为 cause。
            String output = Files.exists(log) ? new String(Files.readAllBytes(log), java.nio.charset.Charset.forName(
                    System.getProperty("native.encoding", StandardCharsets.UTF_8.name()))) : "未生成子进程日志";
            throw new AssertionError("独立服务端冒烟失败：\n" + output.substring(Math.max(0, output.length() - 24000)), failure);
        } finally {
            WorkerProcess.closeSession();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (WorkerProcess.isRunning() && System.nanoTime() < deadline) Thread.sleep(20);
            if (checkShadow) WorkerProcess.clearForwarders(remote);
        }
        assertFalse(WorkerProcess.isRunning(), "子服停止后父进程必须归还IPC和当前实例");
        if (isolate) {
            try (var files = Files.newDirectoryStream(folder.resolve("runtime"), "exit-*.bin")) {
                var saved = files.iterator();
                assertTrue(saved.hasNext());
                assertEquals(context.clientId(), WorkerExitBundleStore.read(saved.next()).manifest().clientId());
            }
        }
        // 正式启动器的控制台重定向和日志上行使用不同文件。两处都要按 UTF-8 严格解码，
        // 检查实际中文，避免只对比 ASCII 标记时漏掉 Windows 本地编码的回归。
        if (!System.getProperty("p2p.worker.productionEnvironment", "").isBlank()) {
            for (Path file : List.of(folder.resolve("runtime/worker-console.log"), installation.resolve("logs/latest.log"))) {
                assertTrue(Files.readString(file, StandardCharsets.UTF_8).contains("日志上传已启动"), file.toString());
            }
        }
        // Loom 仍使用开发环境自身的编码，公共断言只读取 ASCII 诊断字段。
        String console = new String(Files.readAllBytes(folder.resolve("runtime/worker-console.log")),
                StandardCharsets.ISO_8859_1);
        assertTrue(console.contains("[P2P-DIAG] event=startup mode=worker"));
        assertTrue(console.lines().anyMatch(line -> line.contains("event=worker_init ")
                && line.matches(".* processors=[1-9][0-9]* max_heap_mib=[1-9][0-9]*.*")),
                "记录实际计算 JVM 的资源，不能拿客户端或父进程参数代替");
        if (invalidate || customRoot) {
            assertFalse(console.contains("event=worker_unparked"));
            assertEquals(2, console.lines().filter(line -> line.contains("event=startup mode=worker")).count());
        } else if (warm) {
            assertTrue(console.contains("event=worker_unparked"));
            assertTrue(console.contains("event=shadow_applied"));
            assertTrue(console.lines().anyMatch(line -> line.contains("event=shadow_activated")
                    && line.contains("sequence=32 chunks=1")));
            assertTrue(console.contains("event=tick_mode "));
            assertEquals(1, console.lines().filter(line -> line.contains("event=startup mode=worker")).count());
        }
        assertTrue(console.contains("event=worker_init runtime="));
        assertTrue(console.contains("event=metadata_acked group=" + context.groupId()));
        assertTrue(console.contains("event=chunk_summary group=" + context.groupId() + " phase=detach"));
        assertFalse(console.contains("signed-skin-fixture"), "诊断日志不应输出登录档案属性");
    }

    /**
     * 正式冒烟不复用用户存档或运行目录：只读启动 JAR、游戏/Loader 依赖与 Fabric API。
     * 根目录的诊断工具、启动脚本、账号和配置均不复制；模组始终使用本次构建产物。
     * 临时副本后续仍经过 RuntimeInstallation、环境证明与真实 WorkerProcess 启动链。
     */
    private static void prepareProductionEnvironment(Path environment) throws Exception {
        String sourceProperty = System.getProperty("p2p.worker.productionEnvironment", "");
        if (sourceProperty.isBlank()) return;
        assertTrue(System.getProperty("p2p.worker.developmentSpec", "").isBlank(),
                "正式冒烟不能借助 Loom 开发入口绕过发行启动器");
        Path source = Path.of(sourceProperty).toAbsolutePath().normalize();
        copyProductionRuntime(environment, source, Path.of(System.getProperty("p2p.worker.productionMod")));
        copyProductionFixture(environment, source);
    }

    static void copyProductionRuntime(Path environment, Path source, Path builtMod) throws Exception {
        assertTrue(Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS), "正式环境源必须是本机普通目录");
        // 正式宿主联测和 Loom 计算服冒烟可在同一个测试 JVM 中运行。直接使用实际发行启动器
        // 选择器，避免受另一套测试的 p2p.worker.developmentSpec 影响而误取 java 可执行文件。
        Path launcher = RuntimeLaunchCommand.findServerLauncher(source);
        Files.copy(launcher, environment.resolve(launcher.getFileName()));
        for (String directory : List.of("libraries", ".fabric/server", "versions")) {
            Path dependencies = source.resolve(directory);
            if (!Files.isDirectory(dependencies, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var files = Files.walk(dependencies)) {
                for (Path file : files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).toList()) {
                    Path target = environment.resolve(source.relativize(file));
                    Files.createDirectories(target.getParent());
                    Files.copy(file, target);
                }
            }
        }
        boolean copiedApi = false;
        try (var mods = Files.list(source.resolve("mods"))) {
            for (Path mod : mods.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")).toList()) {
                var meta = imsng.player_to_player.env.ClientEnvironmentCompatibility.metadataIfPresent(mod);
                if (meta == null || !meta.id().equals("fabric-api")) continue;
                Files.copy(mod, environment.resolve("mods/fabric-api.jar"));
                copiedApi = true;
            }
        }
        assertTrue(copiedApi, "正式环境源需要已安装 Fabric API");
        assertTrue(Files.isRegularFile(builtMod), "正式冒烟需要本次 remap JAR");
        Files.copy(builtMod, environment.resolve("mods/player_to_player.jar"));
    }

    private static void copyProductionFixture(Path environment, Path source) throws Exception {
        // 仅接受单独指定的测试样本，不能把原服务器直接当成可执行样本。保留真实模组文件名。
        String extras = System.getProperty("p2p.worker.fixture", "");
        if (!extras.isBlank()) {
            Path fixture = Path.of(extras).toAbsolutePath().normalize();
            assertFalse(fixture.equals(source) || fixture.startsWith(source) || source.startsWith(fixture));
            RuntimeInstallation.requireNoLinks(fixture);
            try (var paths = Files.walk(fixture)) {
                for (Path file : paths.toList()) {
                    RuntimeInstallation.requireNoLinks(file);
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                    Path target = environment.resolve(fixture.relativize(file));
                    Files.createDirectories(target.getParent());
                    Files.copy(file, target);
                }
            }
        }
    }

    /** 不借用本机真实世界：fixture包含1.20.4三维度原版生成器与字段类型。 */
    static MetadataSnapshot metadataFixture() throws Exception {
        return metadataFixture(new SyntheticModPack(0));
    }

    private static MetadataSnapshot metadataFixture(SyntheticModPack synthetic) throws Exception {
        var data = net.minecraft.nbt.TagParser.parseTag("""
                {DataVersion:3700,version:19133,Version:{Id:3700,Name:"1.20.4",Snapshot:0b,Series:"main"},
                 LevelName:"metadata-smoke",GameType:0,Difficulty:2b,hardcore:0b,allowCommands:1b,
                 initialized:1b,SpawnX:0,SpawnY:64,SpawnZ:0,SpawnAngle:0.0f,Time:40L,DayTime:6000L,
                 clearWeatherTime:0,rainTime:12000,raining:0b,thunderTime:12000,thundering:0b,
                 DataPacks:{Enabled:["vanilla","fabric","fabric-convention-tags-v1","fabric-gametest-api-v1"],Disabled:["bundle","trade_rebalance","update_1_21"]},
                 DragonFight:{DragonKilled:0b,PreviouslyKilled:0b,NeedsStateScanning:1b},
                 GameRules:{doDaylightCycle:"true",doWeatherCycle:"true"},
                 WorldGenSettings:{seed:42L,generate_features:1b,bonus_chest:0b,dimensions:{
                  "minecraft:overworld":{type:"minecraft:overworld",generator:{type:"minecraft:noise",settings:"minecraft:overworld",biome_source:{type:"minecraft:multi_noise",preset:"minecraft:overworld"}}},
                  "minecraft:the_nether":{type:"minecraft:the_nether",generator:{type:"minecraft:noise",settings:"minecraft:nether",biome_source:{type:"minecraft:multi_noise",preset:"minecraft:nether"}}},
                  "minecraft:the_end":{type:"minecraft:the_end",generator:{type:"minecraft:noise",settings:"minecraft:end",biome_source:{type:"minecraft:the_end"}}}
                 }}}
                """);
        if (!System.getProperty("p2p.worker.productionEnvironment", "").isBlank()) {
            // fabric-gametest-api 的开发数据包不在发行版 Fabric API 中，不能让测试世界依赖它。
            data.getCompound("DataPacks").getList("Enabled", 8)
                    .removeIf(pack -> pack.getAsString().equals("fabric-gametest-api-v1"));
            // 测试世界无真实中心服替它记录首次加载的内置数据包。依据样本 JAR 的 data 目录
            // 准备权威清单，不放宽任何生产环境的 DataPacks 差异检查。
            String fixture = System.getProperty("p2p.worker.fixture", "");
            if (!fixture.isBlank() && Files.isDirectory(Path.of(fixture, "mods"))) {
                var enabled = data.getCompound("DataPacks").getList("Enabled", 8);
                for (String id : FixturePacks.read(Path.of(fixture, "mods"))) {
                    var key = net.minecraft.nbt.StringTag.valueOf(id);
                    if (!enabled.contains(key)) enabled.add(key);
                }
                // Fabric 将模组的内置包按 ID 插在 vanilla 和 fabric 之后。顺序影响资源覆盖，
                // 必须模拟真实中心生成的顺序，不能为了通过测试将生产校验改成无序比较。
                enabled.subList(2, enabled.size()).sort(java.util.Comparator.comparing(net.minecraft.nbt.Tag::getAsString));
            }
        }
        synthetic.addBuiltinPacks(data.getCompound("DataPacks").getList("Enabled", 8));
        new MetadataLineage(UUID.randomUUID(), UUID.randomUUID()).putInto(data);
        var root = new net.minecraft.nbt.CompoundTag(); root.put("Data", data);
        return new MetadataSnapshot(imsng.player_to_player.world.WorldIdentity.ofLevelData(root).orElseThrow(), 4, 2, data);
    }

    private static void loginHello(Socket socket, int port, String name, UUID claimedId) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(bytes);
        writeVarInt(out, 0); writeVarInt(out, 765); writeString(out, "127.0.0.1"); out.writeShort(port); writeVarInt(out, 2);
        writeFrame(socket, bytes.toByteArray());
        bytes.reset(); writeVarInt(out, 0); writeString(out, name);
        out.writeLong(claimedId.getMostSignificantBits()); out.writeLong(claimedId.getLeastSignificantBits());
        writeFrame(socket, bytes.toByteArray());
    }
    private static com.mojang.authlib.GameProfile readLoginProfile(Socket socket) throws IOException {
        boolean compression = false;
        for (int packets = 0; packets < 16; packets++) {
            byte[] frame = readFrame(socket);
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(frame));
            if (compression) {
                int expanded = readVarInt(input);
                input = expanded == 0 ? input : new DataInputStream(new java.util.zip.InflaterInputStream(input));
            }
            int id = readVarInt(input);
            if (id == 2) {
                UUID playerId = new UUID(input.readLong(), input.readLong());
                var profile = new com.mojang.authlib.GameProfile(playerId, readString(input));
                int propertyCount = readVarInt(input);
                if (propertyCount < 0 || propertyCount > 16) throw new IOException("非法测试profile属性数量");
                for (int i = 0; i < propertyCount; i++) {
                    String name = readString(input), value = readString(input);
                    String signature = input.readBoolean() ? readString(input) : null;
                    profile.getProperties().put(name, new com.mojang.authlib.properties.Property(name, value, signature));
                }
                return profile;
            }
            if (id == 3) { readVarInt(input); compression = true; continue; }
            if (id == 4) {
                int query = readVarInt(input);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream reply = new DataOutputStream(bytes);
                if (compression) writeVarInt(reply, 0);
                writeVarInt(reply, 2); writeVarInt(reply, query); reply.writeBoolean(false); writeFrame(socket, bytes.toByteArray());
                continue;
            }
            throw new IOException("授权登录未收到预期profile，packetId=" + id);
        }
        throw new IOException("授权登录包数超限");
    }
    private static byte[] readFrame(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream()); int size = readVarInt(in);
        if (size <= 0 || size > 1024 * 1024) throw new IOException("非法测试登录帧长度");
        byte[] bytes = in.readNBytes(size); if (bytes.length != size) throw new EOFException(); return bytes;
    }
    private static void writeFrame(Socket socket, byte[] bytes) throws IOException {
        DataOutputStream out = new DataOutputStream(socket.getOutputStream()); writeVarInt(out, bytes.length); out.write(bytes); out.flush();
    }
    private static int readVarInt(DataInputStream input) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) { int part = input.readUnsignedByte(); value |= (part & 127) << shift; if ((part & 128) == 0) return value; }
        throw new IOException("非法VarInt");
    }
    private static void writeVarInt(DataOutputStream output, int value) throws IOException {
        do { int part = value & 127; value >>>= 7; output.writeByte(value == 0 ? part : part | 128); } while (value != 0);
    }
    private static void writeString(DataOutputStream output, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8); writeVarInt(output, bytes.length); output.write(bytes);
    }

    private static String readString(DataInputStream input) throws IOException {
        int size = readVarInt(input);
        if (size < 0 || size > 32768) throw new IOException("非法测试登录字符串长度");
        byte[] bytes = input.readNBytes(size);
        if (bytes.length != size) throw new EOFException();
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private void createServerOnlyFixture(Path jarFile) throws Exception {
        Path source = temporary.resolve("fixture-source/WorkerProbe.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package p2pfixture;
                public final class WorkerProbe implements net.fabricmc.api.ModInitializer {
                    public void onInitialize() {
                        try {
                            var loader = net.fabricmc.loader.api.FabricLoader.getInstance();
                            var root = loader.getGameDir();
                            var config = java.nio.file.Files.readString(root.resolve("config/worker-fixture.txt"));
                            java.nio.file.Files.writeString(root.resolve("worker-fixture-result.txt"),
                                loader.getEnvironmentType().name() + "|" + config);
                        } catch (Exception error) { throw new IllegalStateException(error); }
                    }
                }
                """, StandardCharsets.UTF_8);
        Path classes = temporary.resolve("fixture-classes");
        Files.createDirectories(classes);
        Path loader = Path.of(ModInitializer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17", "-classpath", loader.toString(), "-d", classes.toString(), source.toString());
        assertEquals(0, result, "server-only冒烟模组必须编译成功");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(jarFile))) {
            jar.putNextEntry(new JarEntry("fabric.mod.json"));
            jar.write("""
                    {"schemaVersion":1,"id":"p2p_worker_fixture","version":"1.0.0","environment":"server",
                    "entrypoints":{"main":["p2pfixture.WorkerProbe"]},"depends":{"fabricloader":">=0.15.0"}}
                    """.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
            jar.putNextEntry(new JarEntry("p2pfixture/WorkerProbe.class"));
            jar.write(Files.readAllBytes(classes.resolve("p2pfixture/WorkerProbe.class")));
            jar.closeEntry();
        }
    }
}
