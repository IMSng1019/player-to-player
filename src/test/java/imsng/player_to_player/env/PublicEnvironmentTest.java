package imsng.player_to_player.env;

import imsng.player_to_player.env.pack.PackPlanTest;
import imsng.player_to_player.env.pack.PackRules;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static imsng.player_to_player.env.ModPrefixResolver.Target.*;
import static org.junit.jupiter.api.Assertions.*;

class PublicEnvironmentTest {
    @TempDir Path temp;

    @Test void networkRulesBelongOnlyToTheCheckedWorkerAndAffectAdmission() throws Exception {
        var root = Files.createDirectories(temp.resolve("source"));
        String path = ".p2p-simulation-networks.json";
        String raw = """
                {"simulationNetworks":{"demo:power":{"demo:reader":["Link.Code","Link.Owner"],
                                                       "demo:writer":["Id","Owner"]}}}
                """;
        var previous = publishing(root, "{}").buildSnapshot();
        var store = publishing(root, raw);
        var next = store.buildSnapshot();
        assertNotEquals(previous.runtimeHash("world", Map.of()), next.runtimeHash("world", Map.of()));
        assertTrue(next.view(PRIMARY_CLIENT).files().containsKey(path));
        assertFalse(next.view(SECONDARY_CLIENT).files().containsKey(path));
        assertFalse(next.allowsUpload(path), "托管规则不得由计算端反向改写");
        String payload = new String(store.readAllBytes(next, path), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(payload.contains("demo:reader") && payload.contains("Link.Code"));
        assertFalse(payload.contains("simulationScopes"));
        assertNotEquals(next.runtimeHash("world", Map.of()), publishing(root, raw.replace("Link.Code", "Link.ID"))
                .buildSnapshot().runtimeHash("world", Map.of()));
        // 不允许预热目录的旧文件，或被同长度替换的本地文件影响新进程。
        Path work = Files.createDirectory(temp.resolve("worker"));
        var manifest = next.view(PRIMARY_CLIENT);
        assertThrows(IOException.class, () -> imsng.player_to_player.env.pack.SimulationNetworks.installed(work, manifest));
        Files.writeString(work.resolve(path), payload);
        assertFalse(imsng.player_to_player.env.pack.SimulationNetworks.installed(work, manifest).isEmpty());
        assertTrue(imsng.player_to_player.env.pack.SimulationNetworks.installed(work, previous.view(PRIMARY_CLIENT)).isEmpty());
        Files.writeString(work.resolve(path), payload.replace("Link.Code", "Link.Fake"));
        assertThrows(IOException.class, () -> imsng.player_to_player.env.pack.SimulationNetworks.installed(work, manifest));
        Files.writeString(root.resolve(path), "{}");
        assertThrows(IOException.class, store::buildSnapshot);
    }

    @Test void worldProgressAndRoutingAreDynamicButRoleChangesForStartupFilesAreNot() throws Exception {
        Path source = temp.resolve("source");
        Files.createDirectories(source.resolve("config"));
        Files.writeString(source.resolve("config/game"), "runtime");
        var store = publishing(source,"{\"pathRoles\":{\"config/game\":[\"client\"],\"world/data\":[\"server_client\"]}}");
        var before = store.buildSnapshot();
        Files.writeString(Files.createDirectories(source.resolve("world/data")).resolve("one.dat"),"custom");
        var next = store.buildSnapshot();
        assertNotEquals(before.snapshotId(),next.snapshotId());
        assertEquals(before.runtimeHash("world",Map.of()),next.runtimeHash("world",Map.of()));
        var changed = publishing(source,"{\"pathRoles\":{\"config/game\":[\"server_client\"],\"world/data\":[\"server_client\"]}}")
                .buildSnapshot();
        assertNotEquals(next.runtimeHash("world",Map.of()),changed.runtimeHash("world",Map.of()));
    }

    @Test void mustShipAnEnabledExternalPackFromTheRealWorldDirectory() throws Exception {
        Path source = temp.resolve("game");
        Path pack = Files.createDirectories(source.resolve("custom/map/datapacks/pack"));
        Files.writeString(pack.resolve("pack.mcmeta"),"{}");
        var rules = PackRules.parse("{\"pathRoles\":{\"custom/map/datapacks/pack\":[\"server\"]}}");
        var store = new EnvironmentSnapshotStore(source,temp.resolve("repo"),
                EnvironmentPathPolicy.worldMetadataExclusions("custom/map"),
                new EnvironmentPublisher(rules,Set.of("file/pack"),"0.19.3",null,"custom/map"));
        assertThrows(IOException.class,store::buildSnapshot);
    }

    @Test void commonCredentialFieldsAreNeverPublishedOrAcceptedAsOrdinaryConfig() throws Exception {
        Path source = temp.resolve("settings");
        var config = Files.createDirectories(source.resolve("config"));
        var store = publishing(source,"{}");
        var safe = Files.writeString(config.resolve("example.json"),
                "{\"password\":\"\",\"tokenEnabled\":true,\"message\":\"enter password here\"}");
        var previous = store.buildSnapshot();
        assertTrue(previous.manifest().files().containsKey("config/example.json"));
        String dummy = UUID.randomUUID().toString();
        for (String body : List.of("{\"service\":{\"accessToken\":\""+dummy+"\"}}", "password = '"+dummy+"'",
                "api-key: "+dummy, "db.password="+dummy, "{\"webhookUrl\":\""+dummy+"\"}")) {
            Files.writeString(safe, body);
            var failed = assertThrows(IOException.class,store::buildSnapshot);
            assertTrue(failed.getMessage().contains("config/example.json"));
            assertFalse(failed.toString().contains(dummy));
            assertEquals("forbidden", EnvironmentUploadStore.apply(source,List.of("config"),"config/other.toml","",
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        assertFalse(Files.exists(config.resolve("other.toml")));
        var privateOnly = publishing(source,"{\"pathRoles\":{\"config/example.json\":[\"server\"]}}");
        assertFalse(privateOnly.buildSnapshot().manifest().files().containsKey("config/example.json"));
    }

    private EnvironmentSnapshotStore publishing(Path source, String rules) throws IOException {
        return new EnvironmentSnapshotStore(source, temp.resolve("repo"), List.of(),
                new EnvironmentPublisher(PackRules.parse(rules), Set.of(), "0.19.3", null));
    }

    @Test void publicUnionNeverContainsHostDataAndRelayRebuildsTheSameRoleViews() throws Exception {
        Path source = temp.resolve("source");
        PackPlanTest.mod(source, "server-admin", "admin", "server", "");
        PackPlanTest.mod(source, "proxy_server-gate", "gate", "*", "");
        PackPlanTest.mod(source, "hud", "hud", "client", "");
        PackPlanTest.mod(source, "engine", "engine", "server", "");
        PackPlanTest.mod(source, "server-share", "share", "*", "");
        Files.createDirectories(source.resolve("config/admin/empty"));
        for (String name : List.of("admin-panel.json","gate.toml","hud.json","engine.json","shared.json")) {
            Files.writeString(source.resolve("config/" + name), name);
        }
        var store = publishing(source, """
                {"modRoles":{"share":["server","client"]},"pathRoles":{"config/shared.json":["server_client"]}}
                """);
        var snapshot = store.buildSnapshot();
        Set<String> all = snapshot.manifest().files().keySet();
        assertTrue(snapshot.manifest().emptyDirectories().isEmpty());
        for (String secret : List.of("mods/server-admin.jar","mods/proxy_server-gate.jar",
                "config/admin-panel.json","config/gate.toml")) {
            assertFalse(all.contains(secret), secret);
            assertThrows(IOException.class, () -> store.readAllBytes(snapshot, secret));
        }
        assertEquals(Set.of("mods/engine.jar", "config/engine.json", "config/shared.json"),
                snapshot.view(PRIMARY_CLIENT).files().keySet());
        assertEquals(Set.of("mods/hud.jar", "mods/server-share.jar", "config/hud.json"),
                snapshot.view(SECONDARY_CLIENT).files().keySet());
        Path mirror = temp.resolve("mirror");
        for (String file : all) {
            Files.createDirectories(mirror.resolve(file).getParent());
            Files.write(mirror.resolve(file), store.readAllBytes(snapshot, file));
        }
        var relay = new EnvironmentSnapshotStore(mirror, temp.resolve("mirror-repo"), List.of());
        var mirrored = relay.buildSnapshot();
        assertEquals(snapshot.snapshotId(), mirrored.snapshotId());
        var restored = relay.loadSnapshots().get(snapshot.snapshotId());
        for (var target : List.of(PRIMARY_CLIENT, SECONDARY_CLIENT)) {
            assertEquals(snapshot.view(target).globalHash(), mirrored.view(target).globalHash());
            assertEquals(snapshot.view(target).globalHash(), restored.view(target).globalHash());
        }
    }

    @Test void roleOnlyEditChangesIdentityAndNewPolicyNeverRestoresEarlierPermissions() throws Exception {
        Path source = temp.resolve("source");
        Files.createDirectories(source.resolve("config"));
        Files.writeString(source.resolve("config/value"), "same");
        var first = publishing(source, "{\"pathRoles\":{\"config/value\":[\"client\"]}}").buildSnapshot();
        var store = publishing(source, "{\"pathRoles\":{\"config/value\":[\"server_client\"]}}");
        assertFalse(store.loadSnapshots().containsKey(first.snapshotId()));
        var second = store.buildSnapshot();
        assertNotEquals(first.snapshotId(), second.snapshotId());
        assertTrue(first.view(PRIMARY_CLIENT).files().isEmpty());
        assertTrue(second.view(SECONDARY_CLIENT).files().isEmpty());
    }

    @Test void failedNewRequirementDoesNotChangeOldPublishedBytesOrAllowReservedPaths() throws Exception {
        Path source = temp.resolve("source");
        PackPlanTest.mod(source, "shared", "shared", "*", "");
        var store = publishing(source, "{}");
        var stable = store.buildSnapshot();
        PackPlanTest.mod(source, "client-new", "newmod", "client", ",\"depends\":{\"absent\":\"*\"}");
        assertThrows(IOException.class, store::buildSnapshot);
        assertArrayEquals(Files.readAllBytes(source.resolve("mods/shared.jar")),store.readAllBytes(stable, "mods/shared.jar"));
        Files.delete(source.resolve("mods/client-new.jar"));
        Files.writeString(source.resolve(EnvironmentRouting.INDEX), "{}");
        assertThrows(IOException.class, store::buildSnapshot);
    }

    @Test void runtimeChecksActualNestedVersionAndHashWhenTheOwnerPinsIt() throws Exception {
        var source = temp.resolve("pins");
        var child = PackPlanTest.jar("codec", "1.0.0", "*", "", null);
        Files.write(Files.createDirectories(source.resolve("mods")).resolve("common.jar"),
                PackPlanTest.jar("common", "1", "*", ",\"depends\":{\"codec\":\"*\"}", child));
        var store = publishing(source, "{\"lockstepMods\":[\"codec\"]}");
        var snap = store.buildSnapshot();
        var client = snap.view(SECONDARY_CLIENT);
        assertTrue(client.files().containsKey(EnvironmentRouting.LOCKS));
        Files.write(source.resolve(EnvironmentRouting.LOCKS), store.readAllBytes(snap, EnvironmentRouting.LOCKS));
        var top = new ClientEnvironmentCompatibility.LoadedMod("common","1","*",
                client.files().get("mods/common.jar").sha256());
        var good = new ClientEnvironmentCompatibility.LoadedMod("codec","1.0.0","*",
                imsng.player_to_player.util.Sha256.hex(child),true);
        var bad = new ClientEnvironmentCompatibility.LoadedMod("codec","1.0.0","*","b".repeat(64),true);
        for (String side : List.of("client","server")) {
            assertTrue(ClientEnvironmentCompatibility.check(source,client,Map.of("common", top,"codec", good), side).isEmpty());
            assertFalse(ClientEnvironmentCompatibility.check(source,client,Map.of("common", top,"codec", bad), side).isEmpty());
            assertFalse(ClientEnvironmentCompatibility.check(source,client,Map.of("common", top), side).isEmpty());
        }
    }
}
