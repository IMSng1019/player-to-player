package imsng.player_to_player.metadata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import imsng.player_to_player.env.WorldSavedData;
import imsng.player_to_player.world.WorldIdentity;
import imsng.player_to_player.world.WorldIdentityMarker;
import imsng.player_to_player.util.Quarantine;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Set;

/**
 * 世界打开之前的元数据安装器。调用者必须先确认旧计算进程已经退出；运行中的世界
 * 只能经过 MetadataClient 的服务器线程应用入口，不能替换它正在保存的 level.dat。
 */
public final class MetadataFiles {
    /** 本地计算存档的归属凭证，不写入原版 Data，也不从环境目录继承。 */
    public static final String CACHE_IDENTITY = ".p2p-cache-identity";
    private static final Set<String> LOCAL_ONLY = Set.of("level.dat", "level.dat_old", "session.lock",
            "playerdata", CACHE_IDENTITY, WorldIdentityMarker.INSTANCE_FILE,
            WorldSavedData.INDEX, WorldSavedData.CONFLICTS);

    private MetadataFiles() { }

    public static String prepareSave(Path environmentWorld, Path saveWorld,
                                     MetadataSnapshot snapshot, long epochMillis) throws IOException {
        return prepareSave(environmentWorld, saveWorld, snapshot, epochMillis, null);
    }

    /**
     * 首次准备允许整体隔离错配目录；第二次刷新时玩家 NBT 已安装，此时任一身份变化
     * 都必须终止启动，不能在旧会话里直接换成另一个世界或丢弃已经安装的玩家状态。
     */
    public static String prepareSave(Path environmentWorld, Path saveWorld, MetadataSnapshot snapshot,
                                     long epochMillis, MetadataLineage prepared) throws IOException {
        CompoundTag authoritative = snapshot.data();
        MetadataLineage lineage = validateIdentity(snapshot.worldId(), authoritative);
        if (!authoritative.contains("Time", Tag.TAG_LONG)) throw new IOException("启动快照缺少有效的 Time");
        Path environment = environmentWorld.toAbsolutePath().normalize();
        Path save = saveWorld.toAbsolutePath().normalize();
        requireNoLinks(environment); requireNoLinks(save);
        if (environment.startsWith(save) || save.startsWith(environment))
            throw new IOException("环境资源与运行存档目录不得重叠");
        Path levelDat = save.resolve("level.dat");
        Path marker = save.resolve(CACHE_IDENTITY);
        byte[] expected = (snapshot.worldId() + "\n" + lineage.instanceId() + "\n" + lineage.recoveryId())
                .getBytes(StandardCharsets.US_ASCII);
        // 缺少标记的旧版目录即使生成参数相同也无法确认进度归属，只保留隔离副本。
        boolean sameWorld = matchesMarker(marker, expected)
                && Files.isRegularFile(levelDat, LinkOption.NOFOLLOW_LINKS)
                && WorldIdentity.ofLevelDatFile(levelDat).filter(snapshot.worldId()::equals).isPresent();
        if (prepared != null && (!prepared.equals(lineage) || !sameWorld))
            throw new IOException("准备期间世界实例、恢复代次或本地缓存已经变化，请重新连接");
        CompoundTag root = new CompoundTag();
        CompoundTag local = new CompoundTag();
        if (sameWorld) {
            root = NbtIo.readCompressed(levelDat, NbtAccounter.create(64L * 1024 * 1024));
            local = root.getCompound("Data");
        } else {
            if (Files.exists(save, LinkOption.NOFOLLOW_LINKS)) Quarantine.quarantine(save, "metadata-world", epochMillis);
            Files.createDirectories(save);
            // 保留既有环境资源/SavedData启动流程，但世界元数据和玩家文件不允许再走骨架复制。
            if (Files.isDirectory(environment)) {
                try (var files = Files.walk(environment)) {
                    for (Path source : files.toList()) {
                        requireNoLinks(source);
                        Path relative = environment.relativize(source);
                        if (relative.getNameCount() > 0 && LOCAL_ONLY.contains(
                                relative.getName(0).toString().toLowerCase(java.util.Locale.ROOT))) continue;
                        Path target = save.resolve(relative);
                        if (Files.isDirectory(source)) Files.createDirectories(target);
                        else if (Files.isRegularFile(source)) {
                            Files.createDirectories(target.getParent()); Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
                WorldSavedData.recordInitial(save);
            }
        }
        // 对扩展字段应用明确声明的启动适配器；玩家与模拟时钟的所有权仍由统一策略守门。
        authoritative = MetadataRuntime.startupData(local, authoritative);
        for (String key : Set.copyOf(authoritative.getAllKeys())) if (key.startsWith("__p2p")) authoritative.remove(key);
        root.put("Data", authoritative);
        Files.createDirectories(save);
        Path temporary = Files.createTempFile(save, ".metadata-", ".tmp");
        try {
            NbtIo.writeCompressed(root, temporary);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            try { Files.move(temporary, levelDat, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, levelDat, StandardCopyOption.REPLACE_EXISTING); }
            // 旧缓存的后备文件也必须更新，否则原版读取失败会回退到过期的全局状态。
            Files.copy(levelDat, save.resolve("level.dat_old"), StandardCopyOption.REPLACE_EXISTING);
            // 新目录完成安装后才写标记。若进程中途退出，缺失或截断的凭证不能放行旧状态。
            if (!sameWorld) Files.write(marker, expected, StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC);
        } finally { Files.deleteIfExists(temporary); }
        return snapshot.worldId();
    }

    private static boolean matchesMarker(Path marker, byte[] expected) throws IOException {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return false;
        try (var input = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
            return Arrays.equals(expected, input.readNBytes(expected.length + 1));
        }
    }

    /** 在落盘或启动前分别核对世界实例、恢复代次与生成参数，不能仅信任缓存目录名。 */
    public static void validateIdentity(MetadataSnapshot snapshot) throws IOException {
        validateIdentity(snapshot.worldId(), snapshot.data());
    }

    private static MetadataLineage validateIdentity(String worldId, CompoundTag data) throws IOException {
        CompoundTag root = new CompoundTag(); root.put("Data", data);
        if (WorldIdentity.ofLevelData(root).filter(worldId::equals).isEmpty())
            throw new IOException("元数据快照世界身份与生成设置不一致");
        return MetadataLineage.require(data);
    }

    private static void requireNoLinks(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("世界元数据路径不得经过符号链接: " + path);
        }
    }
}
