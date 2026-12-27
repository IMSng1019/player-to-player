package imsng.player_to_player.env;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * 数据包列表是启动元数据。已启用的内置包若只存在于中心模组中，计算端会在启动时
 * 丢掉它，导致后续元数据校验反复要求重启。仅诊断能按模组 ID 确认的情况，不能替管理员
 * 改动角色前缀或擅自下发认证、管理类模组。整个检查只读 JAR 描述，不运行其中的代码。
 */
public final class EnvironmentPackAudit {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env");
    private EnvironmentPackAudit() { }

    /** file/ 下启用的外部包需要压缩包本体或目录中的 pack.mcmeta，按真实世界相对路径核对。 */
    static void verifyFiles(Set<String> enabled, String worldPath, EnvironmentManifest primary) throws IOException {
        for (String pack : enabled) {
            if (!pack.startsWith("file/")) continue;
            String key = worldPath + "/datapacks/" + pack.substring("file/".length());
            EnvironmentDirectoryTransaction.validateRelativePath(key);
            if (!primary.files().containsKey(key) && !primary.files().containsKey(key + "/pack.mcmeta"))
                throw new IOException("已启用的外部数据包未进入计算服环境 " + pack);
        }
    }

    public static void check(Path root, Set<String> enabled, EnvironmentPathPolicy policy) {
        try {
            for (String id : missing(root, enabled, policy)) {
                LOGGER.warn("世界启用了与模组 {} 同名的数据包，但主端环境中没有该模组。请核对排除表与角色前缀。"
                        + "若确认中心和计算端均需要它，可使用 server-server_client- 前缀。", id);
            }
        } catch (IOException | RuntimeException unavailable) {
            LOGGER.warn("暂时无法核对世界启用的数据包与主端模组列表", unavailable);
        }
    }

    static Set<String> missing(Path root, Set<String> enabled, EnvironmentPathPolicy policy) throws IOException {
        Path mods = root.resolve("mods");
        if (!Files.isDirectory(mods, LinkOption.NOFOLLOW_LINKS) || enabled.isEmpty()) return Set.of();
        imsng.player_to_player.util.ManagedPath.check(mods);
        Set<String> found = new TreeSet<>(), available = new HashSet<>();
        try (var files = Files.newDirectoryStream(mods, "*.jar")) {
            for (Path jar : files) {
                if (!Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) continue;
                String name = jar.getFileName().toString();
                ClientEnvironmentCompatibility.Metadata meta;
                try {
                    meta = ClientEnvironmentCompatibility.metadata(jar);
                } catch (IOException unknown) {
                    // 无描述的库没有可比对的模组 ID，也不应阻断其他候选。
                    continue;
                }
                String id = meta.id();
                if (!enabled.contains(id)) continue;
                found.add(id);
                if (ClientEnvironmentCompatibility.candidate("mods/" + name)
                        && !meta.environment().equals("client") && !Files.isHidden(jar) && policy.includes("mods/" + name)
                        && ModPrefixResolver.appliesTo(name, ModPrefixResolver.Target.PRIMARY_CLIENT)) available.add(id);
            }
        }
        found.removeAll(available);
        return found;
    }
}
