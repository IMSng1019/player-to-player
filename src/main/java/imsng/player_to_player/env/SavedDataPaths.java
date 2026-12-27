package imsng.player_to_player.env;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 把存档相对路径拆成维度目录和 data 内的路径。识别时统一小写，实际读写始终保留原始路径。
 * 不能只按文件名匹配，否则机器模组在子目录里保存的 scoreboard.dat 也会被当成原版计分板。
 * 这里只做分类，不授予任何读写权限，最终还要通过排除表、角色表及上传白名单。
 */
public final class SavedDataPaths {
    private static final Set<String> VANILLA = Set.of("chunks.dat", "idcounts.dat", "scoreboard.dat",
            "raids.dat", "raids_end.dat", "random_sequences.dat", "villages.dat", "villages_end.dat",
            "villages_nether.dat", "fortress.dat", "mineshaft.dat", "monument.dat", "stronghold.dat",
            "village.dat", "temple.dat", "endcity.dat", "mansion.dat", "netherfortress.dat");
    private static final Set<String> RESERVED = Set.of("region", "entities", "poi", "playerdata", "stats",
            "advancements", "serverconfig", "datapacks", "backups", "logs", "generated", "session.lock");
    private static final Pattern DIMENSION_PART = Pattern.compile("[a-z0-9_-][a-z0-9._-]*");
    private static final Pattern MAP = Pattern.compile("map_-?[0-9]+\\.dat");
    private static final Pattern CONFIG = Pattern.compile(".+\\.(?:dat|conf|json|json5|toml|yaml|yml|properties|nbt)");

    private SavedDataPaths() { }

    /** 参数是存档内部的相对路径，返回完整 data/... 后缀，不截断自定义维度的多级路径。 */
    public static String dataPath(String relative) {
        String path = relative.toLowerCase(Locale.ROOT);
        if (path.startsWith("data/")) return path;
        if (path.startsWith("dim1/data/") || path.startsWith("dim-1/data/"))
            return path.substring(path.indexOf('/') + 1);
        if (!path.startsWith("dimensions/")) return null;
        int at = path.indexOf("/data/", "dimensions/".length());
        while (at > 0) {
            String root = path.substring(0, at);
            if (root.indexOf('/', "dimensions/".length()) >= 0 && dimensionAncestor(root))
                return path.substring(at + 1);
            at = path.indexOf("/data/", at + 1);
        }
        return null;
    }

    static boolean inDimension(String path) {
        int slash = path.indexOf('/');
        String name = slash < 0 ? path : path.substring(0, slash);
        return name.equals("dim-1") || name.equals("dim1") || name.equals("dimensions");
    }

    private static boolean dimensionAncestor(String path) {
        if (path.equals("dim1") || path.equals("dim-1") || path.equals("dimensions")) return true;
        if (!path.startsWith("dimensions/")) return false;
        for (String part : path.substring("dimensions/".length()).split("/", -1))
            if (RESERVED.contains(part) || part.endsWith(".") || !DIMENSION_PART.matcher(part).matches()) return false;
        return true;
    }

    /** 允许遍历维度祖先目录并不意味着允许发送该位置的同名文件。 */
    static boolean dimensionEntry(String path, boolean directory) {
        if (!inDimension(path)) return true;
        if (directory && dimensionAncestor(path)) return true;
        if (path.endsWith("/data") && dataPath(path + "/probe.dat") != null) return true;
        String data = dataPath(path);
        if (data == null || data.endsWith("/")) return false;
        for (String part : data.split("/", -1)) {
            if (part.isBlank() || part.startsWith(".") || part.endsWith(".") || part.endsWith(" ")
                    || RESERVED.contains(part)) return false;
        }
        // 新纳入的非主世界范围只承载独立的持久化数据，不顺带下发其它维度资源和脚本。
        return directory || (data.endsWith(".dat") && extension(data));
    }

    static boolean configFile(String name) {
        return CONFIG.matcher(name).matches();
    }

    /** 可选的原版共享数据仅在主世界 data 根按中心版本安装，不能借此打开原始文件回传。 */
    public static boolean sharedVanilla(String path) {
        if (!path.startsWith("data/") || !path.endsWith(".dat") || path.indexOf('/', 5) >= 0) return false;
        String name = path.substring(5);
        return name.equals("scoreboard.dat") || name.equals("idcounts.dat") || MAP.matcher(name).matches()
                || name.matches("command_storage_[a-z0-9_.-]+\\.dat");
    }

    /** 仅过滤真正处于每个维度 data 根的原版文件。 */
    static boolean extension(String data) {
        String name = data.substring("data/".length());
        if (name.indexOf('/') >= 0) return true;
        return configFile(name) && !MAP.matcher(name).matches() && !VANILLA.contains(name)
                && !(name.startsWith("command_storage_") && name.endsWith(".dat"));
    }
}
