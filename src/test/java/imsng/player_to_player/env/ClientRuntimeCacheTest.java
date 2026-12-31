package imsng.player_to_player.env;

import imsng.player_to_player.config.P2PPaths;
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

    @Test void installedJarsSurviveFormUrlDecodingAndKeepOriginalWorldData() throws Exception {
        // 有些资源加载器把类来源 URL 当作表单解码，IP 与世界名之间的加号会变成空格。
        var paths = new P2PPaths(root);
        Path world = paths.worldFolder("realm", "城镇+东~2B");
        assertEquals("realm+城镇+东~2B", world.getFileName().toString());
        Path legacy = Files.createDirectories(world.resolve("client-runtime/old/game"));
        Files.writeString(legacy.getParent().resolve(ClientRuntimeStartup.MANIFEST_FILE), "{}");
        Files.writeString(legacy.resolve("options.txt"), "lang:zh_cn");
        assertFalse(ClientLocalSettings.belongsToWorld(world, legacy));
        var source = Files.writeString(root.resolve("input.jar"), "registered");
        var mods = Map.of("mods/town.jar", source);
        var manifest = new EnvironmentManifest(Map.of("mods/town.jar",
                new EnvironmentManifest.Entry(Sha256.hexOfFile(source), Files.size(source))));
        var game = ClientRuntimeCache.install(world, legacy, HASH, true, manifest, mods, path -> "guide");
        var jar = game.resolve("mods/town.jar");
        assertFalse(root.relativize(jar).toString().contains("+"), "安装路径不能让模组把 + 解码成空格");
        assertEquals(jar.toUri().getPath(), java.net.URLDecoder.decode(jar.toUri().toURL().getPath(),
                java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(ClientLocalSettings.belongsToWorld(world, game));
        assertFalse(ClientLocalSettings.belongsToWorld(paths.worldFolder("realm", "城镇~2B东+"), game));
        assertEquals("lang:zh_cn", Files.readString(game.resolve("options.txt")));
        Files.writeString(game.resolve("options.txt"), "lang:en_us");
        assertTrue(ClientLocalSettings.saveCurrent(game));
        assertEquals("lang:en_us", Files.readString(world.resolve("client-settings/options.txt")));
        assertEquals("lang:zh_cn", Files.readString(legacy.resolve("options.txt")));
        expire(game);
        assertEquals(game, ClientRuntimeCache.install(world, root, HASH, true, manifest, mods, path -> "guide"));
    }

    @Test void escapedInstancesSeparateWorldNamesAndKeepRetirementInsideOneWorld() throws Exception {
        var paths = new P2PPaths(root);
        var first = paths.worldFolder("realm", "A~2B");
        var second = paths.worldFolder("realm", "A+");
        assertNotEquals(P2PPaths.clientRuntimes(first), P2PPaths.clientRuntimes(second));
        assertNotEquals(P2PPaths.workerInstallation(first), P2PPaths.workerInstallation(second));
        for (var world : java.util.List.of(first, second)) {
            assertEquals(world, P2PPaths.worldOfClientRuntimes(P2PPaths.clientRuntimes(world)));
            var worker = P2PPaths.workerInstallation(world);
            assertFalse(root.relativize(worker).toString().contains("+"));
            assertEquals(P2PPaths.clientRuntimes(world).getParent(), worker.getParent().getParent());
        }
        // 非规范编码不可取得其他世界的个人选项或清理权限。
        assertThrows(IOException.class, () -> P2PPaths.worldOfClientRuntimes(
                root.resolve("instances/realm~2B~other/client-runtime")));
        var source = Files.writeString(root.resolve("input.jar"), "abc");
        var manifest = new EnvironmentManifest(Map.of("mods/a.jar", new EnvironmentManifest.Entry(Sha256.hexOfFile(source), 3)));
        var mods = Map.of("mods/a.jar", source);
        var old = ClientRuntimeCache.install(first, root, HASH, true, manifest, mods, ignored -> "");
        var game = ClientRuntimeCache.install(first, root, HASH, true, manifest, mods, ignored -> "");
        var other = ClientRuntimeCache.install(second, root, HASH, true, manifest, mods, ignored -> "");
        expire(old);
        expire(other);
        ClientRuntimeCache.afterLogin(first, game);
        assertFalse(Files.exists(old.resolve("mods/a.jar")));
        assertTrue(Files.exists(game.resolve("mods/a.jar")));
        assertTrue(Files.exists(other.resolve("mods/a.jar")));
    }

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
