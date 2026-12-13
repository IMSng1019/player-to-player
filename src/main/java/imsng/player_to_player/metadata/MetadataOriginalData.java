package imsng.player_to_player.metadata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 原版独立服会在创建服务器线程之前写回刚解析的 WorldData。到 SERVER_STARTED 再读取
 * 该文件，模组私有字段、离线编辑和上次保存的标记可能已经丢失。复用原版持有的存档锁，
 * 在恢复决策完成前暂缓该存档的写入，保留磁盘上的原始 NBT 及其备份。
 */
public final class MetadataOriginalData {
    private static final Set<Path> DEFERRED = ConcurrentHashMap.newKeySet();
    /** 已由原版数据修复器迁移的旧格式键，避免每次存盘都重新写入旧生成器和维度信息。 */
    private static final Set<String> LEGACY = Set.of("RandomSeed", "Generator", "generatorName",
            "generatorVersion", "generatorOptions", "MapFeatures", "BonusChest", "DimensionData");

    private MetadataOriginalData() { }

    public static void deferSaves(Path worldRoot) {
        DEFERRED.add(worldRoot.toAbsolutePath().normalize());
    }

    public static boolean savesDeferred(Path worldRoot) {
        return !DEFERRED.isEmpty() && DEFERRED.contains(worldRoot.toAbsolutePath().normalize());
    }

    /** 只有在耐久恢复和运行对象应用都成功后才解锁。恢复失败导致的停服同样不得覆盖原件。 */
    public static void allowSaves(Path worldRoot) {
        DEFERRED.remove(worldRoot.toAbsolutePath().normalize());
    }

    /**
     * 此时原版已经完成主文件读取及必要的 level.dat_old 回退。只读被选中的主文件，
     * 不能合并上一版的数据，否则管理员主动删除的字段也会随备份回流。
     */
    public static CompoundTag take(Path worldRoot) throws IOException {
        Path file = worldRoot.resolve("level.dat");
        if (Files.notExists(file) && !savesDeferred(worldRoot)) return new CompoundTag();
        CompoundTag root = NbtIo.readCompressed(file, NbtAccounter.create(100L * 1024 * 1024));
        if (!root.contains("Data", Tag.TAG_COMPOUND)) throw new IOException("世界缺少 Data 复合标签 " + file);
        return root.getCompound("Data");
    }

    /**
     * 仅补齐原版无法识别的完整字段。现有值（含空复合标签）代表写入者的最新决定，
     * 不递归合并 Boss 列表、维度或模组数据，避免恢复已删除的条目。GameRules 会枚举
     * 当前注册表重新构建整个字典，缺席的扩展规则需要单独保留。
     */
    public static void preserve(CompoundTag target, CompoundTag prior) {
        for (String key : prior.getAllKeys()) {
            if (target.contains(key) || key.startsWith("__p2p") || key.equals(MetadataRecovery.DISK_TOKEN)
                    || LEGACY.contains(key)
                    || MetadataFieldPolicy.ownership(key) != MetadataAdapter.Ownership.PRESERVED) continue;
            target.put(key, prior.get(key).copy());
        }
        if (target.contains("GameRules", Tag.TAG_COMPOUND) && prior.contains("GameRules", Tag.TAG_COMPOUND)) {
            CompoundTag rules = target.getCompound("GameRules");
            CompoundTag oldRules = prior.getCompound("GameRules");
            for (String key : oldRules.getAllKeys()) {
                if (!rules.contains(key)) rules.put(key, oldRules.get(key).copy());
            }
        }
    }
}
