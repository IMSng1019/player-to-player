package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import imsng.player_to_player.util.JsonUtil;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

/** 用 Fabric 实际加载容器的来源哈希检查运行状态，绝不把“JAR 已下载”当作“已加载”。 */
public final class ClientEnvironmentCompatibility {
    // 这三个 ID 属于 Fabric 启动平台。尤其 fabricloader 的元数据类型仍是 fabric，
    // 来源是启动器类路径中的顶层 JAR，不能误判成需要在服务器 mods 中分发的额外模组。
    // 这里只豁免“清单未要求却已加载”的检查；清单显式声明同 ID 时仍验证版本及真实字节。
    private static final Set<String> LAUNCH_PLATFORM_IDS = Set.of("fabricloader", "minecraft", "java");
    public record LoadedMod(String id, String version, String environment, String sha256,
                            boolean nested, boolean developmentOnly) {
        public LoadedMod(String id, String version, String environment, String sha256) {
            this(id, version, environment, sha256, false, false);
        }
        public LoadedMod(String id, String version, String environment, String sha256, boolean nested) {
            this(id, version, environment, sha256, nested, false);
        }
    }
    public record Metadata(String id, String version, String environment) { }
    private ClientEnvironmentCompatibility() { }

    public static List<String> check(Path environmentRoot, EnvironmentManifest manifest,
                                     Map<String, LoadedMod> loaded) throws IOException {
        return check(environmentRoot, manifest, loaded, "client");
    }

    /** 主计算进程使用 server；渲染进程使用 client。两者都按真正加载的 JAR 字节检查。 */
    public static List<String> check(Path environmentRoot, EnvironmentManifest manifest,
                                     Map<String, LoadedMod> loaded, String targetEnvironment) throws IOException {
        return check(environmentRoot::resolve, manifest, loaded, targetEnvironment, null);
    }

    public static List<String> check(ClientEnvironmentView view, Map<String, LoadedMod> loaded) throws IOException {
        return check(view, loaded, null);
    }

    public static List<String> check(ClientEnvironmentView view, Map<String, LoadedMod> loaded,
                                     Set<String> portableClientIds) throws IOException {
        return check(view::source, view.manifest(), loaded, "client", portableClientIds);
    }

    @FunctionalInterface
    private interface Source {
        Path resolve(String path) throws IOException;
    }

    private static List<String> check(Source environmentRoot, EnvironmentManifest manifest,
                                      Map<String, LoadedMod> loaded, String targetEnvironment,
                                      Set<String> portableClientIds) throws IOException {
        if (!targetEnvironment.equals("server") && !targetEnvironment.equals("client"))
            throw new IllegalArgumentException("未知 Fabric 运行端");
        List<String> problems = new ArrayList<>();
        var locks = manifest.files().get(EnvironmentRouting.LOCKS);
        if (locks != null) problems.addAll(EnvironmentModLocks.check(
                environmentRoot.resolve(EnvironmentRouting.LOCKS), locks, targetEnvironment, loaded));
        Set<String> required = new HashSet<>();
        for (var file : manifest.files().entrySet()) {
            if (!candidate(file.getKey())) continue;
            Metadata metadata = metadataIfPresent(environmentRoot.resolve(file.getKey()));
            if (metadata == null) continue;
            // 物理服务端专用模组由独立 worker 加载；Fabric 客户端本来也会过滤它们。
            if (!metadata.environment().equals("*") && !metadata.environment().equals(targetEnvironment)) continue;
            if (!required.add(metadata.id())) throw new IOException("环境存在重复模组 ID: " + metadata.id());
            LoadedMod active = loaded.get(metadata.id());
            if (active == null) problems.add("尚未加载 " + metadata.id() + " " + metadata.version());
            else if (!active.version().equals(metadata.version()) || !active.sha256().equals(file.getValue().sha256()))
                problems.add("已加载版本/内容不同: " + metadata.id());
        }
        for (LoadedMod active : loaded.values()) {
            if (required.contains(active.id()) || LAUNCH_PLATFORM_IDS.contains(active.id())
                    || active.nested() || active.developmentOnly()) continue;
            if (targetEnvironment.equals("client") && active.environment().equals("client")) {
                if (portableClientIds != null && !portableClientIds.contains(active.id()))
                    problems.add("本次不再保留客户端模组: " + active.id());
            } else problems.add("当前进程额外加载了通用模组: " + active.id());
        }
        return List.copyOf(problems);
    }

    /** Loader 只在 mods 目录的第一层发现小写 .jar。磁盘子目录中的普通库不是 JAR 内嵌模组。 */
    public static boolean candidate(String key) {
        return key.startsWith("mods/") && key.lastIndexOf('/') == 4
                && key.endsWith(".jar") && !key.startsWith("mods/.");
    }

    public static Metadata metadata(Path jar) throws IOException {
        Metadata result = metadataIfPresent(jar);
        if (result == null) throw new IOException("不是有效 Fabric 模组: " + jar.getFileName());
        return result;
    }

    /** 与 Loader 对普通依赖的处理一致。损坏的 ZIP、无效描述或缺失 ID 仍报错，不能误判成普通库。 */
    public static Metadata metadataIfPresent(Path jar) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry("fabric.mod.json");
            if (entry == null) return null;
            if (entry.getSize() < 0 || entry.getSize() > 1024 * 1024)
                throw new IOException("Fabric 模组描述大小无效: " + jar.getFileName());
            try (var reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                String id = JsonUtil.getString(json, "id", "");
                if (id.isBlank()) throw new IOException("模组缺少 ID: " + jar.getFileName());
                String side = environment(json);
                return new Metadata(id, JsonUtil.getString(json, "version", ""), side);
            } catch (RuntimeException invalid) {
                throw new IOException("模组描述无效: " + jar.getFileName(), invalid);
            }
        }
    }

    /** 老模组的 v0 使用 side。运行校验和离线规划共用物理端判定。 */
    public static String environment(JsonObject json) throws IOException {
        var element = json.get("environment");
        if (element == null && JsonUtil.getInt(json, "schemaVersion", 0) == 0) element = json.get("side");
        if (element == null) return "*";
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) throw new IOException("物理端格式错误");
        return switch (element.getAsString()) {
            case "client", "server", "*" -> element.getAsString();
            case "universal" -> "*";
            default -> throw new IOException("无效的物理端 " + element.getAsString());
        };
    }
}
