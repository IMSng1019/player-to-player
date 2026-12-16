package imsng.player_to_player.env;

import java.io.IOException;
import java.nio.file.Path;
import java.util.TreeMap;
import java.util.Map;
import java.util.zip.ZipFile;
import java.nio.charset.StandardCharsets;
import java.util.jar.Manifest;

/**
 * 每个世界内共享只读下载源，保持两个运行进程的实际游戏目录完全独立。主端仍有完整
 * 安装源，副端只落盘差异项。选择来源只依据同一个快照中的两份清单，绝不按文件是否
 * 存在回退，以免在角色切换时拿错配置。安装过程仍复制并校验内容，不建立可写硬链接。
 */
public final class ClientEnvironmentView {
    private final Path primary;
    private final Path secondary;
    private final EnvSyncClient.PairResult pair;
    private final EnvironmentManifest manifest;

    public ClientEnvironmentView(Path primary, Path secondary, EnvSyncClient.PairResult pair) {
        this.primary = primary;
        this.secondary = secondary;
        this.pair = pair;
        this.manifest = renderFiles();
    }

    public EnvironmentManifest manifest() {
        return manifest;
    }
    /** 两端都要解析完整网络清单，其哈希以及与中心约定的 runtimeHash 不随本地布局变化。 */
    static EnvironmentManifest secondaryFiles(EnvSyncClient.PairResult pair) {
        var files = new TreeMap<>(pair.secondaryManifest().files());
        files.entrySet().removeIf(entry -> entry.getValue().equals(pair.primaryManifest().files().get(entry.getKey())));
        return new EnvironmentManifest(files, pair.secondaryManifest().emptyDirectories());
    }

    /**
     * 渲染进程沿用启动器提供的类路径。按原版 bundler 的文件名及哈希、Fabric 服务端
     * 入口的 Class-Path 判定依赖，绝不以 Maven 目录结构推断用途。元数据仅用作清单
     * 键匹配，不解压文件、不访问 URL，也不允许引导包排除 mods/ 下的文件。
     */
    private EnvironmentManifest renderFiles() {
        var files = new TreeMap<>(pair.secondaryManifest().files());
        for (String path : pair.primaryManifest().files().keySet()) {
            if (!path.startsWith(".fabric/server/") || !path.endsWith(".jar") || !shared(path)) continue;
            try (ZipFile jar = new ZipFile(source(path).toFile())) {
                if (path.endsWith("-server.jar")) {
                    String libraries = read(jar, "META-INF/libraries.list");
                    String versions = read(jar, "META-INF/versions.list");
                    if (libraries == null || versions == null) continue;
                    omitBundled(files, "libraries/", libraries);
                    omitBundled(files, "versions/", versions);
                } else {
                    String body = read(jar, "META-INF/MANIFEST.MF");
                    if (body == null) continue;
                    var attributes = new Manifest(new java.io.ByteArrayInputStream(
                            body.getBytes(StandardCharsets.UTF_8))).getMainAttributes();
                    if (!"net.fabricmc.loader.impl.launch.server.FabricServerLauncher".equals(
                            attributes.getValue("Main-Class"))) continue;
                    String classPath = attributes.getValue("Class-Path");
                    if (classPath != null) for (String token : classPath.split(" +")) {
                        if (!token.startsWith("../../libraries/") || !token.endsWith(".jar")) continue;
                        String key = token.substring("../../".length());
                        if (shared(key)) files.remove(key);
                    }
                }
                files.remove(path);
            } catch (IOException | IllegalArgumentException unknown) {
                // 自定义启动包或不完整的元数据不影响兼容性，保留不能证明用途的文件。
            }
        }
        return new EnvironmentManifest(files, pair.secondaryManifest().emptyDirectories());
    }

    private boolean shared(String key) {
        var entry = pair.secondaryManifest().files().get(key);
        return entry != null && entry.equals(pair.primaryManifest().files().get(key));
    }

    private void omitBundled(Map<String, EnvironmentManifest.Entry> files, String prefix, String list) {
        for (String row : list.split("\\R")) {
            String[] columns = row.split("\\t", 3);
            if (columns.length != 3 || !columns[2].endsWith(".jar")) continue;
            String key = prefix + columns[2];
            var entry = files.get(key);
            if (entry != null && shared(key) && entry.sha256().equals(columns[0])) files.remove(key);
        }
    }

    private static String read(ZipFile jar, String name) throws IOException {
        var entry = jar.getEntry(name);
        if (entry == null || entry.getSize() < 0 || entry.getSize() > 1024 * 1024) return null;
        try (var stream = jar.getInputStream(entry)) {
            byte[] bytes = stream.readNBytes((int) entry.getSize() + 1);
            return bytes.length == entry.getSize() ? new String(bytes, StandardCharsets.UTF_8) : null;
        }
    }

    public Path source(String relative) throws IOException {
        var entry = pair.secondaryManifest().files().get(relative);
        if (entry == null) throw new IOException("文件不属于副端环境: " + relative);
        Path root = entry.equals(pair.primaryManifest().files().get(relative)) ? primary : secondary;
        EnvironmentDirectoryTransaction.validateRoot(root);
        EnvironmentDirectoryTransaction.validateManifestPath(root, relative);
        return root.resolve(relative);
    }
}
