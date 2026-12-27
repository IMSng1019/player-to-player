package imsng.player_to_player.env;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 环境文件路径规则。
 * <p>
 * 环境扫描、不可变快照构建和文件监听必须使用完全相同的包含/排除判定；如果各自
 * 维护一份规则，最危险的结果不是多扫一个文件，而是清单认为文件存在、快照却没有
 * 对应内容。因此把规范化与排除逻辑集中在本不可变对象中，创建后可被多个后台任务
 * 安全并发读取。
 */
public final class EnvironmentPathPolicy {

    /**
     * 已有专门同步通道的世界状态。玩家位置/背包通过玩家数据耐久通道上传；
     * level.dat 通过版本化元数据通道同步，均不应推动共享环境版本。
     * stats、advancements 下的玩家 UUID 文件随玩家状态传输，同名目录中的其他模组资源仍可同步。
     */
    private static final List<String> WORLD_STATE_PATHS = List.of(
            "level.dat", "level.dat_old", "session.lock", "playerdata",
            "region", "entities", "poi",
            WorldSavedData.INDEX, WorldSavedData.CONFLICTS,
            imsng.player_to_player.metadata.MetadataFiles.CACHE_IDENTITY,
            imsng.player_to_player.world.WorldIdentityMarker.INSTANCE_FILE);

    /**
     * 内置非环境路径。比较统一使用小写正斜杠形式，但清单键仍保留源文件原始大小写。
     */
    private static final List<String> BUILTIN_EXCLUSIONS = builtinExclusions();

    private static List<String> builtinExclusions() {
        List<String> paths = new ArrayList<>(List.of(
            "logs",
            "backups", "backup", "crash-reports", "debug", ".git", ".ssh", ".aws",
            ".gradle", "cache", "caches", "launcher_accounts.json",
            "player-to-player",
            // Loader会重新提取/重映射这些缓存；.fabric/server是真实启动依赖，必须保留。
            ".fabric/processedMods",
            ".fabric/remappedJars",
            ".fabric/tmp",
            "user_jvm_args.txt",
            "session.lock",
            "server.properties",
            "ops.json",
            "whitelist.json",
            "banned-ips.json",
            "banned-players.json",
            "usercache.json",
            "eula.txt"));
        // 默认存档和预检返回的自定义存档必须来自同一份状态分类，避免各端再次漏项。
        paths.addAll(worldMetadataExclusions("world"));
        return List.copyOf(paths);
    }

    /** 已规范化为小写正斜杠形式的完整排除表。 */
    private final List<String> exclusions;

    /** 中心把精确的相对路径排除表交给主端，保证扫描前就跳过未授权的子树。 */
    public List<String> exclusions() { return exclusions; }

    // 即使只允许下载也不应分发密钥和活动数据库。SQLite 的主文件、WAL 和共享内存
    // 文件属于一个事务，逐个文件复制无法给出一致快照。数据库必须经模组自己的后端处理。
    private static final java.util.Set<String> PRIVATE_NAMES = java.util.Set.of(
            ".env", ".git", ".ssh", ".aws", ".gnupg", "leveldb", "leveldbstore", "rocksdb", "id_rsa", "id_ed25519", "id_ecdsa",
            "credentials.json", "credentials.yml", "credentials.yaml", "credentials.properties",
            "secrets.json", "secrets.yml", "secrets.yaml", "secrets.toml", "secrets.properties",
            "passwords.json", "passwords.yml", "private.key", "server.key", "tokens.json", "auth.json");
    private static final java.util.regex.Pattern PRIVATE_SUFFIX = java.util.regex.Pattern.compile(
            ".*\\.(?:(?:db|db3|sqlite[23]?)(?:-(?:wal|shm|journal))?|key|pem|pfx|p12|jks|keystore|bak|hprof|sst|ldb)$");

    // 存档根的临时 level 文件和移位的玩家档，不能据扩展名清除其他模组的同名数据。
    private static final java.util.regex.Pattern TRANSIENT_WORLD_FILE = java.util.regex.Pattern.compile(
            "(?:level[0-9]+\\.dat|[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\.dat(?:_old)?)");
    private static final java.util.regex.Pattern ROOT_ARTIFACT = java.util.regex.Pattern.compile(
            "(?:hs_err_pid[0-9]+\\.(?:log|mdmp)|qr-[0-9]+\\.png|.*\\.(?:deb|rpm|dmp|mdmp|bat|cmd|ps1|sh|bash)"
                    + "|.*backup.*\\.(?:zip|7z|rar|tar|tar\\.gz))");

    private boolean privatePath(String path) {
        int slash = path.lastIndexOf('/');
        if (path.startsWith("mods/") && slash > 4 && path.endsWith("/current")) return true;
        if (slash < 0 && ROOT_ARTIFACT.matcher(path).matches()) return true;
        if (slash >= 0 && TRANSIENT_WORLD_FILE.matcher(path.substring(slash + 1)).matches()
                && exclusions.contains(path.substring(0, slash + 1) + "level.dat")) return true;
        // 网页地图瓦片和运行日志可能比整合包大数百倍，不参与游戏逻辑。
        // 数据包/资源包里的同名路径仍按游戏资源处理。
        if (!path.contains("/datapacks/") && !path.contains("/serverconfig/")
                && !path.startsWith("resourcepacks/") && !path.startsWith("assets/")) {
            String parts = "/" + path + "/";
            if (parts.contains("/web/maps/") || parts.contains("/server_log/")
                    || path.endsWith(".log") || path.endsWith(".log.gz")) return true;
        }
        for (String segment : path.split("/")) {
            if (PRIVATE_NAMES.contains(segment) || segment.startsWith(".env.")
                    || PRIVATE_SUFFIX.matcher(segment).matches()) return true;
        }
        return false;
    }

    private static final java.util.regex.Pattern PLAYER_PROFILE = java.util.regex.Pattern.compile(
            "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.json");
    private final java.util.Set<String> profileDirectories;
    private final List<String> worldPrefixes;

    private EnvironmentPathPolicy(List<String> exclusions) {
        this.exclusions = Collections.unmodifiableList(exclusions);
        var directories = new java.util.HashSet<String>();
        for (var path : exclusions) {
            if (!path.equals("playerdata") && !path.endsWith("/playerdata")) continue;
            String world = path.substring(0, path.length() - "playerdata".length());
            // 管理员单独排除 custom/playerdata 时，不能把同级 custom/stats 错认成世界目录。
            if (!exclusions.contains(world + "level.dat") || !exclusions.contains(world + "session.lock")) continue;
            directories.add(world + "stats");
            directories.add(world + "advancements");
        }
        profileDirectories = java.util.Set.copyOf(directories);
        worldPrefixes = directories.stream().filter(name -> name.endsWith("stats"))
                .map(name -> name.substring(0, name.length() - "stats".length()))
                .sorted(java.util.Comparator.comparingInt(String::length).reversed()).toList();
    }

    /** 用与玩家数据排除相同的实际存档根匹配模组存档。多个候选时优先更深的目录。 */
    public String relativeInWorld(String path) {
        String lower = normalize(path).toLowerCase(Locale.ROOT);
        for (String prefix : worldPrefixes) {
            if (lower.startsWith(prefix)) return lower.substring(prefix.length());
        }
        return null;
    }

    /**
     * 创建路径规则，将内置排除项与管理员配置的非环境路径合并。
     *
     * @param extraExclusions 管理员追加的相对路径；null、空串和纯空白项会被忽略
     */
    public static EnvironmentPathPolicy create(List<String> extraExclusions) {
        List<String> merged = new ArrayList<>(BUILTIN_EXCLUSIONS.size()
                + (extraExclusions != null ? extraExclusions.size() : 0));
        for (String builtin : BUILTIN_EXCLUSIONS) {
            merged.add(normalizePath(builtin).toLowerCase(Locale.ROOT));
        }
        if (extraExclusions != null) {
            for (String extra : extraExclusions) {
                if (extra != null && !extra.isBlank()) {
                    merged.add(normalizePath(extra).toLowerCase(Locale.ROOT));
                }
            }
        }
        return new EnvironmentPathPolicy(merged);
    }

    /**
     * 下载端和中转端没有 MinecraftServer，使用预检给出的实际存档相对路径建立同一规则。
     * 保留既有方法名，同时覆盖已由独立通道持久化的玩家存档及整个备份子目录。
     */
    public static List<String> worldMetadataExclusions(String worldPath) {
        String world = EnvironmentRuntimeIdentity.normalizeWorldPath(worldPath);
        return qualifyWorldStatePaths(world + "/");
    }

    /**
     * 中心服务已知真实磁盘目录，用相同状态分类计算排除路径。
     * 存档位于扫描根之外时不需要额外排除；存档恰为扫描根时使用空前缀，
     * 不把它伪装成 "world" 子目录，也不放宽网络预检对相对路径的校验。
     */
    public static List<String> worldMetadataExclusions(Path sourceRoot, Path worldRoot) {
        Path source = sourceRoot.toAbsolutePath().normalize();
        Path world = worldRoot.toAbsolutePath().normalize();
        if (!world.startsWith(source)) return List.of();
        String relative = source.relativize(world).toString().replace('\\', '/');
        return qualifyWorldStatePaths(relative.isEmpty() ? "" : relative + "/");
    }

    private static List<String> qualifyWorldStatePaths(String prefix) {
        return WORLD_STATE_PATHS.stream().map(path -> prefix + path).toList();
    }

    /**
     * 判断相对路径是否属于环境文件。排除项既匹配自身，也匹配其全部子路径；
     * 排除通用 {@code *.tmp} 和本模组实际使用的 {@code *.p2p-tmp}，防止
     * 玩家状态原子替换的中间文件在扫描与复制之间消失，或触发无意义的环境更新。
     */
    public boolean includes(String relativePath) {
        return includes(relativePath, false);
    }

    /** 维度的目录遍历和文件检查分开，不能因允许走到 data/ 就公开整个维度。 */
    public boolean includesDirectory(String relativePath) {
        return includes(relativePath, true);
    }

    private boolean includes(String relativePath, boolean directory) {
        String normalized = normalize(relativePath);
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.isEmpty() || lower.endsWith(".tmp") || lower.endsWith(".p2p-tmp")) {
            return false;
        }
        // 音量、语言和按键属于每位玩家自己的设置，不能被打包下发或推动环境版本。
        if (ClientLocalSettings.isLocalPath(lower) || privatePath(lower)) return false;
        for (String prefix : worldPrefixes) {
            if (lower.startsWith(prefix)) {
                if (!SavedDataPaths.dimensionEntry(lower.substring(prefix.length()), directory)) return false;
                break;
            }
        }
        int slash = lower.lastIndexOf('/');
        if (slash > 0 && lower.endsWith(".json") && profileDirectories.contains(lower.substring(0, slash))
                && PLAYER_PROFILE.matcher(lower.substring(slash + 1)).matches()) return false;
        for (String exclusion : exclusions) {
            if (lower.equals(exclusion) || lower.startsWith(exclusion + "/")) {
                return false;
            }
        }
        return true;
    }

    /**
     * 把任意平台的相对路径规范成清单使用的正斜杠形式，同时去除首尾多余分隔符。
     * 本方法保留大小写，调用方可直接把返回值作为清单键。
     */
    public String normalize(String path) {
        return normalizePath(path);
    }

    private static String normalizePath(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String normalized = path.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && !normalized.isEmpty()) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
