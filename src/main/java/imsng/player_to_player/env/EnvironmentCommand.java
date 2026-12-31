package imsng.player_to_player.env;

import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.runtime.RuntimeLaunchCommand;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.*;

/** 只允许服主显式调用。启动命令使用当前 JDK 和本机识别出的服务端启动器。 */
public final class EnvironmentCommand {
    private EnvironmentCommand() { }

    public static int execute(String[] args, String loaderVersion) throws Exception {
        Path game = Path.of("").toAbsolutePath().normalize();
        boolean all = args[0].equals("prepare-all");
        var env = HostEnvironment.inspect(game, loaderVersion, all);
        System.out.println("当前角色 " + env.role() + "，本地分析报告 " + new P2PPaths(game).environmentReport());
        for (var warning : env.plan().warnings()) System.out.println("请核对 " + warning);
        for (var role : ModPrefixResolver.Target.values()) {
            long count = env.plan().artifacts().values().stream().filter(item -> item.roles().contains(role)).count();
            System.out.println(role + " 顶层 JAR 数 " + count);
        }
        if (env.role() == ModPrefixResolver.Target.SERVER && env.plan().simulation() != null) {
            var scopes = env.plan().simulation().modules();
            long unknown = scopes.values().stream().filter(scope ->
                    scope == imsng.player_to_player.env.pack.SimulationProfile.Scope.UNKNOWN).count();
            System.out.println("按当前文件启动预计" + (env.simulationReason().isEmpty() ? "允许多组演算"
                    : "限制单组演算，原因 " + env.simulationReason()) + "，未声明的计算组件数 " + unknown);
            if (!env.plan().networks().isEmpty()) {
                var definitions = env.plan().networks().definitions();
                int bindings = definitions.values().stream().mapToInt(Map::size).sum();
                System.out.println("设备网络族数 " + definitions.size() + "，类型映射数 " + bindings
                        + (env.simulationReason().isEmpty() ? "，计算服启动时核对类型" : "，单组运行时无需扫描"));
            }
            if (unknown != 0 && env.simulationReason().isEmpty())
                System.out.println("沿用旧版分组策略。请查看报告中的 simulation，或启用 automaticCompatibility。");
        }
        if (args[0].equals("check")) {
            env.preview();
            System.out.println("文件分发预览 " + new P2PPaths(game).environmentFilesReport());
            return 0;
        }
        if (all) {
            for (var role : ModPrefixResolver.Target.values()) System.out.println(role + " " + env.install(role));
            return 0;
        }
        Path selected = env.install(env.role());
        System.out.println("本机 Fabric 模组目录 " + selected);
        if (args[0].equals("prepare")) {
            System.out.println("请在原服务端命令的 -jar 之前加入 \"-Dfabric.modsFolder=" + selected + "\"");
            return 0;
        }
        if (!args[0].equals("launch")) throw new IOException("未知环境命令");
        var ids = env.plan().artifacts().values().stream().filter(mod -> mod.roles().contains(env.role()))
                .map(imsng.player_to_player.env.pack.PackPlan.Artifact::id).toList();
        if (!ids.contains("player_to_player") || !ids.contains("fabric-api"))
            throw new IOException("宿主角色缺少金织或 Fabric API，拒绝以不完整环境启动");
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java");
        var serverArgs = args.length == 1 ? List.of("nogui") : Arrays.asList(args).subList(1, args.length);
        var builder = new ProcessBuilder(command(java, RuntimeLaunchCommand.findServerLauncher(game),
                selected, ManagementFactory.getRuntimeMXBean().getInputArguments(), serverArgs));
        builder.directory(game.toFile()).inheritIO();
        // 子 JVM 不继承额外注入的模组目录和 agent。依赖自定义引导的部署使用 prepare。
        for (String property : List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"))
            builder.environment().remove(property);
        Process server = builder.start();
        try {
            return server.waitFor();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw stopped;
        }
    }

    static List<String> command(Path java, Path launcher, Path mods, List<String> vm, List<String> args) {
        var result = new ArrayList<String>();
        result.add(java.toString());
        for (String flag : vm) {
            // 不能丢失管理员原有的网络监听限制，也不能转发可能注入额外模组的任意 JVM 参数。
            if (flag.matches("-Xm[sx][0-9]+[kKmMgG]?") || flag.matches("-XX:ActiveProcessorCount=[0-9]+")
                    || flag.startsWith("-Dp2p.bindAddress=") || flag.startsWith("-Dfile.encoding=")
                    || flag.startsWith("-Djava.awt.headless=") || flag.startsWith("-Dfabric.noGui="))
                result.add(flag);
        }
        result.add("-Dfabric.modsFolder=" + mods.toAbsolutePath().normalize());
        result.add("-jar");
        result.add(launcher.toString());
        result.addAll(args);
        return List.copyOf(result);
    }
}
