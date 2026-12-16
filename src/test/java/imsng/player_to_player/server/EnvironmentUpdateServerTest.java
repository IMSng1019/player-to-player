package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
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

    @BeforeEach void connect() throws Exception {
        config.nonEnvironmentPaths.add("./config/local/");
        Files.createDirectories(root.resolve("config/local"));
        snapshots = new EnvironmentSnapshotManager(root, root.resolve("player-to-player/repo"),
                config.nonEnvironmentPaths, 10);
        snapshots.start();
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
        routes.get(msg.type()).handle(this, msg);
        try {
            ControlMessage result = Objects.requireNonNull(replies.poll(15, TimeUnit.SECONDS));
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
