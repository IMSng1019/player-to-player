package imsng.player_to_player.world;

import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Quarantine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * 服务端侧的世界身份标记（落盘在 {@code player-to-player/world-identity.json}）。
 * <p>
 * 服务端的运行期状态目录（{@code chunk-journal/}、{@code registry/}、
 * {@code exit-transactions/}、{@code exit-payloads/}、{@code world-metadata/}）不随世界名分割，
 * 换世界后旧 WAL 仍会被 {@code RegionFileProbe.hasServerData} 当作"服务端已有数据"，
 * 于是旧世界的区块会被下发给新世界。启动时用本标记识别"世界已被替换"，
 * 把上述状态整体隔离（见 {@link imsng.player_to_player.util.Quarantine}）。
 * <p>
 * 世界目录内另存一个独立 UUID。相同种子和生成参数能产生相同地形，但存档进度仍各自独立。
 */
public final class WorldIdentityMarker {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/world-identity");

    /** 只随物理服存档持久化，绝不打包进共享环境。 */
    public static final String INSTANCE_FILE = ".p2p-world-instance.json";

    /** 旧版标记缺此字段，升级时仅一次沿用旧版的生成信息判定。 */
    public String instanceId;
    /** 同一个存档从历史备份重建运行状态时重新分配，不能再使用此前的客户端缓存。 */
    public UUID recoveryId;
    /** 仅本次恢复生效，禁止把人工消歧的选择持久化成永久覆盖策略。 */
    public transient boolean preferJournal;
    /** 0 表示未使用存档实例标识的旧版。新版丢失 instanceId 时不能退回种子比较。 */
    public int instanceFormat;
    /** 旧版升级仍用原 MySQL 表。另开世界时持久化独立表后缀，避免读取上个世界的占用。 */
    public UUID registryNamespace;

    /** 身份口径版本（取自 {@link WorldIdentity#FORMAT_VERSION}）。 */
    public String formatVersion = "";

    /** 标记写入时的世界身份哈希；空串 = 当时无法确定身份。 */
    public String identityHash = "";

    /**
     * 标记写入时是否取到了世界种子。
     * 用独立的布尔位而不是给 {@code worldSeed} 设哨兵：任何 long 取值都可能是真实种子
     * （含 {@code Long.MIN_VALUE}），哨兵会把"巧合等于哨兵的种子"误判成"没有种子"。
     */
    public boolean hasWorldSeed = false;

    /** 标记写入时的世界种子；仅在 {@link #hasWorldSeed} 为 true 时有效。 */
    public long worldSeed = 0L;

    /** 当时的世界名（诊断用；世界名可变，不作为判定依据）。 */
    public String worldName = "";

    /** 标记写入时间（毫秒）。 */
    public long recordedAtEpochMillis = 0L;

    /** 把标记还原成身份视图（供 {@link WorldIdentity#sameWorld} 判定）。 */
    public WorldIdentity.Snapshot snapshot() {
        return new WorldIdentity.Snapshot(
                identityHash == null ? "" : identityHash,
                hasWorldSeed ? java.util.Optional.of(worldSeed) : java.util.Optional.empty());
    }

    /** 只有确实不存在才视为首次启动。不能把无权读取、损坏或未知版本当成旧版升级。 */
    public static WorldIdentityMarker read(Path path) throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        WorldIdentityMarker marker = readRequired(path, WorldIdentityMarker.class);
        if (!WorldIdentity.FORMAT_VERSION.equals(marker.formatVersion)
                || (!marker.hasWorldSeed && !marker.snapshot().known())) {
            throw new IOException("世界身份标记不完整或版本无法识别: " + path);
        }
        if (marker.instanceFormat != 0 && (marker.instanceFormat != 1 || marker.instanceId == null)) {
            throw new IOException("世界实例标记缺失或版本无法识别: " + path);
        }
        if (marker.instanceId != null) requireUuid(marker.instanceId, path);
        return marker;
    }

    private static <T> T readRequired(Path path, Class<T> type) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("世界身份文件不可读或不是普通文件: " + path);
        }
        try {
            T result = JsonUtil.readFile(path, type);
            if (result == null) throw new IOException("世界身份文件为空: " + path);
            return result;
        } catch (RuntimeException invalid) {
            throw new IOException("世界身份文件损坏: " + path, invalid);
        }
    }

    private static String requireUuid(String value, Path path) throws IOException {
        try {
            if (UUID.fromString(value).toString().equals(value)) return value;
        } catch (IllegalArgumentException ignored) {
            // 统一报出损坏文件的位置，不把异常 UUID 当成新世界。
        }
        throw new IOException("世界实例标识非法: " + path);
    }

    /**
     * 必须在加载任何世界运行状态前执行。liveSeed 取自原版已打开的世界，兼容首次
     * 启动时 level.dat 尚未写出以及版本升级重写 WorldGenSettings 的情况。
     * 先记录本地 UUID，后隔离旧状态，最后才更新全局标记。任何一步失败都向上抛，
     * 使下次启动仍根据旧标记继续处理尚未隔离的目录。
     */
    public static WorldIdentityMarker bind(P2PPaths paths, Path worldRoot, String worldName,
                                           long liveSeed) throws IOException {
        Path global = paths.worldIdentityMarker();
        Path local = worldRoot.resolve(INSTANCE_FILE);
        WorldIdentityMarker previous = read(global);
        WorldIdentity.Snapshot current = WorldIdentity.snapshot(worldRoot.resolve("level.dat"));
        List<Path> states = List.of(paths.durableChunkJournalDir(), paths.registryDir(),
                paths.exitTransactionsDir(), paths.exitPayloadsDir(), paths.metadataDir());
        for (Path state : states) {
            if (Files.notExists(state, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!Files.isDirectory(state, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("无法安全检查世界状态目录: " + state);
            }
            if (previous == null) {
                try (var children = Files.list(state)) {
                    if (children.findAny().isPresent()) {
                        throw new IOException("存在未标明所属世界的状态，请核对并恢复身份标记或移走旧目录: " + state);
                    }
                }
            }
        }
        String instance;
        if (Files.notExists(local, LinkOption.NOFOLLOW_LINKS)) {
            instance = UUID.randomUUID().toString();
            JsonUtil.writeFileAtomic(local, instance);
        } else {
            instance = requireUuid(readRequired(local, String.class), local);
        }
        // 人工恢复必须在任何区块 WAL、注册表和退出事务打开前完成。只接收当前实例的
        // 一次性指令，既不能让上个世界的指令作用于新世界，也不从共享环境读取它。
        Path request = paths.root().resolve("recovery.txt");
        boolean restore = false;
        boolean preferJournal = false;
        if (!Files.notExists(request, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(request, LinkOption.NOFOLLOW_LINKS) || Files.size(request) > 256
                    || previous == null || !instance.equals(previous.instanceId)
                    || (previous.hasWorldSeed && previous.worldSeed != liveSeed))
                throw new IOException("恢复指令无效或不属于当前世界 " + request);
            String action = Files.readString(request).strip();
            restore = action.equals("restore-world " + instance);
            preferJournal = action.equals("use-journal " + instance);
            if (!restore && !preferJournal) throw new IOException("恢复指令格式或实例不匹配 " + request);
            if (preferJournal) {
                // 管理员明确采用日志时也保留被舍弃的原文件，防止后续自动保存覆盖后无法追查。
                Files.copy(worldRoot.resolve("level.dat"), paths.root().resolve("level-before-recovery-" + UUID.randomUUID() + ".dat"));
            }
        }
        long now = System.currentTimeMillis();
        UUID namespace = previous == null ? UUID.randomUUID() : previous.registryNamespace;
        UUID recovery = previous == null ? null : previous.recoveryId;
        if (previous != null) {
            boolean replaced = restore || (previous.instanceId != null && !instance.equals(previous.instanceId));
            if (previous.hasWorldSeed) {
                replaced |= previous.worldSeed != liveSeed;
            } else if (previous.instanceId == null) {
                if (!current.known()) throw new IOException("旧身份标记缺少种子且无法核对 level.dat");
                replaced = !WorldIdentity.sameWorldStrict(previous.snapshot(), current);
            }
            if (replaced) {
                namespace = UUID.randomUUID();
                recovery = null;
                String label = previous.instanceId == null ? previous.snapshot().shortId()
                        : previous.instanceId.substring(0, 8);
                for (Path state : states) {
                    if (Files.notExists(state, LinkOption.NOFOLLOW_LINKS)) continue;
                    Path stale = Quarantine.quarantine(state, label, now);
                    if (stale == null) throw new IOException("世界状态目录隔离失败: " + state);
                    LOGGER.warn("世界已更换，保留旧状态目录: {} → {}", state, stale);
                }
            } else if (previous.instanceId == null) {
                LOGGER.warn("旧版世界标记首次绑定存档实例，同种子旧存档在升级前的替换无法追溯");
            }
        }
        WorldIdentityMarker marker = new WorldIdentityMarker();
        marker.instanceFormat = 1;
        marker.registryNamespace = namespace;
        marker.instanceId = instance;
        marker.recoveryId = recovery == null ? UUID.randomUUID() : recovery;
        marker.preferJournal = preferJournal;
        marker.formatVersion = WorldIdentity.FORMAT_VERSION;
        marker.identityHash = current.identityHash();
        marker.hasWorldSeed = true;
        marker.worldSeed = liveSeed;
        marker.worldName = worldName == null ? "" : worldName;
        marker.recordedAtEpochMillis = now;
        marker.save(global);
        if (restore || preferJournal) {
            Files.move(request, paths.root().resolve("recovery-" + UUID.randomUUID() + ".done"));
            LOGGER.warn("已归档一次性恢复指令，恢复代次={}，操作={}", marker.recoveryId,
                    restore ? "从世界存档重新导入" : "以现有日志为准");
        }
        return marker;
    }

    /** 原子落盘。 */
    public void save(Path path) throws IOException {
        JsonUtil.writeFileAtomic(path, this);
    }
}
