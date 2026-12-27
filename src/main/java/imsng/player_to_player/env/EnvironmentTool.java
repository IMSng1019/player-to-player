package imsng.player_to_player.env;

import java.io.IOException;
import java.lang.module.ModuleDescriptor.Version;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.*;
import java.util.*;

/**
 * 发行 JAR 的独立命令入口。此引导只依赖 Java 17。复用服主本机 Fabric 安装提供的
 * Gson、SLF4J API 和 Loader 版本解析库，不把 mods/ 中待分析的第三方 JAR 放入类路径。
 * 与普通 Fabric 模组入口互不依赖，不需要额外安装 Python、Gradle 或执行脚本。
 */
public final class EnvironmentTool {
    private EnvironmentTool() { }

    public static void main(String[] args) {
        if (args.length == 0 || !Set.of("check", "prepare", "prepare-all", "launch").contains(args[0])) {
            System.err.println("在 Fabric 服务端游戏目录执行 java -jar mods/<金织发行包>.jar check|prepare|prepare-all|launch [nogui]");
            if (args.length != 0) System.exit(2);
            return;
        }
        int code;
        try {
            Path libraries = Path.of(System.getProperty("p2p.toolLibraries", "libraries")).toAbsolutePath().normalize();
            Path fabric = library(libraries, "net/fabricmc/fabric-loader", "fabric-loader");
            URL[] urls = {EnvironmentTool.class.getProtectionDomain().getCodeSource().getLocation(),
                    fabric.toUri().toURL(), library(libraries, "com/google/code/gson/gson", "gson").toUri().toURL(),
                    library(libraries, "org/slf4j/slf4j-api", "slf4j-api").toUri().toURL()};
            try (var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
                var entry = loader.loadClass("imsng.player_to_player.env.EnvironmentCommand")
                        .getMethod("execute", String[].class, String.class);
                code = (int) entry.invoke(null, args, fabric.getParent().getFileName().toString());
            }
        } catch (Exception failure) {
            Throwable cause = failure instanceof InvocationTargetException wrapper ? wrapper.getCause() : failure;
            System.err.println("环境工具未完成，" + cause);
            code = 1;
        }
        if (code != 0) System.exit(code);
    }

    /** 仅选择本机标准 Maven 路径内已安装的正式版本，不访问网络或自行下载依赖。 */
    private static Path library(Path libraries, String folder, String artifact) throws IOException {
        Path root = libraries.resolve(folder);
        var versions = new TreeMap<Version,Path>();
        if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            try (var dirs = Files.newDirectoryStream(root)) {
                for (Path dir : dirs) {
                    String version = dir.getFileName().toString();
                    if (!version.matches("[0-9]+(\\.[0-9]+)+") || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                    Path jar = dir.resolve(artifact + "-" + version + ".jar");
                    if (Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) versions.put(Version.parse(version), jar);
                }
            }
        }
        if (versions.isEmpty()) throw new IOException("未找到本机 " + artifact +
                "。请先装好 Fabric 服务端依赖，或用 -Dp2p.toolLibraries 指向可信安装的 libraries 目录。");
        return versions.lastEntry().getValue();
    }
}
