package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static imsng.player_to_player.env.ModPrefixResolver.Target.PRIMARY_CLIENT;
import static imsng.player_to_player.env.ModPrefixResolver.Target.SECONDARY_CLIENT;
import static org.junit.jupiter.api.Assertions.*;

/** 双角色同步使用真实文件读写；内存连接只代替网络传输并记录实际下载请求。 */
class EnvSyncPairTest {

    @TempDir
    Path tempDir;

    @Test void pinAppliesBeforeFirstDownloadAndToPendingAndTakeoverSessions() throws Exception {
        var trusted = EnvironmentIdentity.open(tempDir.resolve("host-a.key"));
        var other = EnvironmentIdentity.open(tempDir.resolve("host-b.key"));
        var connection = new PairConnection(Map.of("config/flag", "good", "world/data/mod.dat", "first"), Map.of());
        connection.savedData = true;
        connection.issuer = trusted;
        connection.renderIssuer = other;
        var cfg = new GlobalConfig();
        var paths = new imsng.player_to_player.config.P2PPaths(tempDir.resolve("original"));
        var info = new EnvironmentPreflightInfo(1,0,"test","world","a".repeat(64),"b".repeat(64),Map.of());
        var world = tempDir.resolve("worldFolder");
        var sync = EnvSyncClient.forLogin(connection,cfg,info,paths,"test-address");
        assertThrows(java.util.concurrent.ExecutionException.class,() ->
                sync.syncWorld(world,info.snapshotId(),false,()->true).get(5,TimeUnit.SECONDS));
        assertTrue(connection.fileRequests.isEmpty());
        assertFalse(Files.exists(paths.publisherBinding("test-address")));
        connection.renderIssuer = trusted;
        sync.syncWorld(world,info.snapshotId(),false,()->true).get(5,TimeUnit.SECONDS);
        assertEquals(trusted.fingerprint(),Files.readString(paths.publisherBinding("test-address")));
        connection.fileRequests.clear();
        var cache = world.resolve("primary/environment");
        Files.writeString(cache.resolve("config/flag"), "local-copy");
        connection.issuer = connection.renderIssuer = other;
        for (boolean pending : List.of(true,false)) {
            assertThrows(java.util.concurrent.ExecutionException.class,() ->
                    sync.syncWorld(world,info.snapshotId(),pending,()->true).get(5,TimeUnit.SECONDS));
        }
        var save = Files.createDirectory(tempDir.resolve("save"));
        assertThrows(java.io.IOException.class, () -> sync.syncSavedData(cache,save,"world",()->true));
        connection.issuer = connection.renderIssuer = null;
        assertThrows(java.util.concurrent.ExecutionException.class,() ->
                sync.syncWorld(world,info.snapshotId(),false,()->true).get(5,TimeUnit.SECONDS));
        assertEquals("local-copy", Files.readString(cache.resolve("config/flag")));
        assertTrue(connection.fileRequests.isEmpty());
    }

    @Test void workerRefreshesCustomRootDataWithASeparateVerifiedSource() throws Exception {
        Path cache = tempDir.resolve("primary/environment"), save = Files.createDirectories(tempDir.resolve("save"));
        String progress = "ExampleMod/子目录/进度.json";
        var frozen = Map.of(progress, "old", "ExampleMod/removed.bin", "obsolete", "ExampleMod/scripts/run.js", "safe",
                "config/mod.json", "original", "mods/mod.jar", "original", "Other/settings.json", "old");
        for (var entry : frozen.entrySet()) write(cache.resolve(entry.getKey()), entry.getValue());
        var latest = Map.of(progress, "new", "ExampleMod/added.bin", "newfile", "ExampleMod/scripts/run.js", "unsafe",
                "config/mod.json", "update", "mods/mod.jar", "update", "Other/settings.json", "update");
        var connection = new PairConnection(latest, Map.of());
        connection.dynamic = true;
        var client = new EnvSyncClient(connection, new GlobalConfig());
        var base = EnvironmentScanner.scan(cache, List.of());
        var prepared = client.syncWorkerData(cache, save, "world", base, tempDir.resolve("overlay"), () -> true);
        assertTrue(prepared.changed());
        assertEquals("new", Files.readString(prepared.source(cache, progress).resolve(progress)));
        assertEquals("old", Files.readString(cache.resolve(progress)));
        assertFalse(prepared.manifest().files().containsKey("ExampleMod/removed.bin"));
        assertTrue(prepared.manifest().files().containsKey("ExampleMod/added.bin"));
        for (var key : List.of("ExampleMod/scripts/run.js", "config/mod.json", "mods/mod.jar", "Other/settings.json")) {
            assertEquals(base.files().get(key), prepared.manifest().files().get(key));
            assertEquals(cache, prepared.source(cache, key));
        }
    }

    @Test
    void workerRefreshesOnlySavedDataFromMostRecentCenterSnapshot() throws Exception {
        // 模拟主副预检仍绑定旧静态清单，但接管时中心已收到另一组的动态文件。
        Path cache = tempDir.resolve("primary/environment"), save = tempDir.resolve("active");
        String path = "world/data/mod.dat";
        write(cache.resolve(path), "first");
        write(save.resolve("data/mod.dat"), "first");
        WorldSavedData.recordInitial(save);
        var connection = new PairConnection(Map.of(path, "later", "world/data/chunks.dat", "tickets",
                "config/mod.json", "pending-version", "mods/next.jar", "pending-jar"), Map.of());
        var client = new EnvSyncClient(connection, new GlobalConfig());
        client.syncSavedData(cache, save, "world", () -> true);
        assertEquals(List.of("PRIMARY_CLIENT:" + path), connection.fileRequests);
        assertEquals(List.of("a".repeat(64)), connection.requestedSnapshots);
        assertEquals("later", Files.readString(save.resolve("data/mod.dat")));
        assertEquals("first", Files.readString(cache.resolve(path)));
        client.syncSavedData(cache, save, "world", () -> true);
        assertEquals(1, connection.fileRequests.size(), "已确认的未改动文件无需重复下载");
    }

    @Test
    void unchangedPairAndProxyKeepVerifiedFilesButRepairEqualSizeDamage() throws Exception {
        PairConnection connection = new PairConnection(Map.of("a", "first"), Map.of("b", "second"));
        var client = new EnvSyncClient(connection, new GlobalConfig());
        Path primary = tempDir.resolve("a"), secondary = tempDir.resolve("b"), proxy = tempDir.resolve("proxy");
        client.syncPair(primary, secondary).get(5, TimeUnit.SECONDS);
        client.syncTo(proxy, null).get(5, TimeUnit.SECONDS);
        var files = List.of(primary.resolve("a"), secondary.resolve("b"), proxy.resolve("a"));
        var mark = java.nio.file.attribute.FileTime.fromMillis(1600000000000L);
        // Windows 上 Files.copy 也能保留时间戳。用外部见证文件确认校验命中时没有替换 inode。
        for (Path file : files) {
            Files.setLastModifiedTime(file, mark);
            Files.createLink(tempDir.resolve("witness-" + files.indexOf(file)), file);
        }
        connection.fileRequests.clear();
        client.syncPair(primary, secondary).get(5, TimeUnit.SECONDS);
        client.syncTo(proxy, null).get(5, TimeUnit.SECONDS);
        assertTrue(connection.fileRequests.isEmpty());
        for (Path file : files) assertTrue(Files.isSameFile(file, tempDir.resolve("witness-" + files.indexOf(file))));
        Files.writeString(primary.resolve("a"), "wrong");
        Files.setLastModifiedTime(primary.resolve("a"), mark);
        client.syncPair(primary, secondary).get(5, TimeUnit.SECONDS);
        assertEquals("first", Files.readString(primary.resolve("a")));
        assertEquals(List.of("PRIMARY_CLIENT:a"), connection.fileRequests);
    }

    @Test
    void clientCacheSharesOnlyVerifiedSourcesAndKeepsWorkerDependenciesOutOfGame() throws Exception {
        var common = Map.of("libraries/com/example/x/1/x-1.jar", "lib",
                ".fabric/server/1.20.4-server.jar", "worker",
                "versions/1.20.4/server-1.20.4.jar", "vanilla",
                "libraries/custom-settings.json", "keep",
                "mods/shared.jar", "shared", "config/a", "common");
        var extra = new HashMap<>(common);
        extra.put("mods/client-only.jar", "client");
        var connection = new PairConnection(common, extra);
        var client = new EnvSyncClient(connection, new GlobalConfig());
        var result = client.syncWorld(tempDir, "v1", false, () -> true).get(5, TimeUnit.SECONDS);
        Path primary = tempDir.resolve("primary/environment");
        Path secondary = tempDir.resolve("secondary/environment");
        var view = new ClientEnvironmentView(primary, secondary, result);
        assertFalse(Files.exists(secondary.resolve("mods/shared.jar")));
        assertEquals(primary.resolve("mods/shared.jar"), view.source("mods/shared.jar"));
        assertEquals(secondary.resolve("mods/client-only.jar"), view.source("mods/client-only.jar"));
        assertEquals("lib", Files.readString(primary.resolve("libraries/com/example/x/1/x-1.jar")));
        assertTrue(view.manifest().files().containsKey("libraries/com/example/x/1/x-1.jar"));
        assertTrue(view.manifest().files().containsKey("libraries/custom-settings.json"));
        assertTrue(Files.isDirectory(tempDir.resolve("primary/data")));
        assertTrue(Files.isDirectory(tempDir.resolve("secondary/data")));
        assertThrows(java.io.IOException.class, () -> view.source("../intruder"));
        assertEquals(connection.manifests.get(SECONDARY_CLIENT).files(), result.secondaryManifest().files());
    }

    @Test
    void rendererFiltersOnlyDependenciesProvenByServerLists() throws Exception {
        Path server = tempDir.resolve(".fabric/server/1.20.4-server.jar");
        Files.createDirectories(server.getParent());
        String hash = Sha256.hex("dependency");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(server))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("META-INF/libraries.list"));
            zip.write((hash + "\tlib\torg/test/lib/1/lib-1.jar\n" + hash + "\talt\torg/test/alt/1/alt-1.jar\n")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("META-INF/versions.list"));
            zip.write((hash + "\t1.20.4\t1.20.4/server-1.20.4.jar\n").getBytes(StandardCharsets.UTF_8));
        }
        write(tempDir.resolve("libraries/org/test/lib/1/lib-1.jar"), "dependency");
        write(tempDir.resolve("libraries/org/test/alt/1/alt-1.jar"), "different");
        write(tempDir.resolve("versions/1.20.4/server-1.20.4.jar"), "dependency");
        write(tempDir.resolve("mods/client.jar"), "keep");
        var manifest = EnvironmentScanner.scan(tempDir, List.of());
        var pair = new EnvSyncClient.PairResult("p", "s", "v1", manifest, manifest);
        assertEquals(java.util.Set.of("libraries/org/test/alt/1/alt-1.jar", "mods/client.jar"),
                new ClientEnvironmentView(tempDir, tempDir.resolve("other"), pair).manifest().files().keySet());
    }

    @Test
    void cancelledWorldDownloadStopsBeforeNextFileAndAllowsFreshLogin() throws Exception {
        PairConnection connection = new PairConnection(Map.of("a", "first", "b", "second"), Map.of());
        var client = new EnvSyncClient(connection, new GlobalConfig());
        var current = new java.util.concurrent.atomic.AtomicBoolean(true);
        connection.beforeFile = key -> current.set(false);
        assertThrows(Exception.class, () -> client.syncWorld(tempDir, "v1", false, current::get).join());
        assertEquals(List.of("PRIMARY_CLIENT:a"), connection.fileRequests);
        assertFalse(Files.exists(tempDir.resolve("primary/environment/a")));
        client.syncWorld(tempDir, "v1", false, () -> true).join();
        assertEquals("second", Files.readString(tempDir.resolve("primary/environment/b")));
    }

    @Test
    void onlineUpdateStoresOnlyChangesAndLoginConsumesValidatedPending() throws Exception {
        var first = new PairConnection(Map.of("common", "same", "cfg", "old"), Map.of("common", "same"));
        new EnvSyncClient(first, new GlobalConfig()).syncWorld(tempDir, "v1", false, () -> true).join();
        var next = new PairConnection(Map.of("common", "same", "cfg", "new"), Map.of("common", "same", "extra", "x"));
        var client = new EnvSyncClient(next, new GlobalConfig());
        client.syncWorld(tempDir, "v1", true, () -> true).join();
        Path pending = tempDir.resolve("pending-environment");
        Path cfg = tempDir.resolve("primary/environment/cfg");
        assertEquals("old", Files.readString(cfg));
        assertFalse(Files.exists(pending.resolve("primary/common")));
        assertEquals("new", Files.readString(pending.resolve("primary/cfg")));
        Files.writeString(pending.resolve("secondary/extra"), "y");
        next.fileRequests.clear();
        client.syncWorld(tempDir, "v1", false, () -> true).join();
        assertEquals(List.of("SECONDARY_CLIENT:extra"), next.fileRequests);
        assertEquals("new", Files.readString(cfg));
        assertEquals("x", Files.readString(tempDir.resolve("secondary/environment/extra")));
        assertFalse(Files.exists(pending.resolve("primary")));
        assertFalse(Files.exists(pending.resolve("secondary")));
    }

    @Test
    void worldCleanupPreservesFreshAndUnmanagedFilesAndDoesNotDiscardPendingOnFailure() throws Exception {
        Path stale = tempDir.resolve("primary/.p2p-env-stage-123456789123456789");
        Path fresh = tempDir.resolve("secondary/.p2p-env-stage-823456789123456789");
        Path other = tempDir.resolve("primary/.p2p-env-stage-personal");
        for (Path dir : List.of(stale, fresh, other)) write(dir.resolve("file"), "old");
        for (Path dir : List.of(stale, other))
            Files.setLastModifiedTime(dir, java.nio.file.attribute.FileTime.fromMillis(1600000000000L));
        Path pending = tempDir.resolve("pending-environment/primary/value");
        write(pending, "new");
        var connection = new PairConnection(Map.of("value", "new"), Map.of("broken", "bad"));
        connection.beforeFile = key -> { throw new java.io.IOException("传输失败"); };
        var client = new EnvSyncClient(connection, new GlobalConfig());
        assertThrows(Exception.class, () -> client.syncWorld(tempDir, "v1", false, () -> true).join());
        assertEquals("new", Files.readString(pending));
        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(fresh.resolve("file")));
        assertTrue(Files.exists(other.resolve("file")));
    }

    @Test
    void sharedContentDownloadsOnceWhileRoleFilesRemainIndependent() throws Exception {
        PairConnection connection = new PairConnection(
                Map.of("config/shared.txt", "shared", "mods/primary.jar", "primary"),
                Map.of("config/renamed.txt", "shared", "mods/secondary.jar", "secondary"));
        Path primary = tempDir.resolve("primary");
        Path secondary = tempDir.resolve("secondary");

        EnvSyncClient.PairResult result = new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(primary, secondary).get(5, TimeUnit.SECONDS);

        assertEquals(connection.manifests.get(PRIMARY_CLIENT).globalHash(), result.primaryHash());
        assertEquals(connection.manifests.get(SECONDARY_CLIENT).globalHash(), result.secondaryHash());
        assertEquals(List.of(PRIMARY_CLIENT, SECONDARY_CLIENT), connection.manifestRequests);
        assertEquals(3, connection.fileRequests.size());
        assertFalse(connection.fileRequests.contains("SECONDARY_CLIENT:config/renamed.txt"));
        assertEquals("shared", Files.readString(secondary.resolve("config/renamed.txt")));
        assertFalse(Files.exists(primary.resolve("mods/secondary.jar")));
        assertFalse(Files.exists(secondary.resolve("mods/primary.jar")));

        // 配置必须是独立文件：一个角色运行时改写配置，不能同步污染另一角色。
        Files.writeString(secondary.resolve("config/renamed.txt"), "changed");
        assertEquals("shared", Files.readString(primary.resolve("config/shared.txt")));
        assertFalse(Files.isSameFile(primary.resolve("config/shared.txt"),
                secondary.resolve("config/renamed.txt")));
    }

    @Test
    void matchingSecondaryFileCanSeedPrimaryWithoutDownload() throws Exception {
        PairConnection connection = new PairConnection(
                Map.of("config/main.txt", "shared"), Map.of("config/copy.txt", "shared"));
        Path primary = tempDir.resolve("primary");
        Path secondary = tempDir.resolve("secondary");
        write(secondary.resolve("config/copy.txt"), "shared");

        new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(primary, secondary).get(5, TimeUnit.SECONDS);

        assertTrue(connection.fileRequests.isEmpty());
        assertEquals("shared", Files.readString(primary.resolve("config/main.txt")));
    }

    @Test
    void unlistedSecondaryFileIsNotAReuseSource() throws Exception {
        PairConnection connection = new PairConnection(Map.of("config/main.txt", "shared"), Map.of());
        Path primary = tempDir.resolve("primary");
        Path secondary = tempDir.resolve("secondary");
        write(secondary.resolve("config/old-world.txt"), "shared");

        new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(primary, secondary).get(5, TimeUnit.SECONDS);

        assertEquals(List.of("PRIMARY_CLIENT:config/main.txt"), connection.fileRequests);
        assertFalse(Files.exists(secondary.resolve("config/old-world.txt")));
    }

    @Test
    void changedPublishedDirectoryDoesNotCorruptValidatedStagingReuse() throws Exception {
        PairConnection connection = new PairConnection(
                Map.of("config/shared.txt", "shared"),
                Map.of("config/a-first.txt", "unique", "config/shared.txt", "shared"));
        Path primary = tempDir.resolve("primary");
        Path secondary = tempDir.resolve("secondary");
        connection.beforeFile = key -> {
            if (key.equals("SECONDARY_CLIENT:config/a-first.txt")) {
                // 模拟下载期间旧环境被模组改写；副角色仍可复用已验证的主角色暂存内容。
                write(primary.resolve("config/shared.txt"), "broken");
            }
        };

        new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(primary, secondary).get(5, TimeUnit.SECONDS);

        assertEquals(2, connection.fileRequests.size());
        assertEquals("shared", Files.readString(primary.resolve("config/shared.txt")));
        assertEquals("shared", Files.readString(secondary.resolve("config/shared.txt")));
        try (var files = Files.walk(secondary)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void aNewPairDoesNotReuseAnotherWorldDirectory() throws Exception {
        PairConnection connection = new PairConnection(
                Map.of("config/shared.txt", "shared"), Map.of("config/shared.txt", "shared"));
        EnvSyncClient client = new EnvSyncClient(connection, new GlobalConfig());
        client.syncPair(tempDir.resolve("world-a/primary"), tempDir.resolve("world-a/secondary"))
                .get(5, TimeUnit.SECONDS);
        client.syncPair(tempDir.resolve("world-b/primary"), tempDir.resolve("world-b/secondary"))
                .get(5, TimeUnit.SECONDS);

        assertEquals(2, connection.fileRequests.size());
    }

    @Test
    void reuseCannotBypassDestinationTraversalCheck() throws Exception {
        PairConnection connection = new PairConnection(
                Map.of("config/shared.txt", "shared"), Map.of("../escaped.txt", "shared"));

        assertThrows(Exception.class, () -> new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(tempDir.resolve("primary"), tempDir.resolve("secondary"))
                .get(5, TimeUnit.SECONDS));

        assertFalse(Files.exists(tempDir.resolve("escaped.txt")));
    }

    @Test
    void expiredSecondarySnapshotRefetchesBothManifests() throws Exception {
        PairConnection connection = new PairConnection(
                Map.of("config/shared.txt", "shared"),
                Map.of("config/shared.txt", "shared", "config/unique.txt", "unique"));
        connection.expireSecondaryOnce = true;

        new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(tempDir.resolve("primary"), tempDir.resolve("secondary"))
                .get(5, TimeUnit.SECONDS);

        assertEquals(List.of(PRIMARY_CLIENT, SECONDARY_CLIENT, PRIMARY_CLIENT, SECONDARY_CLIENT),
                connection.manifestRequests);
        assertEquals(List.of("v1", "v1", "v2", "v2"),
                connection.requestedSnapshots);
        assertEquals("unique", Files.readString(tempDir.resolve("secondary/config/unique.txt")));
    }

    @Test
    void rejectsOverlappingRoleDirectoriesBeforeNetworkRequests() {
        PairConnection connection = new PairConnection(Map.of(), Map.of());

        assertThrows(Exception.class, () -> new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(tempDir.resolve("environment"), tempDir.resolve("environment/secondary"))
                .get(5, TimeUnit.SECONDS));

        assertTrue(connection.manifestRequests.isEmpty());
    }

    @Test
    void separateSyncToCallsKeepTheirExistingFullViewContract() throws Exception {
        PairConnection connection = new PairConnection(Map.of("config/full.txt", "full"), Map.of());
        EnvSyncClient client = new EnvSyncClient(connection, new GlobalConfig());
        String hash = client.syncTo(tempDir.resolve("proxy"), null).get(5, TimeUnit.SECONDS);

        assertEquals(connection.manifests.get(PRIMARY_CLIENT).globalHash(), hash);
        assertEquals("full", Files.readString(tempDir.resolve("proxy/config/full.txt")));
    }

    private static void write(Path file, String contents) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, contents);
    }

    @Test
    void matchingSymbolicLinkMustNotCountAsIndependentRoleFile() throws Exception {
        PairConnection connection = new PairConnection(
                Map.of("config/shared.txt", "shared"), Map.of("config/shared.txt", "shared"));
        Path primary = tempDir.resolve("primary"), secondary = tempDir.resolve("secondary");
        Path original = primary.resolve("config/shared.txt"), linked = secondary.resolve("config/shared.txt");
        write(original, "shared");
        Files.createDirectories(linked.getParent());
        try { Files.createSymbolicLink(linked, original); }
        catch (java.io.IOException | UnsupportedOperationException error) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "当前Windows账户不能创建符号链接");
        }
        assertThrows(Exception.class, () -> new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(primary, secondary).get(5, TimeUnit.SECONDS));
        assertEquals("shared", Files.readString(original));
    }

    @Test
    void newDirectoryDoesNotRetainAnUnlistedPredictableTemporaryPath() throws Exception {
        PairConnection connection = new PairConnection(Map.of("config/shared.txt", "shared"), Map.of());
        Path primary = tempDir.resolve("primary");
        Path oldTemporary = primary.resolve("config/shared.txt.p2pdl.tmp");
        write(oldTemporary, "must remain untouched");
        new EnvSyncClient(connection, new GlobalConfig())
                .syncPair(primary, tempDir.resolve("secondary")).get(5, TimeUnit.SECONDS);
        assertFalse(Files.exists(oldTemporary));
    }

    @FunctionalInterface
    private interface BeforeFile {
        void accept(String key) throws Exception;
    }

    private static final class PairConnection implements ControlConnection {
        boolean dynamic;
        private EnvironmentIdentity issuer;
        private EnvironmentIdentity renderIssuer;
        private final Map<ModPrefixResolver.Target, Map<String, String>> contents = new HashMap<>();
        private final Map<ModPrefixResolver.Target, EnvironmentManifest> manifests = new HashMap<>();
        private final List<ModPrefixResolver.Target> manifestRequests = new ArrayList<>();
        private final List<String> fileRequests = new ArrayList<>();
        private final List<String> requestedSnapshots = new ArrayList<>();
        private boolean expireSecondaryOnce;
        private boolean secondaryExpired;
        private boolean savedData;
        private BeforeFile beforeFile = key -> { };

        private PairConnection(Map<String, String> primary, Map<String, String> secondary) {
            contents.put(PRIMARY_CLIENT, primary);
            contents.put(SECONDARY_CLIENT, secondary);
            contents.forEach((target, files) -> {
                Map<String, EnvironmentManifest.Entry> entries = new HashMap<>();
                files.forEach((path, value) -> {
                    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                    entries.put(path, new EnvironmentManifest.Entry(Sha256.hex(bytes), bytes.length));
                });
                manifests.put(target, new EnvironmentManifest(entries));
            });
        }

        @Override
        public CompletableFuture<ControlMessage> request(ControlMessage message) {
            try {
                JsonObject json = new JsonObject();
                if (message.type() == MessageType.ENV_CHANGED) {
                    assertEquals("saved_data", message.json().get("action").getAsString());
                    savedData = true;
                    var latest = new EnvironmentPreflightInfo(1, 0, "test", "world",
                            "a".repeat(64), "b".repeat(64), Map.of());
                    var response = latest.toJson();
                    if (dynamic) response.add("dynamicPaths", com.google.gson.JsonParser.parseString(
                            "[\"ExampleMod\",\"config\",\"mods\"]"));
                    return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ENV_CHANGED, response));
                }
                if (message.type() == MessageType.ENV_MANIFEST_REQUEST) {
                    var target = message.json().has("target")
                            ? ModPrefixResolver.Target.valueOf(message.json().get("target").getAsString())
                            : PRIMARY_CLIENT;
                    manifestRequests.add(target);
                    EnvironmentManifest manifest = manifests.get(target);
                    if (savedData) assertEquals("a".repeat(64), message.json().get("snapshotId").getAsString());
                    json.addProperty("snapshotId", savedData ? "a".repeat(64) : secondaryExpired ? "v2" : "v1");
                    json.addProperty("filteredHash", manifest.globalHash());
                    json.add("manifest", manifest.toJson());
                    EnvironmentIdentity signingKey = target == PRIMARY_CLIENT ? issuer : renderIssuer;
                    if (signingKey != null) signingKey.sign(json, target);
                    return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ENV_MANIFEST, json));
                }
                assertEquals(MessageType.ENV_FILE_REQUEST, message.type());
                String snapshotId = message.json().get("snapshotId").getAsString();
                requestedSnapshots.add(snapshotId);
                String path = message.json().get("path").getAsString();
                var target = contents.get(PRIMARY_CLIENT).containsKey(path) ? PRIMARY_CLIENT : SECONDARY_CLIENT;
                assertEquals(0, message.json().get("offset").getAsLong());
                String key = target.name() + ":" + path;
                fileRequests.add(key);
                beforeFile.accept(key);
                if (target == SECONDARY_CLIENT && expireSecondaryOnce && !secondaryExpired) {
                    secondaryExpired = true;
                    json.addProperty("code", "snapshot_not_found");
                    return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ERROR, json));
                }
                byte[] payload = contents.get(target).get(path).getBytes(StandardCharsets.UTF_8);
                json.addProperty("snapshotId", snapshotId);
                json.addProperty("path", path);
                json.addProperty("offset", 0);
                json.addProperty("total", payload.length);
                json.addProperty("last", true);
                return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ENV_FILE_DATA, json, payload));
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }

        @Override public void send(ControlMessage message) { }
        @Override public SocketAddress remoteAddress() { return null; }
        @Override public UUID peerId() { return null; }
        @Override public void setPeerId(UUID peerId) { }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
    }
}
