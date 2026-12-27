package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.env.EnvironmentUploadBatch;
import imsng.player_to_player.env.EnvironmentUploads;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** 内存连接经过真实 HELLO、组表和上传处理器，避免只测静态路径判断。 */
class EnvironmentUpdateServerTest implements ControlConnection {
    @TempDir Path root;
    private UUID id;
    private final EnumMap<MessageType, MessageHandler> routes = new EnumMap<>(MessageType.class);
    private final GroupTable groups = new GroupTable();
    private final GlobalConfig config = new GlobalConfig();
    private final BlockingQueue<ControlMessage> replies = new LinkedBlockingQueue<>();
    private EnvironmentUpdateServer updates;
    private EnvironmentSnapshotManager snapshots;
    private final List<String> sent = new ArrayList<>();
    private boolean dropFirstAck;
    private boolean dropPolicyAck;
    private boolean omitExclusions;
    private boolean simulateBusyFile;

    @Test void largeExplicitWorldDataUsesBoundedFramesAndSurvivesARepeatedFragment() throws Exception {
        updates.close();
        String path = "world/data/big.dat";
        config.environmentUploadPaths = List.of(path, "config");
        config.environmentUploadMaxBytes = 12 * 1024 * 1024;
        updates = EnvironmentUpdateServer.register(routes::put, snapshots, root, groups, config, "world");
        var runtime = Files.createDirectories(root.resolve("player-to-player/big-worker"));
        var save = Files.createDirectories(root.resolve("player-to-player/big-save"));
        Path local = Files.createDirectories(save.resolve("data")).resolve("big.dat");
        byte[] data = new byte[EnvironmentUploadBatch.MAX_BYTES + 8193];
        new Random(4729).nextBytes(data);
        Files.write(local, data);
        var warnings = new ArrayList<String>();
        var uploads = new EnvironmentUploads(new EnvironmentManifest(Map.of()), "world", warnings::add);
        dropFirstAck = true;
        UUID worker = UUID.randomUUID();
        uploads.flushDocuments(this, worker, runtime, save, () -> true, () -> true);
        assertEquals(List.of(), warnings);
        assertArrayEquals(data, Files.readAllBytes(root.resolve(path)));
        assertTrue(sent.size() >= 3, "超出一帧，应至少发送两帧并重放丢失回执的片段");
        sent.clear();
        uploads.flushDocuments(this, worker, runtime, save, () -> true, () -> true);
        assertTrue(sent.isEmpty(), "收到完整确认后不能回传第二遍");
        Files.writeString(root.resolve(path), "operator-version");
        data[0]++;
        Files.write(local, data);
        assertThrows(java.io.IOException.class,
                () -> uploads.flushDocuments(this, worker, runtime, save, () -> true, () -> true));
        assertEquals("operator-version", Files.readString(root.resolve(path)));
        assertArrayEquals(data, Files.readAllBytes(runtime.resolveSibling("environment-conflicts/files/" + path)));
    }

    @Test void fileFragmentsAreScopedToOneWriterTermAndVerifiedBeforePublish() throws Exception {
        updates.close();
        String path = "world/data/progress.dat";
        config.environmentUploadPaths = List.of(path, "config");
        config.environmentUploadMaxBytes = 12 << 20;
        updates = EnvironmentUpdateServer.register(routes::put, snapshots, root, groups, config, "world");
        String digest = Sha256.hex("not-the-full-payload");
        assertEquals("forbidden", part("config/unrelated.json", 0, digest));
        assertEquals("partial", part(path, 0, digest));
        assertFalse(Files.exists(root.resolve(path)));
        groups.removeClient(id);
        groups.createGroup(id);
        assertEquals("failed", part(path, 1, digest));
        for (int i = 0; i < 8; i++) assertEquals("partial", part(path, i, digest));
        assertEquals("forbidden", part(path, 8, digest));
        assertFalse(Files.exists(root.resolve(path)), "截断、换代和错误摘要均不可见");
    }

    private String part(String path, int index, String digest) throws Exception {
        var json = new JsonObject();
        json.addProperty("action", "document_part");
        json.addProperty("path", path);
        json.addProperty("baseSha256", "");
        json.addProperty("documentHash", digest);
        json.addProperty("offset", index * EnvironmentUploadBatch.PART_BYTES);
        json.addProperty("totalLength", EnvironmentUploadBatch.MAX_BYTES + 1);
        var bytes = new byte[index == 8 ? 1 : EnvironmentUploadBatch.PART_BYTES];
        return request(ControlMessage.of(MessageType.ENV_UPLOAD, json, bytes)).get()
                .json().get("status").getAsString();
    }

    @Test void transferRefusesOversizeOrUnconfirmedDataAndDoesNotModifyConfig() throws Exception {
        updates.close();
        config.environmentUploadPaths = List.of("world/data", "config");
        config.environmentUploadMaxBytes = 4;
        updates = EnvironmentUpdateServer.register(routes::put, snapshots, root, groups, config, "world");
        var game = Files.createDirectories(root.resolve("player-to-player/check-worker"));
        var save = Files.createDirectories(root.resolve("player-to-player/check-save"));
        Files.writeString(Files.createDirectories(game.resolve("config")).resolve("local.txt"), "cfg");
        var local = Files.writeString(Files.createDirectories(save.resolve("data")).resolve("tiny.dat"), "larger");
        var warnings = new ArrayList<String>();
        var uploads = new EnvironmentUploads(new EnvironmentManifest(Map.of()), "world", warnings::add);
        UUID worker = UUID.randomUUID();
        assertThrows(java.io.IOException.class,
                () -> uploads.flushDocuments(this, worker, game, save, () -> true, () -> true));
        assertFalse(Files.exists(root.resolve("world/data/tiny.dat")));
        assertFalse(Files.exists(root.resolve("config/local.txt")));
        Files.writeString(local, "good");
        uploads.flushDocuments(this, worker, game, save, () -> true, () -> true);
        assertEquals("good", Files.readString(root.resolve("world/data/tiny.dat")));
        assertFalse(Files.exists(root.resolve("config/local.txt")));
    }

    @Test void originalServerDoesNotAcceptUnnegotiatedDocumentMessages() throws Exception {
        assertFalse(new GlobalConfig().sharedWorldDocuments);
        var header = new JsonObject();
        header.addProperty("action", "shared_documents");
        header.addProperty("path", "config/example.json");
        header.addProperty("baseSha256", "");
        var response = request(ControlMessage.of(MessageType.ENV_UPLOAD, header, new byte[]{1})).get();
        assertEquals("forbidden", response.json().get("status").getAsString());
        assertFalse(Files.exists(root.resolve("config/example.json")));
    }

    @Test void continuouslyChangingCompletedSavedDataMakesProgressButPartialWritesDoNot() throws Exception {
        updates.close();
        String path = "world/data/machine.dat";
        config.environmentUploadPaths.add(path);
        updates = EnvironmentUpdateServer.register(routes::put, snapshots, root, groups, config, "world");
        var runtime = Files.createDirectories(root.resolve("player-to-player/worker"));
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var file = Files.createDirectories(save.resolve("data")).resolve("machine.dat");
        var uploads = new EnvironmentUploads(new EnvironmentManifest(Map.of()), "world", Assertions::fail);
        var generation = UUID.randomUUID();
        for (int i = 1; i <= 8; i++) {
            var tag = new net.minecraft.nbt.CompoundTag();
            tag.putInt("v", i);
            net.minecraft.nbt.NbtIo.writeCompressed(tag, file);
            uploads.poll(this, generation, runtime, save, () -> true, () -> true);
        }
        assertTrue(Files.exists(root.resolve(path)));
        var before = Files.readAllBytes(root.resolve(path));
        assertTrue(net.minecraft.nbt.NbtIo.readCompressed(root.resolve(path),
                net.minecraft.nbt.NbtAccounter.create(1024)).getInt("v") >= 6);
        for (int i = 1; i <= 8; i++) {
            Files.write(file, Arrays.copyOf(before, before.length - i));
            uploads.poll(this, generation, runtime, save, () -> true, () -> true);
        }
        // 文件系统上的半份 gzip 如果长期不再变化，两次相同轮询也不能覆盖此前的有效文档。
        uploads.poll(this, generation, runtime, save, () -> true, () -> true);
        uploads.poll(this, generation, runtime, save, () -> true, () -> true);
        assertArrayEquals(before, Files.readAllBytes(root.resolve(path)));
        assertThrows(java.io.IOException.class,
                () -> uploads.flushDocuments(this, generation, runtime, save, () -> true, () -> true));
        assertArrayEquals(before, Files.readAllBytes(root.resolve(path)));
    }

    @BeforeEach void connect() throws Exception {
        config.nonEnvironmentPaths.add("./config/local/");
        Files.createDirectories(root.resolve("config/local"));
        snapshots = new EnvironmentSnapshotManager(root, root.resolve("player-to-player/repo"),
                config.nonEnvironmentPaths, 10);
        snapshots.start();
        // 先等初始快照真正完成，和正式登录时一样，避免极短测试结束后仍有构建在写临时目录。
        snapshots.publishedAfterUpdates().get(15, TimeUnit.SECONDS);
        var hello = new JsonObject();
        hello.addProperty("version", Protocol.VERSION);
        hello.addProperty("clientId", UUID.randomUUID().toString());
        new HelloHandler(config, new ComputeTable(), snapshots, "world", new PlayerTable(), null)
                .handle(this, ControlMessage.of(MessageType.HELLO, hello));
        groups.createGroup(id);
        updates = EnvironmentUpdateServer.register(routes::put, snapshots, root, groups, config, "world");
    }

    @AfterEach void disconnect() {
        if (updates != null) updates.close();
        if (snapshots != null) snapshots.stop();
        if (id != null) HelloHandler.unregister(id, this);
    }

    @Test void excludedTreeCannotBeCreatedModifiedOrDeleted() throws Exception {
        var file = Files.writeString(root.resolve("config/local/test.json"), "1");
        assertEquals("forbidden", upload("config/local/created.json", "", "2", null));
        assertEquals("forbidden", upload("config/local/test.json", Sha256.hex("1"), "2", null));
        assertEquals("forbidden", upload("config/local/test.json", Sha256.hex("1"), null, null));
        assertEquals("1", Files.readString(file));
        assertFalse(Files.exists(root.resolve("config/local/created.json")));
        assertEquals("applied", upload("config/locality/test.json", "", "3", null));
    }

    @Test void rootConfigUploadGrantDoesNotExtendToOtherRolesOrPrivateFiles() throws Exception {
        updates.close();
        snapshots.stop();
        var rules = imsng.player_to_player.env.pack.PackRules.parse("""
                {"pathRoles":{"config/operator":["server"],"config/ui":["client"],"config/worldlogic":["server_client"]}}
                """);
        snapshots = new EnvironmentSnapshotManager(root, root.resolve("player-to-player/repo"),
                config.nonEnvironmentPaths, 10,
                new imsng.player_to_player.env.EnvironmentPublisher(rules, Set.of(), "0.19.3", null));
        snapshots.start();
        snapshots.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
        updates = EnvironmentUpdateServer.register(routes::put, snapshots, root, groups, config, "world");
        assertEquals("forbidden", upload("config/operator/private.json", "", "x", null));
        assertEquals("forbidden", upload("config/ui/new.json", "", "x", null));
        assertEquals("applied", upload("config/worldlogic/value.json", "", "ok", null));
    }

    @Test void onlyTheRetiringConnectionCanFinishAnActualHandoffOnce() throws Exception {
        UUID target = UUID.randomUUID(), merge = UUID.randomUUID();
        groups.createGroup(target);
        var merged = groups.mergeGroups(id, target, target);
        assertEquals("not_primary", upload("config/end", "", "1", merge));
        groups.environmentTails.open(this, merged, merge);
        assertEquals("not_primary", upload("config/end", "", "1", null));
        assertEquals("not_primary", upload("config/end", "", "1", UUID.randomUUID()));
        assertEquals("applied", upload("config/end", "", "1", merge));
        assertEquals("not_primary", upload("config/end", Sha256.hex("1"), "2", merge));
        assertEquals("1", Files.readString(root.resolve("config/end")));
        groups.splitGroup(target, Set.of(id), id);
        assertEquals("not_primary", upload("config/wrong", "", "2", merge));
        assertEquals("applied", upload("config/new", "", "3", null));
    }

    @Test void reinstallDuringSameLoginNeverRollsBackPreviouslyAcknowledgedData() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = root.resolve("player-to-player/save");
        Files.createDirectories(save);
        var configDir = Files.createDirectories(runtime.resolve("config"));
        Files.writeString(root.resolve("config/game"), "1");
        var installed = new imsng.player_to_player.env.EnvironmentManifest(Map.of(
                "config/game", new imsng.player_to_player.env.EnvironmentManifest.Entry(Sha256.hex("1"), 1)));
        var uploads = new imsng.player_to_player.env.EnvironmentUploads(installed, "world", fail -> fail(fail));
        Files.writeString(configDir.resolve("game"), "2");
        Files.writeString(configDir.resolve("extra"), "3");
        UUID first = UUID.randomUUID();
        uploads.flush(this, first, runtime, save, null, () -> true);
        assertEquals("2", Files.readString(root.resolve("config/game")));
        assertEquals("3", Files.readString(root.resolve("config/extra")));
        // 模拟同一次登录经历合并与分离，安装目录复用了同一路径，进程身份已经变化。
        Files.writeString(configDir.resolve("game"), "1");
        Files.delete(configDir.resolve("extra"));
        UUID second = UUID.randomUUID();
        uploads.flush(this, second, runtime, save, null, () -> true);
        assertEquals("2", Files.readString(root.resolve("config/game")));
        assertEquals("3", Files.readString(root.resolve("config/extra")));
        Files.writeString(configDir.resolve("fresh"), "4");
        uploads.flush(this, second, runtime, save, null, () -> true);
        assertEquals("4", Files.readString(root.resolve("config/fresh")));
    }

    @Test void transientRemovalNeverDeletesRemoteAndFinalSaveDoesNotNeedTwoPolls() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var local = Files.createDirectories(runtime.resolve("config")).resolve("game");
        var server = Files.writeString(root.resolve("config/game"), "1");
        var original = new imsng.player_to_player.env.EnvironmentManifest(Map.of(
                "config/game", new imsng.player_to_player.env.EnvironmentManifest.Entry(Sha256.hex("1"), 1)));
        var uploads = new imsng.player_to_player.env.EnvironmentUploads(original, "world", Assertions::fail);
        UUID generation = UUID.randomUUID();
        uploads.poll(this, generation, runtime, save, () -> true, () -> true);
        assertTrue(Files.exists(server));
        Files.writeString(local, "2");
        uploads.poll(this, generation, runtime, save, () -> true, () -> true);
        assertEquals("1", Files.readString(server));
        uploads.poll(this, generation, runtime, save, () -> true, () -> true);
        assertEquals("2", Files.readString(server));
        Files.delete(local);
        uploads.flush(this, generation, runtime, save, null, () -> true);
        assertFalse(Files.exists(server));
    }

    private Runnable beforeAck;

    @Test void successfulWriteJustBeforeRetirementIsTheBaseForTheLastSave() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var file = Files.createDirectories(runtime.resolve("config")).resolve("tail.json");
        var uploads = new imsng.player_to_player.env.EnvironmentUploads(
                new imsng.player_to_player.env.EnvironmentManifest(Map.of()), "world", Assertions::fail);
        UUID generation = UUID.randomUUID(), target = UUID.randomUUID(), merge = UUID.randomUUID();
        Files.writeString(file, "2");
        groups.createGroup(target);
        beforeAck = () -> groups.environmentTails.open(this, groups.mergeGroups(id, target, target), merge);
        uploads.flush(this, generation, runtime, save, null, () -> true, () -> id.equals(groups.groupOf(id)));
        assertEquals("2", Files.readString(root.resolve("config/tail.json")));
        Files.writeString(file, "3");
        uploads.flush(this, generation, runtime, save, merge, () -> true);
        assertEquals("3", Files.readString(root.resolve("config/tail.json")));
        assertEquals("not_primary", upload("config/later.json", "", "4", merge));
    }

    @Test void manySmallFilesCanSurviveRepeatedReinstallAndStaleBaseConflicts() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var local = Files.createDirectories(runtime.resolve("config"));
        var installed = new imsng.player_to_player.env.EnvironmentManifest(Map.of());
        var warnings = new ArrayList<String>();
        var uploads = new imsng.player_to_player.env.EnvironmentUploads(installed, "world", warnings::add);
        for (int i = 0; i < 300; i++) Files.writeString(local.resolve(i + ".json"), "v1");
        uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true);
        for (int i = 0; i < 300; i++) {
            assertEquals("v1", Files.readString(root.resolve("config/" + i + ".json")));
            Files.delete(local.resolve(i + ".json"));
        }
        for (int i = 0; i < 50; i++)
            uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true);
        Files.writeString(local.resolve("0.json"), "v2");
        uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true);
        assertEquals(1, warnings.size());
        for (int i = 0; i < 300; i++) assertEquals("v1", Files.readString(root.resolve("config/" + i + ".json")));
    }

    @Test void excludedAndExecutablePathsNeverLeaveTheWorkerEvenInsideAnAllowedTree() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var dir = Files.createDirectories(runtime.resolve("config/Local"));
        Files.writeString(dir.resolve("private.json"), "dummy");
        Files.writeString(dir.resolveSibling("logic.js"), "dummy");
        Files.writeString(dir.resolveSibling("live.sqlite-wal"), "dummy");
        Files.writeString(dir.resolveSibling("other.json"), "ok");
        // 即使旧清单带有后续已排除的条目，也绝不发送对应删除请求。
        var old = new EnvironmentManifest(Map.of("config/local/gone.json",
                new EnvironmentManifest.Entry(Sha256.hex("old"), 3)));
        var uploads = new EnvironmentUploads(old, "world", Assertions::fail);
        uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true);
        assertEquals(List.of("config/other.json"), sent);
        assertEquals("ok", Files.readString(root.resolve("config/other.json")));
    }

    @Test void missingExclusionPolicyBlocksUploadBeforeAnyBytesLeaveTheWorker() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        Files.writeString(Files.createDirectories(runtime.resolve("config")).resolve("file.json"), "test");
        omitExclusions = true;
        var uploads = new EnvironmentUploads(new EnvironmentManifest(Map.of()), "world", Assertions::fail);
        assertThrows(java.io.IOException.class,
                () -> uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true));
        assertTrue(sent.isEmpty());
    }

    @Test void retirementRetriesLostAcknowledgementWithoutRewritingTheFile() throws Exception {
        UUID target = UUID.randomUUID(), merge = UUID.randomUUID();
        groups.createGroup(target);
        groups.environmentTails.open(this, groups.mergeGroups(id, target, target), merge);
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        Files.writeString(Files.createDirectories(runtime.resolve("config")).resolve("last.json"), "save");
        dropFirstAck = true;
        var uploads = new EnvironmentUploads(new EnvironmentManifest(Map.of()), "world", Assertions::fail);
        uploads.flush(this, UUID.randomUUID(), runtime, save, merge, () -> true);
        assertEquals(List.of("config/last.json", "config/last.json"), sent);
        assertEquals("save", Files.readString(root.resolve("config/last.json")));
        assertEquals("not_primary", upload("config/extra.json", "", "late", merge));
    }

    @Test void replayedRetirementCannotRollBackNewOwnerOrOpenAnotherWrite() throws Exception {
        UUID target = UUID.randomUUID(), merge = UUID.randomUUID();
        groups.createGroup(target);
        groups.environmentTails.open(this, groups.mergeGroups(id, target, target), merge);
        assertEquals("applied", upload("config/last.json", "", "1", merge));
        // 模拟服务端已确认，但回执丢失，接管方随后已经删除该文件。
        Files.delete(root.resolve("config/last.json"));
        assertEquals("unchanged", upload("config/last.json", "", "1", merge));
        assertFalse(Files.exists(root.resolve("config/last.json")));
        assertEquals("not_primary", upload("config/last.json", "", "2", merge));
    }

    @Test void failedReceiptDoesNotConsumeThePathAndSplitRevokesTheWholeTail() {
        UUID target = UUID.randomUUID(), merge = UUID.randomUUID();
        groups.createGroup(target);
        var tails = groups.environmentTails;
        tails.open(this, groups.mergeGroups(id, target, target), merge);
        String ticket = merge.toString();
        assertEquals("failed", tails.apply(this, ticket, "config/test", "a", () -> "failed"));
        assertEquals("applied", tails.apply(this, ticket, "config/test", "a", () -> "applied"));
        assertEquals("unchanged", tails.apply(this, ticket, "config/test", "a", () -> fail("不应重复执行写入")));
        // 用短路径验证收尾容量，不让磁盘吞吐决定测试结果。
        for (int i = 0; i < 5000; i++)
            assertEquals("applied", tails.apply(this, ticket, "config/" + i, "x", () -> "applied"));
        assertNotNull(groups.splitGroup(target, Set.of(id), id));
        assertTrue(groups.addSecondary(target, id));
        assertFalse(tails.permit(this, ticket));
    }

    @Test void temporaryPolicyTimeoutDuringShutdownRetriesBeforeSending() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        Files.writeString(Files.createDirectories(runtime.resolve("config")).resolve("last"), "ok");
        dropPolicyAck = true;
        var uploads = new EnvironmentUploads(new EnvironmentManifest(Map.of()), "world", Assertions::fail);
        uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true);
        assertEquals(List.of("config/last"), sent);
    }

    @Test void promotedWorkerUsesItsOwnFreshBaselineWithoutEchoingEarlierChanges() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var active = new java.util.concurrent.atomic.AtomicReference<>(new EnvironmentManifest(Map.of()));
        var uploads = new EnvironmentUploads(active::get, "world", Assertions::fail);
        var file = Files.writeString(Files.createDirectories(runtime.resolve("config")).resolve("last"), "1");
        uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true);
        assertEquals(List.of("config/last"), sent);
        sent.clear();
        Files.writeString(file, "2");
        Files.writeString(root.resolve("config/last"), "2");
        active.set(new EnvironmentManifest(Map.of("config/last", new EnvironmentManifest.Entry(Sha256.hex("2"), 1))));
        var promotion = UUID.randomUUID();
        uploads.flush(this, promotion, runtime, save, null, () -> true);
        assertTrue(sent.isEmpty());
        Files.writeString(file, "3");
        uploads.flush(this, promotion, runtime, save, null, () -> true);
        assertEquals("3", Files.readString(root.resolve("config/last")));
    }

    @Test void oneTemporarilyLockedFileCannotBlockAllLaterBatches() throws Exception {
        var runtime = root.resolve("player-to-player/worker");
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var dir = Files.createDirectories(runtime.resolve("config"));
        Files.writeString(dir.resolve("000"), "busy");
        for (int i = 1; i <= EnvironmentUploadBatch.MAX_FILES; i++)
            Files.writeString(dir.resolve("item" + i), "other");
        var warnings = new ArrayList<String>();
        var uploads = new EnvironmentUploads(new EnvironmentManifest(Map.of()), "world", warnings::add);
        UUID worker = UUID.randomUUID();
        simulateBusyFile = true;
        uploads.flush(this, worker, runtime, save, null, () -> true);
        assertEquals(1, warnings.size());
        assertFalse(Files.exists(root.resolve("config/000")));
        for (int i = 1; i <= EnvironmentUploadBatch.MAX_FILES; i++)
            assertEquals("other", Files.readString(root.resolve("config/item" + i)));
        simulateBusyFile = false;
        sent.clear();
        uploads.flush(this, worker, runtime, save, null, () -> true);
        assertEquals(List.of("config/000"), sent);
        assertEquals("busy", Files.readString(root.resolve("config/000")));
    }

    @Test void aMissingSaveRootDoesNotBlockOtherTreesOrTriggerMassDeletion() throws Exception {
        updates.close();
        config.environmentUploadPaths.add("world/serverconfig");
        updates = EnvironmentUpdateServer.register(routes::put, snapshots, root, groups, config, "world");
        var runtime = root.resolve("player-to-player/worker");
        var remote = Files.writeString(Files.createDirectories(root.resolve("world/serverconfig")).resolve("live"), "1");
        Files.writeString(Files.createDirectories(runtime.resolve("config")).resolve("other"), "ok");
        var original = new EnvironmentManifest(Map.of("world/serverconfig/live",
                new EnvironmentManifest.Entry(Sha256.hex("1"), 1)));
        var notices = new ArrayList<String>();
        var uploads = new EnvironmentUploads(original, "world", notices::add);
        var worker = UUID.randomUUID();
        uploads.flush(this, worker, runtime, null, null, () -> true);
        uploads.flush(this, worker, runtime, null, null, () -> true);
        assertEquals(List.of("config/other"), sent);
        assertEquals("1", Files.readString(remote));
        assertEquals(1, notices.size());
    }

    @Test void aRejectedLocalDeletionLeavesRecoverableConflictEvidence() throws Exception {
        var runtime = Files.createDirectories(root.resolve("player-to-player/worker"));
        var save = Files.createDirectories(root.resolve("player-to-player/save"));
        var remote = Files.writeString(root.resolve("config/current.json"), "new");
        var old = new EnvironmentManifest(Map.of("config/current.json",
                new EnvironmentManifest.Entry(Sha256.hex("old"), 3)));
        var warnings = new ArrayList<String>();
        var uploads = new EnvironmentUploads(old, "world", warnings::add);
        uploads.flush(this, UUID.randomUUID(), runtime, save, null, () -> true);
        assertEquals("new", Files.readString(remote));
        assertEquals(1, warnings.size());
        assertTrue(Files.exists(runtime.resolveSibling("environment-conflicts/deletions/config/current.json")));
    }

    private String upload(String name, String base, String value, UUID merge) throws Exception {
        var json = new JsonObject();
        json.addProperty("path", name);
        json.addProperty("baseSha256", base);
        json.addProperty("delete", value == null);
        if (merge != null) json.addProperty("mergeId", merge.toString());
        return request(ControlMessage.of(MessageType.ENV_UPLOAD, json, value == null ? null
                : value.getBytes(java.nio.charset.StandardCharsets.UTF_8))).get().json().get("status").getAsString();
    }

    public void send(ControlMessage msg) {
        if (msg.type() == MessageType.ENV_UPLOAD_RESULT) replies.add(msg);
    }

    public CompletableFuture<ControlMessage> request(ControlMessage msg) {
        boolean files = msg.json().has("path") || msg.json().has("files");
        if (files) {
            var batch = EnvironmentUploadBatch.decode(msg, EnvironmentUploadBatch.MAX_BYTES);
            batch.forEach(change -> sent.add(change.path()));
            if (simulateBusyFile && batch.get(0).path().equals("config/000")) {
                // 模拟中心第一项一直被占用。其余项使用真实请求处理器逐个写入。
                var reply = new JsonObject();
                if (batch.size() == 1) reply.addProperty("status", "failed");
                else {
                    reply.addProperty("status", "batch");
                    var results = new com.google.gson.JsonArray();
                    results.add("failed");
                    for (var file : batch.subList(1, batch.size()))
                        results.add(assertDoesNotThrow(() -> upload(file.path(), file.base(), "other", null)));
                    reply.add("results", results);
                }
                return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ENV_UPLOAD_RESULT, reply));
            }
        }
        routes.get(msg.type()).handle(this, msg);
        try {
            ControlMessage result = Objects.requireNonNull(replies.poll(15, TimeUnit.SECONDS));
            if (omitExclusions) result.json().remove("excludedPaths");
            if (dropPolicyAck && "policy".equals(result.json().get("status").getAsString())) {
                dropPolicyAck = false;
                return CompletableFuture.failedFuture(new TimeoutException("模拟策略回执丢失"));
            }
            if (files && dropFirstAck) {
                dropFirstAck = false;
                return CompletableFuture.failedFuture(new java.io.IOException("模拟回执丢失"));
            }
            if (beforeAck != null && msg.json().has("path")) {
                beforeAck.run();
                beforeAck = null;
            }
            return CompletableFuture.completedFuture(result);
        }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }

    public SocketAddress remoteAddress() { return null; }
    public UUID peerId() { return id; }
    public void setPeerId(UUID id) { this.id = id; }
    public boolean isOpen() { return true; }
    public void close() { }
}
