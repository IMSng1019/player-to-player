package imsng.player_to_player.env;

import imsng.player_to_player.env.restart.RestartTaskStore;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ClientRuntimeCacheTest {
    @TempDir Path root;
    private static final String HASH = "a".repeat(64);

    @Test void onlyRecordedLauncherJarsCanFollowThePlayerAcrossServers() throws Exception {
        Path local = Files.writeString(root.resolve("helper.jar"), "personal");
        Path remote = Files.writeString(root.resolve("server.jar"), "not-local");
        String localKey = "mods/client-local-helper.jar";
        // 即便服务器刻意采用保留项同款文件名，也不能靠名字取得跨服继承资格。
        String remoteKey = "mods/client-local-former.jar";
        var installed = new EnvironmentManifest(Map.of(
                localKey, new EnvironmentManifest.Entry(Sha256.hexOfFile(local), Files.size(local)),
                remoteKey, new EnvironmentManifest.Entry(Sha256.hexOfFile(remote), Files.size(remote))));
        var sources = Map.of(localKey, local, remoteKey, remote);
        assertEquals(Map.of("helper", local), ClientRuntimeCache.portableJars(root, Map.of("helper", local)));
        var game = ClientRuntimeCache.install(root.resolve("world"), root, HASH, true, installed, sources,
                java.util.Set.of("helper"), other -> "test");
        Map<String, Path> loaded = Map.of("helper", game.resolve(localKey), "former", game.resolve(remoteKey));
        assertEquals(Map.of("helper", game.resolve(localKey)), ClientRuntimeCache.portableJars(game, loaded));
        expire(game);
        assertEquals(game, ClientRuntimeCache.install(root.resolve("world"), root, HASH, true, installed,
                sources, other -> "test"));
        assertTrue(ClientRuntimeCache.portableJars(game, loaded).isEmpty());
        expire(game);
        assertEquals(game, ClientRuntimeCache.install(root.resolve("world"), root, HASH, true, installed,
                sources, java.util.Set.of("helper"), other -> "test"));
        Files.writeString(game.resolve(localKey), "tampered");
        assertTrue(ClientRuntimeCache.portableJars(game, loaded).isEmpty());
        Files.delete(game.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE));
        assertTrue(ClientRuntimeCache.portableJars(game, loaded).isEmpty());
    }

    private Path install() throws IOException {
        Path source = Files.writeString(root.resolve("input"), "abc");
        var item = new EnvironmentManifest.Entry(Sha256.hexOfFile(source), 3);
        return ClientRuntimeCache.install(root.resolve("world"), root, HASH, true,
                new EnvironmentManifest(Map.of("mods/a.jar", item, "config/a", item)),
                Map.of("mods/a.jar", source, "config/a", source), game -> "guide");
    }

    private void expire(Path game) throws IOException {
        Path record = game.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE);
        var json = JsonUtil.parseObject(Files.readString(record));
        json.addProperty("installerStartedAt", 0L);
        Files.writeString(record, json.toString());
    }

    @Test void validatesBeforeReuseAndReservesAcrossLaunchGap() throws Exception {
        Path game = install();
        assertNotEquals(game, install());
        expire(game);
        assertEquals(game, install());
        expire(game);
        Files.writeString(game.resolve("config/a"), "xyz");
        assertNotEquals(game, install());
        assertEquals("xyz", Files.readString(game.resolve("config/a")));
    }

    @Test void retiresOnlyUnchangedManagedJarsAfterLogin() throws Exception {
        Path game = install(), current = install();
        expire(game);
        expire(current);
        Files.writeString(game.resolve("mods/extra.jar"), "extra");
        Files.writeString(game.resolve("config/a"), "custom");
        Files.writeString(game.resolve("options.txt"), "personal");
        ClientRuntimeCache.afterLogin(root.resolve("world"), current);
        assertFalse(Files.exists(game.resolve("mods/a.jar")));
        assertEquals("extra", Files.readString(game.resolve("mods/extra.jar")));
        assertEquals("custom", Files.readString(game.resolve("config/a")));
        assertEquals("personal", Files.readString(game.resolve("options.txt")));
        assertTrue(Files.exists(current.resolve("mods/a.jar")));
    }

    @Test void preservesManuallyLaunchedUnmanagedAndRecoverableProfiles() throws Exception {
        Path manual = install(), protectedGame = install(), unknown = install(), current = install();
        expire(manual);
        expire(protectedGame);
        expire(unknown);
        ClientRuntimeCache.recordManualLaunch(manual);
        Files.delete(unknown.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE));
        new RestartTaskStore(root).create(UUID.randomUUID(), "host", HASH, protectedGame);
        ClientRuntimeCache.afterLogin(root.resolve("world"), current);
        for (var game : new Path[]{manual, protectedGame, unknown}) {
            assertTrue(Files.exists(game.resolve("mods/a.jar")));
        }
    }

    @Test void failedPreparationDoesNotLeaveCopies() throws Exception {
        Path source = Files.writeString(root.resolve("input"), "wrong");
        var manifest = new EnvironmentManifest(Map.of("mods/a.jar", new EnvironmentManifest.Entry("0".repeat(64), 5)));
        assertThrows(IOException.class, () -> ClientRuntimeCache.install(root.resolve("world"), root, HASH,
                true, manifest, Map.of("mods/a.jar", source), game -> "guide"));
        try (var files = Files.walk(root)) {
            assertTrue(files.noneMatch(path -> path.endsWith("a.jar")));
        }
    }

    @Test void damagedManifestDoesNotAuthorizeDeletionOfLoaderCaches() throws Exception {
        Path corrupt = install(), current = install();
        expire(corrupt);
        Path record = corrupt.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE);
        var json = JsonUtil.parseObject(Files.readString(record));
        json.getAsJsonObject("manifest").getAsJsonObject("files").remove("mods/a.jar");
        Files.writeString(record, json.toString());
        Path cache = Files.createDirectories(corrupt.resolve(".fabric/processedMods")).resolve("mod.jar");
        Files.writeString(cache, "generated");
        ClientRuntimeCache.afterLogin(root.resolve("world"), current);
        assertTrue(Files.exists(record));
        assertTrue(Files.exists(cache));
    }

    @Test void changedJarSurvivesAndCannotBeReused() throws Exception {
        Path customized = install();
        expire(customized);
        Files.writeString(customized.resolve("mods/a.jar"), "xyz");
        Path current = install();
        assertNotEquals(customized, current);
        ClientRuntimeCache.afterLogin(root.resolve("world"), current);
        assertEquals("xyz", Files.readString(customized.resolve("mods/a.jar")));
    }

    @Test void abandonedUnpublishedInstallationIsNeverReusedButCanBeRetired() throws Exception {
        Path crashed = install();
        expire(crashed);
        Files.move(crashed.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE),
                crashed.getParent().resolve(".p2p-installing.json"));
        Path current = install();
        assertNotEquals(crashed, current);
        ClientRuntimeCache.afterLogin(root.resolve("world"), current);
        assertFalse(Files.exists(crashed.resolve("mods/a.jar")));
        assertTrue(Files.exists(current.resolve("mods/a.jar")));
    }
}
