package imsng.player_to_player.env;

import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.env.pack.PackPlanTest;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static imsng.player_to_player.env.ModPrefixResolver.Target.*;
import static org.junit.jupiter.api.Assertions.*;

class HostEnvironmentTest {
    @TempDir Path root;
    private P2PPaths paths;

    @BeforeEach void pack() throws Exception {
        paths = new P2PPaths(root);
        Files.createDirectories(paths.root());
        PackPlanTest.mod(root,"server-panel","panel","server","");
        PackPlanTest.mod(root,"proxy_server-gate","gate","server","");
        PackPlanTest.mod(root,"server_client-sim","sim","server","");
        PackPlanTest.mod(root,"client-extra","extra","*","");
        PackPlanTest.mod(root,"base","base","*","");
    }

    @Test void effectivePolicyMatchesFreshAndExistingServerConfigWithoutEditingIt() throws Exception {
        var fresh = HostEnvironment.inspect(root, "0.19.3", false);
        assertEquals("base=UNKNOWN", fresh.simulationReason());
        assertFalse(Files.exists(paths.globalConfig()));
        var report = JsonUtil.parseObject(Files.readString(paths.environmentReport()));
        var modules = report.getAsJsonObject("simulation").getAsJsonObject("modules");
        assertEquals(Set.of("base", "sim"), modules.keySet());
        Files.writeString(paths.globalConfig(), "{\"mode\":\"server\"}");
        assertEquals("", HostEnvironment.inspect(root, "0.19.3", false).simulationReason());
        Files.writeString(paths.globalConfig(), "{\"mode\":\"server\",\"singleComputeGroup\":true}");
        assertEquals("configured", HostEnvironment.inspect(root, "0.19.3", false).simulationReason());
    }

    @Test void serverReportShowsDeviceBindingsEvenWhenAutomaticFallbackIsActive() throws Exception {
        Files.writeString(paths.environmentRules(), """
                {"simulationNetworks":{"lab:relay":{"lab:reader":["Channel.Number"],"lab:writer":["Freq"]}}}
                """);
        HostEnvironment.inspect(root, "0.19.3", false);
        var report = JsonUtil.parseObject(Files.readString(paths.environmentReport()));
        var families = report.getAsJsonObject("simulationNetworks");
        assertNotNull(families);
        assertEquals("Channel.Number", families.getAsJsonObject("lab:relay").getAsJsonArray("lab:reader")
                .get(0).getAsString());
    }

    @Test void separateImmutableDirectoriesArePreparedWithoutTouchingSource() throws Exception {
        var env = HostEnvironment.inspect(root, "0.19.3", true);
        assertEquals(SERVER,env.role());
        var expected = Map.of(SERVER, "server-panel.jar", PROXY_SERVER, "proxy_server-gate.jar",
                PRIMARY_CLIENT, "server_client-sim.jar", SECONDARY_CLIENT, "client-extra.jar");
        for (var pair : expected.entrySet()) {
            Path dir = env.install(pair.getKey());
            assertTrue(dir.startsWith(paths.root()));
            try (var files = Files.list(dir)) {
                assertEquals(Set.of("base.jar",pair.getValue()),new HashSet<>(
                        files.map(p -> p.getFileName().toString()).toList()));
            }
            assertEquals(dir, env.install(pair.getKey()));
        }
        Path former = env.install(SERVER);
        var local = Files.writeString(former.resolve("unexpected.txt"),"private edit");
        assertThrows(IOException.class, () -> env.install(SERVER));
        assertTrue(Files.exists(local));
        assertFalse(Files.exists(paths.globalConfig()));
        Files.writeString(paths.globalConfig(),"{\"mode\":\"proxy_server\"}");
        assertEquals(PROXY_SERVER, HostEnvironment.inspect(root,"0.19.3",false).role());
        try (var source = Files.list(root.resolve("mods"))) { assertEquals(5,source.count()); }
    }

    @Test void oldPlanNeverCopiesAChangedJarAndNewPlanDetectsWrongLoadedSet() throws Exception {
        var env = HostEnvironment.inspect(root,"0.19.3",false);
        PackPlanTest.mod(root,"base","different","*","");
        assertThrows(IOException.class, () -> env.install(SERVER));
        var fresh = HostEnvironment.inspect(root,"0.19.3",false);
        var actual = new HashMap<String, ClientEnvironmentCompatibility.LoadedMod>();
        var panel = new ClientEnvironmentCompatibility.LoadedMod("panel","1.0.0","server",
                Sha256.hexOfFile(root.resolve("mods/server-panel.jar")));
        actual.put("panel",panel);
        assertThrows(IOException.class, () -> fresh.verify(actual));
        actual.put("different",new ClientEnvironmentCompatibility.LoadedMod("different","1.0.0","*",
                Sha256.hexOfFile(root.resolve("mods/base.jar"))));
        fresh.verify(actual);
        actual.put("sim",new ClientEnvironmentCompatibility.LoadedMod("sim","1.0.0","server","b".repeat(64)));
        assertThrows(IOException.class, () -> fresh.verify(actual));
    }

    @Test void rolesHaveStableDisplayOrderAndCannotFollowACallersMutableSet() {
        var input = new LinkedHashSet<>(List.of(SECONDARY_CLIENT, SERVER, PROXY_SERVER, PRIMARY_CLIENT));
        var artifact = new imsng.player_to_player.env.pack.PackPlan.Artifact("test", "1", "*", "", input, "");
        assertEquals(List.of(SERVER, PROXY_SERVER, PRIMARY_CLIENT, SECONDARY_CLIENT), List.copyOf(artifact.roles()));
        input.clear();
        assertEquals(4, artifact.roles().size());
        assertThrows(UnsupportedOperationException.class, artifact.roles()::clear);
    }

    @Test void physicalClientPrefixSuggestionsAreVerifiedTogetherAndNeverAppliedByTheCheck() throws Exception {
        PackPlanTest.mod(root, "server-tools", "tools", "client", "");
        PackPlanTest.mod(root, "proxy_server-server_client-overlay", "overlay", "client",
                ",\"depends\":{\"tools\":\"*\"}");
        var failure = assertThrows(IOException.class, () -> HostEnvironment.inspect(root, "0.19.3", false));
        var report = JsonUtil.parseObject(Files.readString(paths.environmentReport()));
        assertEquals(2, report.getAsJsonArray("errors").size());
        assertTrue(failure.getMessage().contains("suggestedRules"));
        var patch = report.getAsJsonObject("suggestedRules");
        assertEquals(Set.of("tools@1.0.0", "overlay@1.0.0"), patch.getAsJsonObject("modRoles").keySet());
        assertFalse(Files.exists(paths.environmentRules()));
        assertFalse(Files.exists(paths.globalConfig()));
        assertTrue(report.getAsJsonObject("artifacts").getAsJsonObject("mods/server-tools.jar")
                .getAsJsonArray("roles").isEmpty());
        Files.writeString(paths.environmentRules(), patch.toString());
        var verified = HostEnvironment.inspect(root, "0.19.3", false);
        assertEquals(Set.of(SECONDARY_CLIENT), verified.plan().roles("mods/server-tools.jar"));
        assertEquals(Set.of(SECONDARY_CLIENT), verified.plan().roles("mods/proxy_server-server_client-overlay.jar"));
        assertFalse(JsonUtil.parseObject(Files.readString(paths.environmentReport())).has("suggestedRules"));
    }

    @Test void privateExcludedIncompleteOrAmbiguousRolesNeverProduceAPublicationSuggestion() throws Exception {
        PackPlanTest.mod(root, "server-tool", "tool", "client", "");
        for (var raw : List.of("""
                {"modRoles":{"tool":["server"]}}
                """, """
                {"modRoles":{"tool@0.5":["server"]}}
                """, """
                {"pathRoles":{"mods/server-tool.jar":["server"]}}
                """)) {
            Files.writeString(paths.environmentRules(), raw);
            noSuggestion();
            assertEquals(raw, Files.readString(paths.environmentRules()));
        }
        Files.writeString(paths.environmentRules(), "{}");
        Files.writeString(paths.globalConfig(), """
                {"mode":"server","nonEnvironmentPaths":["mods/server-tool.jar"]}
                """);
        noSuggestion();
        Files.writeString(paths.globalConfig(), "{\"mode\":\"server\"}");
        PackPlanTest.mod(root, "server-tool", "tool", "client", ",\"depends\":{\"missing\":\"*\"}");
        noSuggestion();
        PackPlanTest.mod(root, "server-tool", "tool", "client", "");
        PackPlanTest.mod(root, "client-private", "private", "server", "");
        noSuggestion();
    }

    @Test void duplicateVersionsAreNeverResolvedByGuessingOnePrefix() throws Exception {
        PackPlanTest.mod(root, "server-map", "minimap", "client", "");
        PackPlanTest.mod(root, "client-map", "minimap", "client", "");
        noSuggestion();
    }

    private void noSuggestion() {
        assertThrows(IOException.class, () -> HostEnvironment.inspect(root, "0.19.3", false));
        assertDoesNotThrow(() -> {
            var report = JsonUtil.parseObject(Files.readString(paths.environmentReport()));
            assertFalse(report.has("suggestedRules"), report.toString());
        });
    }

    @Test void offlineReportListsMissingDependenciesBeforeAnyInstallation() throws Exception {
        PackPlanTest.mod(root,"server_client-machine","machine","server",",\"depends\":{\"panel\":\"*\"}");
        assertThrows(IOException.class,() -> HostEnvironment.inspect(root,"0.19.3",false));
        String report = Files.readString(paths.environmentReport());
        assertTrue(report.contains("machine"));
        assertTrue(report.contains("PRIMARY_CLIENT"));
        assertTrue(report.contains("panel"));
        Files.writeString(paths.globalConfig(),"{\"mode\":\"client\"}");
        assertThrows(IOException.class, () -> HostEnvironment.inspect(root,"0.19.3",false));
        assertEquals("client", JsonUtil.parseObject(Files.readString(paths.globalConfig())).get("mode").getAsString());
    }

    @Test void filePreviewUsesTheRealSavePathAndDoesNotPublishOrPrintSensitiveContents() throws Exception {
        Files.writeString(root.resolve("server.properties"),"level-name=maps/alternate\n");
        Files.writeString(Files.createDirectories(root.resolve("maps/alternate/region")).resolve("test.mca"),"region");
        Files.writeString(Files.createDirectories(root.resolve("maps/alternate/serverconfig")).resolve("panel.json"),"{}");
        var credential = UUID.randomUUID().toString();
        var settings = Files.createDirectories(root.resolve("config")).resolve("example.toml");
        Files.writeString(settings,"password='"+credential+"'");
        Files.writeString(root.resolve("config/sim.json"),"{}");
        var host = HostEnvironment.inspect(root,"0.19.3", false);
        assertThrows(IOException.class,host::preview);
        var report = Files.readString(paths.environmentFilesReport());
        assertFalse(report.contains(credential));
        assertFalse(report.contains("test.mca"));
        assertTrue(report.contains("config/example.toml"));
        Files.writeString(paths.environmentRules(),"""
                {"pathRoles":{"config/example.toml":["server"]}}
                """);
        HostEnvironment.inspect(root,"0.19.3",false).preview();
        var audited = JsonUtil.parseObject(Files.readString(paths.environmentFilesReport()));
        assertEquals(0,audited.getAsJsonArray("blocked").size());
        var files = audited.getAsJsonObject("files");
        assertEquals("[\"SERVER\"]",files.get("config/example.toml").toString());
        assertEquals("[\"PRIMARY_CLIENT\"]",files.get("config/sim.json").toString());
        assertEquals("[\"SERVER\"]",files.get("maps/alternate/serverconfig/panel.json").toString());
        assertFalse(Files.exists(paths.environmentSnapshotsDir()));
    }

    @Test void launchCommandUsesAnExplicitModsDirectoryAndNoInheritedExtraJars() throws Exception {
        var folder = root.resolve("角色 目录");
        var cmd = EnvironmentCommand.command(Path.of("java"), Path.of("fabric-server-launch.jar"),folder,
                List.of("-Dfabric.modsFolder=old","-Dfabric.addMods=other","-Xmx3G","-javaagent:example.jar",
                        "-Dp2p.bindAddress=localhost","-Djava.awt.headless=true"),
                List.of("nogui","--world","my world"));
        assertEquals(List.of("java","-Xmx3G","-Dp2p.bindAddress=localhost","-Djava.awt.headless=true",
                "-Dfabric.modsFolder="+folder.toAbsolutePath(),"-jar",
                "fabric-server-launch.jar","nogui","--world","my world"),cmd);
    }
}
