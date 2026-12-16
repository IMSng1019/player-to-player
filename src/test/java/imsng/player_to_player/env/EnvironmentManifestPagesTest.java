package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.runtime.RuntimeInstallation;
import imsng.player_to_player.runtime.WorkerEnvironmentProof;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.util.JsonUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class EnvironmentManifestPagesTest {
    @TempDir Path root;

    @Test void emptyFolderDeletionIsAppliedEvenIfStaticVersionIsUnchanged() throws Exception {
        var cache = root.resolve("primary");
        var run = root.resolve("runtime");
        Files.createDirectories(cache.resolve("marker"));
        RuntimeInstallation.install(cache, run, "world", Map.of(), "static");
        RuntimeInstallation.markReady(run, "static");
        assertTrue(Files.isDirectory(run.resolve("marker")));
        Files.delete(cache.resolve("marker"));
        RuntimeInstallation.install(cache, run, "world", Map.of(), "static");
        assertFalse(Files.exists(run.resolve("marker")));
    }

    @Test void invalidEmptyDirectoryNamesAreRejectedBeforeAnyInstallation() {
        for (var dir : List.of("../other", "/root", "mod//nested", "mod/./nested", "example:stream")) {
            var manifest = new EnvironmentManifest(Map.of(), Set.of(dir));
            var reader = new EnvironmentManifestPages.Reader(EnvironmentPathPolicy.create(List.of()), null);
            assertThrows(java.io.IOException.class, () ->
                    reader.accept(new EnvironmentManifestPages(manifest).page(manifest.globalHash(), 0)));
        }
    }

    @Test void largeManifestKeepsEveryPageWithinFrameAndVerifiesWholeView() throws Exception {
        var files = new TreeMap<String, EnvironmentManifest.Entry>();
        var value = new EnvironmentManifest.Entry(Sha256.hex("sample"), 6);
        // 已复现单帧溢出的 13 万个模组小文件。直接构造清单以免在构建机创建十几万个文件。
        for (int i = 0; i < 130_000; i++) files.put("ExampleMod/cache/region-" + i + "/progress.json", value);
        files.put("mods/server-test.jar", value);
        var full = new EnvironmentManifest(files, Set.of("ExampleMod/空目录", "one/more"));
        var snapshot = new EnvironmentSnapshot(full, 1);
        var cache = new EnvironmentManifestPages.Cache();
        var view = cache.get(snapshot, ModPrefixResolver.Target.PRIMARY_CLIENT);
        var reader = new EnvironmentManifestPages.Reader(EnvironmentPathPolicy.create(List.of()), null);
        long bytes = 0;
        do {
            assertSame(view, cache.get(snapshot, ModPrefixResolver.Target.PRIMARY_CLIENT));
            var json = view.page(full.globalHash(), reader.offset());
            String packed = JsonUtil.GSON.toJson(json);
            int size = packed.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            assertTrue(size + 12 < Protocol.MAX_FRAME_BYTES);
            bytes += size;
            if (reader.accept(JsonUtil.parseObject(packed))) break;
        } while (true);
        assertTrue(bytes > Protocol.MAX_FRAME_BYTES);
        var received = reader.finish();
        files.remove("mods/server-test.jar");
        assertEquals(files, received.files());
        assertEquals(full.emptyDirectories(), received.emptyDirectories());
        assertEquals(full.globalHash(), reader.snapshotId());
    }

    @Test void repeatedOrMixedPagesCannotFinish() throws Exception {
        var files = new TreeMap<String, EnvironmentManifest.Entry>();
        for (int i = 0; i < 5000; ++i) files.put("mod/" + i, new EnvironmentManifest.Entry(Sha256.hex(""), 0));
        var full = new EnvironmentManifest(files);
        var view = new EnvironmentManifestPages(full);
        for (String mode : List.of("repeat", "id", "digest", "content")) {
            var reader = new EnvironmentManifestPages.Reader(EnvironmentPathPolicy.create(List.of()), full.globalHash());
            var first = view.page(full.globalHash(), 0);
            assertFalse(reader.accept(first));
            var next = view.page(full.globalHash(), reader.offset());
            switch (mode) {
                case "repeat" -> next.addProperty("offset", 0);
                case "id" -> next.addProperty("snapshotId", Sha256.hex("other"));
                case "digest" -> next.addProperty("filteredHash", Sha256.hex("other"));
                case "content" -> next.getAsJsonObject("manifest").getAsJsonObject("files").entrySet().iterator()
                        .next().getValue().getAsJsonObject().addProperty("size", 1L);
            }
            assertThrows(java.io.IOException.class, () -> {
                reader.accept(next);
                reader.finish();
            });
        }
    }

    @Test void emptyDirectoriesSurviveDownloadWorkerReinstallAndRemoteRemoval() throws Exception {
        var source = Files.createDirectories(root.resolve("server"));
        var empty = "ExampleMod/初始目录/empty";
        Files.createDirectories(source.resolve(empty));
        var manager = new EnvironmentSnapshotManager(source, root.resolve("repo"), List.of(), 10);
        manager.start();
        try {
            var config = new GlobalConfig();
            var routes = new EnumMap<MessageType, MessageHandler>(MessageType.class);
            EnvSyncServerHandlers.register(routes::put, manager, config);
            var client = new EnvSyncClient(new Connection() {
                @Override public CompletableFuture<ControlMessage> request(ControlMessage msg) {
                    var reply = new CompletableFuture<ControlMessage>();
                    routes.get(msg.type()).handle(new Connection() {
                        @Override public void send(ControlMessage response) { reply.complete(response); }
                    }, msg);
                    return reply;
                }
            }, config);
            var first = manager.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
            var primary = root.resolve("primary");
            var secondary = root.resolve("secondary");
            var pair = client.syncPair(primary, secondary, first.snapshotId()).get(10, TimeUnit.SECONDS);
            assertTrue(Files.isDirectory(primary.resolve(empty)));
            assertTrue(Files.isDirectory(secondary.resolve(empty)));
            var run = root.resolve("worker");
            for (int i = 0; i < 2; ++i) {
                RuntimeInstallation.install(primary, run, "world", Map.of(), pair.primaryHash());
                WorkerEnvironmentProof.verifyInstalled(run, root.resolve("save"), "world", pair.primaryManifest());
                RuntimeInstallation.markReady(run, pair.primaryHash());
                assertTrue(Files.isDirectory(run.resolve(empty)));
                Files.delete(run.resolve(empty));
            }
            Files.delete(source.resolve(empty));
            manager.requestRefresh();
            var second = manager.publishedAfterUpdates().get(10, TimeUnit.SECONDS);
            assertNotEquals(first.snapshotId(), second.snapshotId());
            client.syncPair(primary, secondary, second.snapshotId()).get(10, TimeUnit.SECONDS);
            assertFalse(Files.exists(primary.resolve(empty)));
            assertFalse(Files.exists(secondary.resolve(empty)));
        } finally { manager.stop(); }
    }

    @Test void nestedResourceNamesAndEmptyDataPackFoldersAreRelativeToTheWorld() throws Exception {
        Path from = root.resolve("from"), to = root.resolve("to");
        Files.createDirectories(from.resolve("datapacks/logs/empty"));
        Files.writeString(from.resolve("datapacks/logs/pack.mcmeta"), "{}");
        Files.createDirectories(from.resolve("serverconfig/logs"));
        Files.writeString(from.resolve("serverconfig/logs/data.json"), "ok");
        WorldEnvironmentResources.sync(from, to);
        assertTrue(Files.isRegularFile(to.resolve("datapacks/logs/pack.mcmeta")));
        assertTrue(Files.isDirectory(to.resolve("datapacks/logs/empty")));
        assertEquals("ok", Files.readString(to.resolve("serverconfig/logs/data.json")));
    }

    @Test void incompletePageMustNeverReplaceAnInstalledEnvironment() throws Exception {
        var manifest = new EnvironmentManifest(Map.of());
        for (String mode : List.of("gap", "truncated")) {
            var client = new EnvSyncClient(new Connection() {
                @Override public CompletableFuture<ControlMessage> request(ControlMessage request) {
                    var body = new JsonObject();
                    body.addProperty("offset", mode.equals("gap") ? 1 : 0);
                    body.addProperty("total", 1);
                    body.addProperty("snapshotId", manifest.globalHash());
                    body.addProperty("filteredHash", manifest.globalHash());
                    body.add("manifest", manifest.toJson());
                    return CompletableFuture.completedFuture(ControlMessage.of(MessageType.ENV_MANIFEST, body));
                }
            }, new GlobalConfig());
            var destination = Files.createDirectories(root.resolve(mode));
            Files.writeString(destination.resolve("before.json"), "old");
            assertThrows(ExecutionException.class, () ->
                    client.syncTo(destination, null).get(10, TimeUnit.SECONDS));
            assertEquals("old", Files.readString(destination.resolve("before.json")));
        }
    }

    private static class Connection implements ControlConnection {
        public CompletableFuture<ControlMessage> request(ControlMessage request) { throw new AssertionError(); }
        public void send(ControlMessage msg) { throw new AssertionError(); }
        public SocketAddress remoteAddress() { return null; }
        public UUID peerId() { return null; }
        public void setPeerId(UUID id) { }
        public boolean isOpen() { return true; }
        public void close() { }
    }
}
