package imsng.player_to_player.env.pack;

import imsng.player_to_player.env.EnvironmentPathPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import static imsng.player_to_player.env.ModPrefixResolver.Target.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只解析合成元数据，不执行被检查模组的代码。 */
public class PackPlanTest {
    @TempDir Path root;

    @Test void worldDataUsesItsOwnNamespaceAndUnclaimedPlayerFilesArePrivate() throws Exception {
        mod(root, "server-panel", "panel", "server", "");
        mod(root, "server_client-factory", "factory", "server", "");
        var plan = plan("{}");
        String player = "world/player-mod-data/" + UUID.randomUUID() + "/vanish.json";
        assertFalse(plan.roles(player).contains(PRIMARY_CLIENT));
        assertFalse(plan.roles(player).contains(SECONDARY_CLIENT));
        String custom = "world/other-addon/profiles/" + UUID.randomUUID() + "/state.nbt";
        assertFalse(plan.roles(custom).contains(PRIMARY_CLIENT));
        assertFalse(plan.roles("world/data/profiles/" + UUID.randomUUID() + ".json").contains(SECONDARY_CLIENT));
        assertTrue(plan.roles("world/datapacks/example/data/test/" + UUID.randomUUID() + ".json")
                .contains(PRIMARY_CLIENT), "不能对数据包资源误套玩家目录规则");
        assertEquals(Set.of(SERVER), plan.roles("world/DIM-1/data/panel.dat"));
        assertEquals(Set.of(PRIMARY_CLIENT), plan.roles("world/dimensions/mod/moon/data/factory.dat"));
        assertFalse(plan("{\"shareUnknownConfigs\":false}").roles("world/data/data.dat").contains(PRIMARY_CLIENT));
        var explicit = plan("{\"pathRoles\":{\"world/player-mod-data\":[\"server_client\"]}}");
        assertEquals(Set.of(PRIMARY_CLIENT), explicit.roles(player));
        var scoped = plan("{\"pathRoles\":{\"world/other-addon/profiles\":[\"server_client\"]}}");
        assertEquals(Set.of(PRIMARY_CLIENT), scoped.roles(custom));
    }

    @Test void scheduledTickOrderInjectionDeclaresItsLithiumConflictInTheShippedDescriptor() throws Exception {
        // 使用处理完版本替换的成品资源，确保所有物理端都能在 Mixin 应用前读取声明。
        try (var input = getClass().getResourceAsStream("/fabric.mod.json")) {
            assertNotNull(input);
            var json = imsng.player_to_player.util.JsonUtil.parseObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("player_to_player", json.get("id").getAsString());
            assertTrue(json.has("custom"));
            var disabled = json.getAsJsonObject("custom").getAsJsonObject("lithium:options");
            assertEquals(Set.of("mixin.world.tick_scheduler"), disabled.keySet());
            assertFalse(disabled.get("mixin.world.tick_scheduler").getAsBoolean());
        }
    }

    @Test void distributedWorldDeclaresOnlyConflictingC2meOverrides() throws Exception {
        // C2ME 在加载 Mixin 时从各模组描述中读取字符串数组。一个选项覆盖区块读入，
        // 另一个覆盖保存。无刻视距的独立票据会阻止分离，强制结束 JVM 会打断退出包发布。
        // 旧主已交权时，线程化世代的取消钩子会不断重试已退休的加载，导致旧服无法排空。
        // 其他优化仍由服主和 C2ME 自行管理。
        try (var input = getClass().getResourceAsStream("/fabric.mod.json")) {
            assertNotNull(input);
            var json = imsng.player_to_player.util.JsonUtil.parseObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            var conflicts = json.getAsJsonObject("custom").getAsJsonArray("c2me:incompatibleConfig");
            assertNotNull(conflicts);
            var names = new HashSet<String>();
            for (var entry : conflicts) names.add(entry.getAsString());
            assertEquals(Set.of("ioSystem.async", "ioSystem.gcFreeChunkSerializer",
                    "noTickViewDistance.enabled", "fixes.disableLoggingShutdownHook", "threadedWorldGen.enabled"), names);
        }
    }

    public static byte[] jar(String id, String version, String side, String extra, byte[] nested) throws IOException {
        var data = new ByteArrayOutputStream();
        try (var out = new JarOutputStream(data)) {
            String desc = "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"" + version
                    + "\",\"environment\":\"" + side + "\"" + extra
                    + (nested == null ? "" : ",\"jars\":[{\"file\":\"META-INF/jars/lib.jar\"}]") + "}";
            out.putNextEntry(new JarEntry("fabric.mod.json"));
            out.write(desc.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            if (nested != null) {
                out.putNextEntry(new JarEntry("META-INF/jars/lib.jar"));
                out.write(nested);
                out.closeEntry();
            }
        }
        return data.toByteArray();
    }

    public static void mod(Path root, String name, String id, String side, String extra) throws IOException {
        Files.write(Files.createDirectories(root.resolve("mods")).resolve(name + ".jar"),
                jar(id, "1.0.0", side, extra, null));
    }

    PackPlan plan(String rules) throws IOException {
        return PackPlan.inspect(root, PackRules.parse(rules), EnvironmentPathPolicy.create(List.of()), Set.of());
    }

    @Test void noCodeNetworkKeyPathsAreExplicitBoundedAndFreeOfAmbiguity() throws Exception {
        String valid = """
                {"simulationNetworks":{"test:grid":{"test:relay":["Config.Owner","Frequency"]}}}
                """;
        assertDoesNotThrow(() -> PackRules.parse(valid));
        for (var malformed : List.of(valid.replace("test:grid", "frequency"),
                valid.replace("test:relay", "test:Relay"), valid.replace("Frequency", "Config.Owner"),
                valid.replace("Config.Owner", "Config..Owner"), valid.replace("Config.Owner", "Owner[*]"),
                valid.replace("Config.Owner", "a.b.c.d.e.f.g.h.i"),
                valid.replace("[\"Config.Owner\",\"Frequency\"]", "[]"),
                valid.replace("[\"Config.Owner\",\"Frequency\"]", "[101]"),
                valid.replace("[\"Config.Owner\",\"Frequency\"]", "[\"a\"],\"test:relay\":[\"b\"]"))) {
            assertThrows(IOException.class, () -> PackRules.parse(malformed), malformed);
        }
    }

    @Test void unknownWorkersDefaultToOneHostOnlyOnNewCenters() throws Exception {
        var fresh = root.resolve("new.json");
        var server = imsng.player_to_player.core.NodeMode.SERVER;
        imsng.player_to_player.config.GlobalConfig.loadOrCreate(fresh, server);
        assertTrue(imsng.player_to_player.util.JsonUtil.parseObject(Files.readString(fresh))
                .get("automaticCompatibility").getAsBoolean(), "新建中心默认对未知计算模组保守运行");
        var previous = Files.writeString(root.resolve("existing.json"), "{\"mode\":\"server\",\"singleComputeGroup\":false}");
        imsng.player_to_player.config.GlobalConfig.loadOrCreate(previous, server);
        assertFalse(imsng.player_to_player.util.JsonUtil.parseObject(Files.readString(previous))
                .get("automaticCompatibility").getAsBoolean(), "老中心保持现有分组策略，允许显式启用");
    }

    @Test void declarationsArePinnedToTheExactJarAndRejectAmbiguousRules() throws Exception {
        mod(root, "engine", "machines", "server", "");
        String key = "machines@" + plan("{}").artifacts().get("mods/engine.jar").sha256();
        String approved = "{\"simulationScopes\":{\"" + key + "\":\"chunk\"}}";
        assertDoesNotThrow(() -> plan(approved).requireValid());
        for (String bad : List.of(approved.replace(key, "machines"), approved.replace(key, "machines@1.0.0"),
                approved.replace("chunk", "global-ish"), approved.replace("\"chunk\"", "true"),
                approved.replace("\"chunk\"", "\"chunk\",\"" + key + "\":\"single\"")))
            assertThrows(IOException.class, () -> PackRules.parse(bad));
    }

    @Test void onlyTheWorkerProfileCanRequireSingleOrSharedSimulation() throws Exception {
        mod(root, "server-console", "management", "server", "");
        mod(root, "client-hud", "render", "client", "");
        mod(root, "proxy_server-bridge", "bridge", "server", "");
        mod(root, "api", "fabric-api", "*", "");
        mod(root, "self", "player_to_player", "*", "");
        mod(root, "server_client-machines", "machines", "server", scope("chunk"));
        assertEquals("", plan("{}").simulation().restriction(true, false));
        mod(root, "score", "score", "*", scope("shared"));
        var shared = plan("{}").simulation();
        assertEquals("score=SHARED", shared.restriction(true, false));
        assertEquals("", shared.restriction(true, true));
        mod(root, "logic", "logic", "server", "");
        var unknown = plan("{}");
        assertEquals("logic=UNKNOWN", unknown.simulation().restriction(true, true));
        assertEquals("", unknown.simulation().restriction(false, true));
        String rule = "{\"simulationScopes\":{\"logic@" + unknown.artifacts().get("mods/logic.jar").sha256()
                + "\":\"chunk\"}}";
        assertEquals("", plan(rule).simulation().restriction(true, true));
        mod(root, "logic", "logic", "server", ",\"description\":\"updated without a version bump\"");
        assertEquals("logic=HASH_CHANGED", plan(rule).simulation().restriction(true, true));
        mod(root, "logic", "logic", "server", scope("chunk"));
        assertEquals("logic=HASH_CHANGED", plan(rule).simulation().restriction(false, true));
    }

    @Test void nestedSingleWriterCannotBeWeakenedEvenByAnApprovedRoot() throws Exception {
        Files.write(Files.createDirectories(root.resolve("mods")).resolve("parent.jar"),
                jar("parent", "1.0", "server", scope("chunk"), jar("storage", "1.0", "*", scope("single"), null)));
        var profile = plan("{}").simulation();
        assertEquals("storage=SINGLE", profile.restriction(false, true));
        mod(root, "typo", "typo", "server", scope("typo"));
        assertThrows(IOException.class, () -> plan("{}"));
    }

    private static String scope(String value) {
        return ",\"custom\":{\"player_to_player:simulation\":\"" + value + "\"}";
    }

    @Test void reportExplainsWhichResolvedModulesBlockUnattendedWorldTicks() throws Exception {
        mod(root, "shared", "common_mod", "*", "");
        mod(root, "client-hud", "view_only", "client", "");
        mod(root, "proxy_server-proxy", "relay_only", "server", "");
        assertTrue(plan("{}").canSimulateAtCenter());
        assertFalse(plan("{}").warnings().toString().contains("无人接管"));
        mod(root, "server-host", "center_admin", "server", "");
        Files.write(root.resolve("mods/server_client-tech.jar"), jar("tech", "1.0", "server", "",
                jar("extra_machines", "2.0", "server", "", null)));
        var split = plan("{}");
        split.requireValid();
        assertFalse(split.canSimulateAtCenter());
        String hint = split.warnings().stream().filter(row -> row.contains("无人接管")).findFirst().orElse("");
        for (String expected : List.of("center_admin", "tech", "extra_machines")) assertTrue(hint.contains(expected), hint);
        for (String excluded : List.of("view_only", "relay_only", "common_mod")) assertFalse(hint.contains(excluded), hint);
    }

    @Test void metadataAndExplicitRulesNeverSilentlyWidenAPrefix() throws Exception {
        mod(root, "map", "map_ui", "client", "");
        mod(root, "logic", "logic", "server", "");
        mod(root, "server-admin", "admin", "*", "");
        mod(root, "client-server_client-shared", "shared", "*", "");
        mod(root, "proxy_server-only", "only", "server", "");
        var plan = plan("{}");
        plan.requireValid();
        assertEquals(Set.of(SECONDARY_CLIENT), plan.roles("mods/map.jar"));
        assertEquals(Set.of(SERVER, PROXY_SERVER, PRIMARY_CLIENT), plan.roles("mods/logic.jar"));
        assertEquals(Set.of(SERVER), plan.roles("mods/server-admin.jar"));
        assertEquals(Set.of(PRIMARY_CLIENT, SECONDARY_CLIENT), plan.roles("mods/client-server_client-shared.jar"));
        assertEquals(Set.of(PROXY_SERVER), plan.roles("mods/proxy_server-only.jar"));
        var changed = plan("""
                {"modRoles":{"admin":["server","server_client"],"admin@1.0.0":["proxy_server"]}}
                """);
        changed.requireValid();
        assertEquals(Set.of(PROXY_SERVER), changed.roles("mods/server-admin.jar"));
    }

    @Test void invalidPhysicalRoleDuplicateAndMissingDependencyPreventPublication() throws Exception {
        mod(root, "server-lib", "power", "server", "");
        mod(root, "server_client-engine", "engine", "server", ",\"depends\":{\"power\":\"*\"}");
        mod(root, "server_client-screen", "screen", "client", "");
        mod(root, "client-a", "duplicate", "client", "");
        mod(root, "client-b", "duplicate", "client", "");
        var plan = plan("{}");
        assertThrows(IOException.class, plan::requireValid);
        var errors = plan.errors().toString();
        for (var word : List.of("engine","power","PRIMARY_CLIENT","screen","duplicate"))
            assertTrue(errors.contains(word), errors);
        assertFalse(plan.roles("mods/server-lib.jar").contains(PRIMARY_CLIENT));
    }

    @Test void alternativesVersionPredicatesAliasesAndNestedDependencies() throws Exception {
        var child = jar("support", "1.5.0", "*", ",\"provides\":[\"api_alias\"]", null);
        var nested = jar("bridge", "2.0.0", "*", ",\"depends\":{\"support\":\"^1.0.0\"}", child);
        Files.write(Files.createDirectories(root.resolve("mods")).resolve("game.jar"),
                jar("game", "1.0.0", "*", """
                ,"depends":{"api_alias":["<1","~1.5.0"],"bridge":">=2","minecraft":"~1.20.4","java":">=17","fabricloader":">=0.19.3"},
                "recommends":{"maybe":"*"}
                """, nested));
        var ok = plan("{}");
        ok.requireValid();
        assertTrue(ok.warnings().toString().contains("maybe"));
        mod(root, "client-extra", "extra", "client", ",\"breaks\":{\"support\":\">=1\"}");
        assertTrue(plan("{}").errors().toString().contains("support"));
    }

    @Test void sharedVersionAcrossDifferentJarInJarSelections() throws Exception {
        var mods = Files.createDirectories(root.resolve("mods"));
        Files.write(mods.resolve("common.jar"), jar("common", "1", "*", ",\"depends\":{\"codec\":\"*\"}",
                jar("codec", "1.0.0", "*", "", null)));
        Files.write(mods.resolve("server_client-extra.jar"), jar("extra", "1", "server",
                ",\"depends\":{\"codec\":\">=2\"}", jar("codec", "2.0.0", "*", "", null)));
        var normal = plan("{}");
        normal.requireValid();
        assertTrue(normal.warnings().toString().contains("codec"));
        assertTrue(plan("{\"lockstepMods\":[\"codec\"]}").errors().toString().contains("codec"));
    }

    @Test void checksPlatformVersions() throws Exception {
        mod(root, "common", "common", "*", ",\"depends\":{\"minecraft\":\">=1.21\",\"java\":\">=999\"}");
        var errors = plan("{}").errors().toString();
        assertTrue(errors.contains("minecraft"));
        assertTrue(errors.contains("java"));
    }

    @Test void loaderProvidedNestedLibrariesDoNotRequireDuplicationInTheGameModsFolder() throws Exception {
        mod(root,"logic","logic","*",",\"depends\":{\"mixinextras\":\">=0.5\"}");
        var result = plan("{}");
        result.requireValid();
        assertEquals(1, result.artifacts().size());
        mod(root,"future","future","*",",\"depends\":{\"mixinextras\":\">=999\"}");
        assertTrue(plan("{}").errors().toString().contains("mixinextras"));
    }

    @Test void fileRoleCanNarrowButNeverBroadenAnExplicitModRole() throws Exception {
        mod(root,"sample","sample","*","");
        mod(root,"server-admin","admin","*","");
        var plan = plan("""
                {"pathRoles":{"mods/sample.jar":["server"],"mods/server-admin.jar":["client"]}}
                """);
        assertEquals(Set.of(SERVER), plan.roles("mods/sample.jar"));
        assertFalse(plan.roles("mods/server-admin.jar").contains(SECONDARY_CLIENT));
        assertThrows(IOException.class,plan::requireValid);
    }

    @Test void finalRenderValidationUsesTheInstalledListNotASecondPrefixFilter() throws Exception {
        mod(root,"client-local-hud","hud","client",",\"depends\":{\"ui_lib\":\">=1\"}");
        var files = new TreeMap<String,Path>();
        files.put("mods/client-local-hud.jar",root.resolve("mods/client-local-hud.jar"));
        var missing = assertThrows(IOException.class, () -> PackPlan.validateRenderFiles(files,"0.19.3"));
        assertTrue(missing.getMessage().contains("ui_lib"));
        // modRoles 可以把文件名带 server- 的通用库明确分配给渲染端。
        mod(root,"server-library","ui_lib","*","");
        files.put("mods/server-library.jar",root.resolve("mods/server-library.jar"));
        PackPlan.validateRenderFiles(files,"0.19.3");
    }

    @Test void versionOrPrefixTypoNeverSilentlySharesAnAdminMod() throws Exception {
        mod(root,"panel","admin","*","");
        var unmatched = plan("{\"modRoles\":{\"admin@0.9\":[\"server\"]}}");
        assertThrows(IOException.class, unmatched::requireValid);
        assertFalse(unmatched.roles("mods/panel.jar").contains(PRIMARY_CLIENT));
        mod(root,"Server-wrong","wrong","*","");
        assertThrows(IOException.class, () -> plan("{}").requireValid());
        var overridden = plan("{\"modRoles\":{\"wrong\":[\"server\"],\"admin\":[\"proxy_server\"]}}");
        overridden.requireValid();
        assertEquals(Set.of(PROXY_SERVER),overridden.roles("mods/panel.jar"));
    }

    @Test void startupAndSideScriptsAndRetiredConfigRespectTheDeclaredOwner() throws Exception {
        var result = plan("{\"modRoles\":{\"retired\":[\"server\"]}}");
        assertFalse(result.roles("config/retired.toml").contains(PRIMARY_CLIENT));
        assertTrue(result.roles("kubejs/server_scripts/a.js").contains(PRIMARY_CLIENT));
        assertFalse(result.roles("kubejs/server_scripts/a.js").contains(SECONDARY_CLIENT));
        assertEquals(Set.of(SECONDARY_CLIENT),result.roles("kubejs/client_scripts/a.js"));
        assertEquals(EnumSet.allOf(imsng.player_to_player.env.ModPrefixResolver.Target.class),
                result.roles("kubejs/startup_scripts/a.js"));
    }

    @Test void matchingConfigOwnersAndNarrowerPermissions() throws Exception {
        mod(root, "server-panel", "admin_panel", "*", "");
        mod(root, "client-hud", "hud", "client", "");
        mod(root, "server_client-sim", "sim", "server", "");
        var plan = plan("""
                {"pathRoles":{"config/tools":["server_client"],"config/tools/local":[]},
                 "pathOwners":{"Example/progress":"sim"},"shareUnknownConfigs":false}
                """);
        plan.requireValid();
        assertEquals(Set.of(SERVER), plan.roles("config/admin-panel.json"));
        assertEquals(Set.of(SERVER), plan.roles("CONFIG/admin_panel/state.yaml"));
        assertEquals(Set.of(SERVER), plan.roles("config/panel.toml"));
        assertEquals(Set.of(SECONDARY_CLIENT), plan.roles("config/hud-client.json5"));
        assertEquals(Set.of(PRIMARY_CLIENT), plan.roles("config/tools/public.yml"));
        assertFalse(plan.roles("config/tools/local/secret.toml").contains(PRIMARY_CLIENT));
        assertEquals(Set.of(PRIMARY_CLIENT), plan.roles("Example/progress/data.json"));
        assertFalse(plan.roles("config/unknown.toml").contains(PRIMARY_CLIENT));
        assertFalse(plan.roles("config/tools2/other.yml").contains(PRIMARY_CLIENT));
    }

    @Test void exclusionsOverrideRolesAndEnabledPacksRequireWorker() throws Exception {
        mod(root, "example", "example", "*", "");
        var plan = PackPlan.inspect(root,
                PackRules.parse("{\"modRoles\":{\"example\":[\"server\",\"server_client\"]}}"),
                EnvironmentPathPolicy.create(List.of("mods/example.jar", "config/never")), Set.of("example","vanilla"));
        assertFalse(plan.roles("mods/example.jar").contains(PRIMARY_CLIENT));
        assertFalse(plan.roles("config/example.toml").contains(PRIMARY_CLIENT));
        assertFalse(plan.roles("config/never").contains(SECONDARY_CLIENT));
        assertTrue(plan.errors().toString().contains("example"));
    }

    @Test void privateOwnersApplyToCustomWorldDataAndNestedRolePaths() throws Exception {
        mod(root, "server-panel", "admin_panel", "*", "");
        mod(root, "client-map", "hud", "client", "");
        var config = PackRules.parse("""
                {"pathRoles":{"Storage":["server"],"Storage/public":["server_client"]}}
                """);
        var plan = PackPlan.inspect(root, config, EnvironmentPathPolicy.create(
                EnvironmentPathPolicy.worldMetadataExclusions("saves/实际存档")), Set.of());
        for (String path : List.of("saves/实际存档/serverconfig/admin-panel.toml", "saves/实际存档/data/admin_panel.dat",
                "saves/实际存档/Panel/state.json", "admin_panel/runtime/settings.json", "mods/panel/lib.jar")) {
            assertFalse(plan.roles(path).contains(PRIMARY_CLIENT), path);
            assertFalse(plan.roles(path).contains(SECONDARY_CLIENT), path);
        }
        assertEquals(Set.of(PRIMARY_CLIENT), plan.roles("Storage/public/list.json"));
        assertEquals(Set.of(SERVER), plan.roles("Storage/private/data"));
        assertTrue(plan.roles("saves/实际存档/datapacks/panel/pack.mcmeta").contains(PRIMARY_CLIENT));
        assertFalse(plan.roles("config/hud.json").contains(PRIMARY_CLIENT));
    }

    @Test void invalidOrIncompleteCoreModRoleAndNamedPacksFailClosed() throws Exception {
        mod(root, "server-core", "player_to_player", "*", "");
        assertTrue(plan("{}").errors().toString().contains("player_to_player"));
        mod(root, "server-feature", "feature", "server", "");
        var check = PackPlan.inspect(root, PackRules.parse("""
                {"packOwners":{"custom_builtin":"feature"}}
                """), EnvironmentPathPolicy.create(List.of()), Set.of("custom_builtin"));
        assertTrue(check.errors().toString().contains("custom_builtin"));
    }

    @Test void malformedRulesAndMissingNestedFileFailClosed() throws Exception {
        for (String invalid : List.of("{\"modRole\":{}}", "{\"modRoles\":{\"id\":[\"worker\"]}}",
                "{\"pathRoles\":{\"../secret\":[\"client\"]}}", "{\"shareUnknownConfigs\":\"true\"}",
                "{\"pathOwners\":{\"config/a\":\"unknown\"},\"pathRoles\":{\"config/a\":[]}}",
                "{\"pathRoles\":{\"config\\\\p\":[]}}", "{\"modRoles\":{\"bad!\":[]}}")) {
            assertThrows(IOException.class, () -> PackRules.parse(invalid), invalid);
        }
        mod(root, "broken", "broken", "*", ",\"jars\":[{\"file\":\"no.jar\"}]");
        assertThrows(IOException.class, () -> plan("{}").requireValid());
    }
}
