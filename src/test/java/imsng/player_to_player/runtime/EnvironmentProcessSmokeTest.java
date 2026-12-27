package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.env.*;
import imsng.player_to_player.env.pack.PackPlanTest;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.util.JsonUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 正式 JAR 启动两个独立专用服，完整经过环境工具、Loader、控制预检、中转回源及双目录安装。
 * 只使用已有隔离测试服的启动器、公开依赖、API 与已有许可状态；不复制用户配置或存档。
 */
@EnabledIfSystemProperty(named = "p2p.host.productionEnvironment", matches = ".+")
class EnvironmentProcessSmokeTest {
    @TempDir Path root;
    private static final String HOST = InetAddress.getLoopbackAddress().getHostAddress();

    @Test void realHostsUseDistinctModSetsAndPublishOnlyTheApprovedPlayerUnion() throws Exception {
        int groups = Math.max(1, SyntheticModPack.requested().count() / 8);
        try (Host center = launch(false, 0, groups)) {
            int port = center.waitForPort("controlPort=(\\d+)");
            center.verify(groups, Set.of("base","content","admin","logiclib"));
            try (Host relay = launch(true, port, groups)) {
                int relayPort = relay.waitForPort("中转服务已启动，端口 (\\d+)");
                relay.verify(groups, Set.of("base","relay"));
                var connection = new ControlClient(HOST, port);
                try {
                    var link = connection.connect();
                    var query = new JsonObject();
                    query.addProperty("version", Protocol.VERSION);
                    var reply = link.request(ControlMessage.of(MessageType.ENV_PREFLIGHT,query)).get(20,TimeUnit.SECONDS);
                    var info = EnvironmentPreflightInfo.fromJson(reply.json());
                    assertTrue(info.ready(), "中心未完成快照");
                    // 暂存校验也会记录快照 ID，必须等事务提交且中转自己的快照管理器发布后再读目录。
                    relay.await("中转端上游环境快照已就绪: " + Pattern.quote(info.snapshotId()));
                    var cache = new P2PPaths(relay.game).proxyEnvDir();
                    assertFalse(Files.exists(cache.resolve("config/admin.json")));
                    assertFalse(Files.exists(cache.resolve("mods/server-admin_0.jar")));
                    assertFalse(Files.exists(cache.resolve("mods/proxy_server-relay_0.jar")));
                    assertTrue(Files.exists(cache.resolve("mods/client-ui_0.jar")));
                    var local = root.resolve("player");
                    var config = new GlobalConfig();
                    config.envSyncViaRelay = true;
                    config.requireSignedEnvironments = true;
                    var pins = new P2PPaths(root.resolve("launcher"));
                    String address = "isolated-test-host";
                    var key = EnvironmentIdentity.open(new P2PPaths(center.game).publisherIdentity()).fingerprint();
                    config.environmentPublisherPins.put(address, key);
                    var sync = EnvSyncClient.forLogin(link, config, info.withEnvironmentRelay(HOST,relayPort),pins,address);
                    var pair = sync.syncWorld(local,info.snapshotId(),false,()->true).get(120,TimeUnit.SECONDS);
                    assertEquals(info.snapshotId(),pair.snapshotId());
                    assertEquals(key,Files.readString(pins.publisherBinding(address)));
                    assertEquals(key,JsonUtil.parseObject(Files.readString(local.resolve("environment-review.json")))
                            .get("publisher").getAsString());
                    assertFalse(Files.exists(cache.resolve("player-to-player/environment-identity.key")));
                    assertEquals(5L*groups,pair.primaryManifest().files().keySet().stream()
                            .filter(name->name.startsWith("mods/") && !name.endsWith("fabric-api.jar")
                                    && !name.endsWith("player_to_player.jar")).count());
                    assertEquals(4L*groups,pair.secondaryManifest().files().keySet().stream()
                            .filter(name->name.startsWith("mods/") && !name.endsWith("fabric-api.jar")
                                    && !name.endsWith("player_to_player.jar")).count());
                    assertTrue(pair.primaryManifest().files().containsKey("config/simulation.json"));
                    assertFalse(pair.secondaryManifest().files().containsKey("config/simulation.json"));
                    assertTrue(pair.secondaryManifest().files().containsKey("config/render.json"));
                    assertFalse(pair.primaryManifest().files().containsKey("config/render.json"));
                    for (int i = 0; i < groups; i++) {
                        for (String file : List.of("server-admin_", "proxy_server-relay_")) {
                            assertFalse(pair.primaryManifest().files().containsKey("mods/"+file+i+".jar"));
                            assertFalse(pair.secondaryManifest().files().containsKey("mods/"+file+i+".jar"));
                        }
                        assertTrue(pair.primaryManifest().files().containsKey("mods/server_client-sim_"+i+".jar"));
                        assertFalse(pair.secondaryManifest().files().containsKey("mods/server_client-sim_"+i+".jar"));
                        assertTrue(pair.secondaryManifest().files().containsKey("mods/client-ui_"+i+".jar"));
                        assertFalse(pair.primaryManifest().files().containsKey("mods/client-ui_"+i+".jar"));
                    }
                    Path save = root.resolve("save");
                    Path raw = local.resolve("primary/environment");
                    var runtime = RuntimeInstallation.install(raw,root.resolve("worker"),info.worldPath(),info.worldProperties());
                    WorldEnvironmentResources.sync(raw.resolve(info.worldPath()),save);
                    WorkerEnvironmentProof.verifyInstalled(runtime,save,info.worldPath(),pair.primaryManifest());
                    System.out.printf(Locale.ROOT,"role_smoke source=%d server=%d proxy=%d worker=%d render=%d%n",
                            groups*8,groups*4,groups*2,groups*5,groups*4);
                } finally {
                    connection.close();
                }
            }
        }
    }

    private Host launch(boolean proxy, int upstream, int groups) throws Exception {
        var game = Files.createDirectory(root.resolve(proxy ? "relay" : "center"));
        Files.createDirectories(game.resolve("mods"));
        var source = Path.of(System.getProperty("p2p.host.productionEnvironment"));
        WorkerProcessSmokeTest.copyProductionRuntime(game,source,Path.of(System.getProperty("p2p.host.productionMod")));
        var consent = source.resolve("eula.txt");
        assertTrue(Files.readAllLines(consent).stream().anyMatch(s->s.trim().equalsIgnoreCase("eula=true")),
                "正式测试环境需要已有的 EULA 同意状态");
        Files.copy(consent,game.resolve("eula.txt"));
        var config = new GlobalConfig();
        config.mode = proxy ? "proxy_server" : "server";
        config.serverActsAsRelay = false;
        config.relayPort = 0;
        config.controlPort = upstream;
        if (proxy) config.parentServerAddress = HOST;
        var paths = new P2PPaths(game);
        JsonUtil.writeFileAtomic(paths.globalConfig(),config);
        Files.writeString(paths.environmentRules(), """
                {"pathOwners":{"config/admin.json":"env_admin_0","config/simulation.json":"env_sim_0",
                "config/render.json":"env_ui_0"},"lockstepMods":["env_content_0"]}
                """);
        Files.createDirectories(game.resolve("config"));
        for (String key : List.of("admin","simulation","render")) Files.writeString(game.resolve("config/"+key+".json"),"{}");
        Files.writeString(game.resolve("server.properties"),"server-ip="+HOST+"\nserver-port=0\nonline-mode=false\n"
                +"level-type=minecraft:flat\nview-distance=2\nsimulation-distance=2\ngenerate-structures=false\n");
        for (int i=0;i<groups;i++) {
            String base = ",\"depends\":{\"env_base_"+i+"\":\"*\"}";
            sample(game,"","base",i,"*","");
            sample(game,"server-server_client-client-","content",i,"*",base);
            sample(game,"server-","admin",i,"server",base);
            sample(game,"server-server_client-","logiclib",i,"server",base);
            sample(game,"server_client-","sim",i,"server",",\"depends\":{\"env_logiclib_"+i+"\":\"*\"}");
            sample(game,"proxy_server-","relay",i,"server",base);
            sample(game,"client-","ui",i,"client",base);
            sample(game,"server_client-client-","display",i,"*",base);
        }
        Path log = root.resolve(proxy ? "relay.txt":"center.txt");
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx1024m", "-XX:ActiveProcessorCount=4", "-Dp2p.bindAddress="+HOST, "-Djava.awt.headless=true",
                "-Dfile.encoding=UTF-8","-jar","mods/player_to_player.jar","launch");
        command.directory(game.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        return new Host(game,log,command.start());
    }

    private static void sample(Path root, String prefix, String name, int i, String side, String extra) throws Exception {
        PackPlanTest.mod(root,prefix+name+"_"+i,"env_"+name+"_"+i,side,extra);
    }

    private record Host(Path game, Path log, Process process) implements AutoCloseable {
        int waitForPort(String expression) throws Exception {
            return Integer.parseInt(await(expression));
        }

        String await(String expression) throws Exception {
            Pattern pattern = Pattern.compile(expression);
            long end = System.nanoTime()+TimeUnit.MINUTES.toNanos(3);
            do {
                String output = Files.readString(log);
                var matcher = pattern.matcher(output);
                if (matcher.find()) return matcher.groupCount()==0 ? matcher.group() : matcher.group(1);
                if (!process.isAlive() || System.nanoTime()>end)
                    fail("未等到 "+expression+"，子进程日志尾部 "+output.substring(Math.max(0,output.length()-3000)));
                Thread.sleep(200);
            } while (true);
        }

        void verify(int groups, Set<String> names) throws Exception {
            var expected = new TreeSet<String>();
            for (int i=0;i<groups;i++) for (String name:names) expected.add("env_"+name+"_"+i);
            var found = new TreeSet<String>();
            var matcher = Pattern.compile("- (env_[a-z]+_[0-9]+) 1\\.0\\.0").matcher(Files.readString(log));
            while (matcher.find()) found.add(matcher.group(1));
            assertEquals(expected,found);
        }

        @Override public void close() throws Exception {
            try {
                if (process.isAlive()) {
                    process.getOutputStream().write("stop\n".getBytes(StandardCharsets.UTF_8));
                    process.getOutputStream().flush();
                    assertTrue(process.waitFor(60, TimeUnit.SECONDS),"宿主进程未在限时内停服");
                }
                assertEquals(0,process.exitValue());
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                }
            }
        }
    }
}
