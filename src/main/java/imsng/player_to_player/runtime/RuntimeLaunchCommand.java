package imsng.player_to_player.runtime;

import java.io.IOException;
import java.lang.module.ModuleDescriptor.Version;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.zip.ZipException;
import imsng.player_to_player.util.JsonUtil;

/** 独立计算实例的直接 Java 启动参数。 */
public final class RuntimeLaunchCommand {
    // 与本发行分支的 gradle.properties、fabric.mod.json 对齐，不能使用安装器自身的版本代替 Loader。
    private static final String GAME_VERSION = "1.20.4";
    private static final Version MIN_LOADER = Version.parse("0.19.3");
    private static final String INSTALLER = "net.fabricmc.installer.ServerLauncher";
    /** 官方安装器下载包与安装后生成的启动包使用不同入口，文件名均可能由管理员修改。 */
    private static final Set<String> SERVER_LAUNCHERS = Set.of(
            INSTALLER,
            "net.fabricmc.loader.impl.launch.server.FabricServerLauncher");
    /** 开发描述只能由本机Gradle生成并通过JVM参数指定，绝不读取远端环境同名文件。 */
    public record DevelopmentSpec(String classpath, String mainClass, List<String> jvmArguments) { }
    private RuntimeLaunchCommand() { }
    public static List<String> build(Path java, Path runtime, Path saves, String world,
                                     Path session) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(java.toString());
        String development = System.getProperty("p2p.worker.developmentSpec", "");
        if (!development.isBlank()) {
            DevelopmentSpec spec = JsonUtil.readFile(Path.of(development), DevelopmentSpec.class);
            if (spec == null || spec.classpath() == null || spec.classpath().isBlank()
                    || spec.mainClass() == null || spec.mainClass().isBlank()) {
                throw new IOException("本机开发服务端启动描述不完整");
            }
            command.addAll(spec.jvmArguments() == null ? List.of() : spec.jvmArguments());
            command.add("-Dp2p.worker.session=" + session.toAbsolutePath());
            command.add("-cp");
            command.add(spec.classpath());
            command.add(spec.mainClass());
        } else {
            Path launcher = findServerLauncher(runtime);
            // 正式计算服独立启动，图形端的 JVM 参数不会自动继承，重启助手也会清理环境注入。
            // Java 17 在中文 Windows 上可能默认使用 GBK。原版 latest.log 按字节增量上传，
            // 因此在生成日志时统一编码，避免中心误读中文或在网络分片之间截断多字节字符。
            command.add("-Dfile.encoding=UTF-8");
            command.add("-Dp2p.worker.session=" + session.toAbsolutePath());
            command.add("-jar");
            command.add(launcher.toString());
        }
        command.add("--universe");
        command.add(saves.toAbsolutePath().toString());
        command.add("--world");
        command.add(world);
        command.add("nogui");
        return List.copyOf(command);
    }

    /**
     * 从已校验、已安装的环境中选择真正的 Fabric 服务端入口。只检查根目录普通 JAR，
     * 不执行 start.sh/bat，也不递归进入 .fabric/server：其中可能同时保留多个旧 Loader。
     * Main-Class 用于识别启动方式，文件真实性仍由上游环境清单和安装校验负责。
     */
    public static Path findServerLauncher(Path runtime) throws IOException {
        List<Path> candidates = new ArrayList<>();
        try (var files = Files.list(runtime.toAbsolutePath().normalize())) {
            for (Path file : files.sorted().toList()) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || !file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) continue;
                try (JarFile jar = new JarFile(file.toFile(), false)) {
                    var manifest = jar.getManifest();
                    String main = manifest == null ? null
                            : manifest.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
                    if (main != null && SERVER_LAUNCHERS.contains(main)) candidates.add(file);
                } catch (ZipException invalidJar) {
                    // 根目录可能含无关或损坏的工具包；它们不能作为 Fabric 启动候选。
                }
            }
        }
        if (candidates.isEmpty()) {
            throw new IOException("同步环境根目录未找到可识别的 Fabric 服务端启动 JAR；"
                    + "请同步 fabric-server-launch.jar 或官方版本化启动包及其依赖");
        }
        if (candidates.size() != 1) {
            Path compatible = onlyCompatibleInstaller(candidates);
            if (compatible != null) return compatible;
            // 不以固定文件名、字典序或版本号猜测管理员意图，避免启动错误的游戏/Loader。
            throw new IOException("同步环境根目录存在多个 Fabric 服务端启动 JAR，无法唯一确定兼容的启动包，请只保留当前使用的版本："
                    + candidates.stream().map(path -> path.getFileName().toString()).toList());
        }
        return candidates.get(0);
    }

    /**
     * 有些服主升级后会把旧安装器改名留在根目录。仅当所有候选均明确声明目标版本，
     * 且恰好一份满足本模组运行条件时自动选取。混有手工启动包、未知格式、预发布版本
     * 或另一份兼容安装器时保留歧义报错。检查过程只读取 JAR 内的元数据，不加载其类。
     */
    private static Path onlyCompatibleInstaller(List<Path> candidates) throws IOException {
        Path selected = null;
        for (Path file : candidates) {
            try (JarFile jar = new JarFile(file.toFile(), false)) {
                var manifest = jar.getManifest();
                if (manifest == null) return null;
                var attributes = manifest.getMainAttributes();
                if (!INSTALLER.equals(attributes.getValue(Attributes.Name.MAIN_CLASS))
                        || !"FabricInstaller".equals(attributes.getValue(Attributes.Name.IMPLEMENTATION_TITLE))) return null;
                var entry = jar.getJarEntry("install.properties");
                if (entry == null || entry.getSize() < 1 || entry.getSize() > 4096) return null;
                var metadata = new Properties();
                try (var input = jar.getInputStream(entry)) {
                    byte[] bytes = input.readNBytes(4097);
                    if (bytes.length != entry.getSize()) return null;
                    metadata.load(new java.io.ByteArrayInputStream(bytes));
                }
                String game = metadata.getProperty("game-version", "");
                String loader = metadata.getProperty("fabric-loader-version", "");
                // 只在纯数字三段式版本上比较，防止按字典序把 0.19.10 排在 0.19.3 前面。
                if (!game.matches("[0-9]{1,8}(\\.[0-9]{1,8}){2}")
                        || !loader.matches("[0-9]{1,8}(\\.[0-9]{1,8}){2}")) return null;
                if (GAME_VERSION.equals(game) && Version.parse(loader).compareTo(MIN_LOADER) >= 0) {
                    if (selected != null) return null;
                    selected = file;
                }
            } catch (IllegalArgumentException malformed) {
                return null;
            }
        }
        return selected;
    }
}
