package imsng.player_to_player.config;

import imsng.player_to_player.core.ClientRole;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * player-to-player 目录结构统一管理（见 DESIGN.md 第 2 节）。
 *
 * <pre>
 * &lt;游戏目录 / 服务端根目录&gt;/player-to-player/
 *   config.json                # 总配置
 *   registry/                  # [服务端] 区块注册表持久化
 *   logs/                      # [服务端] 收集的主客户端日志（&lt;玩家名&gt;-latest.log）
 *   &lt;IP&gt;+&lt;世界名&gt;/            # [客户端] 世界文件夹
 *     config.json              # 世界配置
 *     primary/environment/     # 主客户端角色环境文件
 *     primary/data/            # 主客户端角色数据文件
 *     secondary/environment/   # 副端独有的环境文件，公共项从主端下载缓存读取
 *     secondary/data/          # 副客户端角色数据文件
 *   instances/&lt;转义后的世界目录名&gt;/ # 仅放可重建的渲染和计算实例
 * </pre>
 *
 * 所有路径解析集中在本类，其他子系统一律不得自行拼接目录字符串。
 */
public final class P2PPaths {

    /** 根目录名（规范固定为 player-to-player）。 */
    public static final String ROOT_DIR_NAME = "player-to-player";

    private final Path root;

    /**
     * @param gameDir 游戏目录（客户端）或服务端根目录，
     *                即 {@code FabricLoader.getInstance().getGameDir()}
     */
    public P2PPaths(Path gameDir) {
        this.root = gameDir.resolve(ROOT_DIR_NAME);
    }

    private P2PPaths(Path path, boolean alreadyRoot) {
        this.root = path.toAbsolutePath().normalize();
    }

    /** 隔离游戏实例仍复用原世界缓存根，避免每次重启在新 gameDir 下递归创建实例。 */
    public static P2PPaths atRoot(Path root) {
        return new P2PPaths(root, true);
    }

    /** player-to-player 根目录。 */
    public Path root() {
        return root;
    }

    /** 按生成身份隔离的世界字段检查点和变更日志，永不参加环境文件分发。 */
    public Path metadataDir() {
        return root.resolve("world-metadata");
    }

    /** 总配置文件路径。 */
    public Path globalConfig() {
        return root.resolve("config.json");
    }

    /** 服主自定义规则和本地分析报告均位于永不下发的管理目录。 */
    public Path environmentRules() {
        return root.resolve(imsng.player_to_player.env.pack.PackRules.FILE);
    }

    public Path environmentReport() {
        return root.resolve("environment-report.json");
    }

    public Path environmentFilesReport() {
        return root.resolve("environment-files.json");
    }

    /** 只在中心的受保护管理目录保存签名身份，客户端以连接地址摘要区分发布者。 */
    public Path publisherIdentity() { return root.resolve("environment-identity.key"); }

    public Path publisherBinding(String address) {
        return root.resolve("trusted-publishers").resolve(imsng.player_to_player.util.Sha256.hex(address) + ".txt");
    }

    /** 发行启动时的 Loader 搜索目录，以角色和内容摘要隔离，不覆盖服主的源 mods。 */
    public Path roleMods(imsng.player_to_player.env.ModPrefixResolver.Target target, String digest) {
        if (!digest.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("角色清单摘要无效");
        return root.resolve("role-mods").resolve(target.name().toLowerCase(java.util.Locale.ROOT))
                .resolve(digest).resolve("mods");
    }

    /** [服务端] 区块注册表持久化目录。 */
    public Path registryDir() {
        return root.resolve("registry");
    }

    /** [服务端] 区块所有权 ACK 前强制落盘的追加变更日志。 */
    public Path registryMutationJournal() {
        return registryDir().resolve("mutations.jsonl");
    }

    /** [服务端] 主客户端日志收集目录。 */
    public Path logsDir() {
        return root.resolve("logs");
    }

    /** [服务端] pending/committed 主客户端退出事务元数据目录。 */
    public Path exitTransactionsDir() {
        return root.resolve("exit-transactions");
    }

    /** [服务端] pending 最终玩家/区块载荷的事务专属耐久暂存目录。 */
    public Path exitPayloadsDir() {
        return root.resolve("exit-payloads");
    }

    /** [服务端] 运行期区块批次的追加式耐久日志。 */
    public Path durableChunkJournalDir() {
        return root.resolve("chunk-journal");
    }

    /**
     * [服务端] 世界身份标记：记录上次启动时"这些运行期状态属于哪个世界"。
     * 世界被替换/重置后据此识别并隔离陈旧的 WAL/注册表/退出暂存
     * （见 {@code world.WorldIdentityMarker}）。
     */
    public Path worldIdentityMarker() {
        return root.resolve("world-identity.json");
    }

    /** [服务端/中转端] 版本化不可变环境快照仓库。 */
    public Path environmentSnapshotsDir() {
        return root.resolve("environment-snapshots");
    }

    /** 快照内容寻址 Blob 目录。 */
    public Path environmentSnapshotBlobsDir() {
        return environmentSnapshotsDir().resolve("blobs");
    }

    /** 已发布快照清单目录。 */
    public Path environmentSnapshotManifestsDir() {
        return environmentSnapshotsDir().resolve("manifests");
    }

    /** 快照构建临时目录；其中内容在发布前不可见。 */
    public Path environmentSnapshotStagingDir() {
        return environmentSnapshotsDir().resolve("staging");
    }

    /**
     * [中转服务端] 从上级服务端同步来的环境文件缓存目录（Phase 2）。
     * 中转端以此目录为根复用 EnvSyncServerHandlers 向客户端分发环境文件。
     */
    public Path proxyEnvDir() {
        return root.resolve("proxy-environment");
    }

    /**
     * 世界文件夹：{@code root/<IP>+<世界名>}。
     * 规范：当加入世界时，以 IP 地址+世界名称检测是否有相应的文件夹，
     * 之后该世界的一切文件读写都基于该文件夹。
     */
    public Path worldFolder(String serverIp, String worldName) {
        return root.resolve(sanitize(serverIp) + "+" + sanitize(worldName));
    }

    /**
     * 个别模组（如 Yuushya）对自身 JAR 的 file URL 使用表单解码，把路径里的 + 读成空格。
     * Fabric 此时仍能发现模组，但从 JAR 读取的方块和物品注册数据会整批消失。
     * 仅将可重建的运行实例放入独立子树。下载源、存档、个人设置、计算锁和退出事务
     * 仍以原世界目录为准。先转义 ~，使本来就含 ~2B 的名称也能无歧义地往返。
     */
    private static Path instanceBase(Path world) {
        String name = world.getFileName().toString();
        if (!name.contains("+")) return world;
        return world.resolveSibling("instances").resolve(name.replace("~", "~7E").replace("+", "~2B"));
    }

    public static Path clientRuntimes(Path world) {
        return instanceBase(world).resolve("client-runtime");
    }

    /** 冷启动和预热必须安装到同一处；目录租约仍由原世界的 runtime 负责。 */
    public static Path workerInstallation(Path world) {
        return instanceBase(world).resolve("runtime").resolve("primary");
    }

    /**
     * 已有启动记录的渲染实例在正常退出时需要反查个人设置的归属。只解码一个目录名内
     * 的两种转义，禁止用 URLDecoder 解析任意路径。老实例仍能将偏好写回自己的原世界。
     */
    public static Path worldOfClientRuntimes(Path runtimes) throws IOException {
        Path base = runtimes.getParent();
        Path container = base.getParent();
        if (container == null || !container.endsWith("instances")) return base;
        String name = base.getFileName().toString().replace("~2B", "+").replace("~7E", "~");
        if (!name.contains("+") || !sanitize(name).equals(name)) throw new IOException("渲染实例的世界目录名无效");
        Path world = container.resolveSibling(name);
        if (!clientRuntimes(world).equals(runtimes)) throw new IOException("渲染实例的世界目录不匹配");
        return world;
    }

    /** 世界配置文件。 */
    public Path worldConfig(Path worldFolder) {
        return worldFolder.resolve("config.json");
    }

    /** 角色子目录（primary / secondary）。UNASSIGNED 无专属目录，取 secondary 兜底。 */
    public Path roleDir(Path worldFolder, ClientRole role) {
        return worldFolder.resolve(role == ClientRole.PRIMARY ? "primary" : "secondary");
    }

    /** 角色专属环境文件目录。 */
    public Path environmentDir(Path worldFolder, ClientRole role) {
        return roleDir(worldFolder, role).resolve("environment");
    }

    /** 角色专属数据文件目录。 */
    public Path dataDir(Path worldFolder, ClientRole role) {
        return roleDir(worldFolder, role).resolve("data");
    }

    /** 创建基础目录（模组加载事件中调用；规范：检测没有 player-to-player 文件夹则创建）。 */
    public void ensureBaseDirs() throws IOException {
        Files.createDirectories(root);
    }

    /** 创建某个世界文件夹的完整骨架（加入世界时调用）。 */
    public void ensureWorldDirs(Path worldFolder) throws IOException {
        for (ClientRole role : new ClientRole[]{ClientRole.PRIMARY, ClientRole.SECONDARY}) {
            Files.createDirectories(environmentDir(worldFolder, role));
            Files.createDirectories(dataDir(worldFolder, role));
        }
    }

    /**
     * 文件名合法化：IP/世界名可能含 Windows 非法字符（如 ":" 出现在 "ip:端口"）。
     * 非法字符统一替换为下划线，保证跨平台可用。
     */
    public static String sanitize(String name) {
        if (name == null || name.isBlank()) {
            return "unknown";
        }
        return name.trim().replaceAll("[\\\\/:*?\"<>|\\s]", "_");
    }
}
