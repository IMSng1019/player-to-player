package imsng.player_to_player.registry;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 区块注册表的本地 JSON 后端（默认；Phase 1 起的既有行为，Phase 4 抽成
 * {@link RegistryStore} 实现，为 MySQL 后端让出插槽）。
 * <p>
 * 布局：{@code player-to-player/registry/<维度>.json}（维度名经
 * {@link P2PPaths#sanitize} 合法化），每个文件一个 {@code claims} 对象
 * （区块键 → 占用组 UUID），原子写防半写损坏。
 */
public final class JsonRegistryStore implements RegistryStore {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/registry");

    /** 持久化目录（{@code player-to-player/registry/}）。 */
    private final Path persistDir;

    public JsonRegistryStore(Path persistDir) {
        this.persistDir = persistDir;
    }

    @Override
    public Map<ChunkKey, UUID> load() {
        Map<ChunkKey, UUID> result = new HashMap<>();
        if (!Files.isDirectory(persistDir)) {
            return result; // 首次运行还没有注册表目录
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(persistDir, "*.json")) {
            for (Path file : stream) {
                loadFile(file, result);
            }
        } catch (IOException e) {
            LOGGER.error("区块注册表目录读取失败: {}", persistDir, e);
        }
        return result;
    }

    /** 读单个维度文件；单条坏记录跳过不中断。 */
    private void loadFile(Path file, Map<ChunkKey, UUID> into) {
        try {
            JsonObject root = JsonUtil.readFile(file, JsonObject.class);
            if (root == null || !root.has("claims") || !root.get("claims").isJsonObject()) {
                return;
            }
            JsonObject claimsObj = root.getAsJsonObject("claims");
            for (String keyString : claimsObj.keySet()) {
                try {
                    into.put(ChunkKey.parse(keyString),
                            UUID.fromString(claimsObj.get(keyString).getAsString()));
                } catch (Exception e) {
                    LOGGER.warn("跳过注册表坏记录: {} ({})", keyString, e.toString());
                }
            }
        } catch (Exception e) {
            LOGGER.warn("注册表文件读取失败，跳过: {}", file, e);
        }
    }

    private Path snapshotFile(String dimension) {
        String name = P2PPaths.sanitize(dimension);
        // 协议允许 256 字节的维度名。文件名还要给后缀和原子写的临时后缀留空间。
        // 只缩短文件名，JSON 里面仍按完整维度和坐标恢复，旧快照不需要迁移。
        if (name.getBytes(StandardCharsets.UTF_8).length + ".json.tmp".length() > 255) {
            name = "dim-" + Sha256.hex(dimension);
        }
        return persistDir.resolve(name + ".json");
    }

    /** 按最终文件分组原子写入，删除本轮已无占用的旧文件，防止重启复活已释放的占用。 */
    @Override
    public void save(Map<ChunkKey, UUID> snapshot) {
        // 冒号、斜杠都可能映射成下划线。多个维度落在同一文件时要合并完整键后一次写出，
        // 否则后写的一份会覆盖前一份。缓存每个维度的文件路径，避免逐区块重复转义。
        Map<String, Path> paths = new HashMap<>();
        Map<Path, Map<String, String>> byFile = new TreeMap<>();
        for (Map.Entry<ChunkKey, UUID> e : snapshot.entrySet()) {
            Path file = paths.computeIfAbsent(e.getKey().dimension(), this::snapshotFile);
            byFile.computeIfAbsent(file, ignored -> new TreeMap<>())
                    .put(e.getKey().asString(), e.getValue().toString());
        }
        try {
            Files.createDirectories(persistDir);
            List<Path> existing = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(persistDir, "*.json")) {
                stream.forEach(existing::add);
            }
            for (var e : byFile.entrySet()) {
                Path file = e.getKey();
                JsonObject root = new JsonObject();
                JsonObject claimsObj = new JsonObject();
                e.getValue().forEach(claimsObj::addProperty);
                root.add("claims", claimsObj);
                JsonUtil.writeFileAtomic(file, root);
                existing.remove(file.toAbsolutePath().normalize());
                existing.remove(file);
            }
            for (Path stale : existing) {
                // 该维度已无任何占用：删除旧文件（见方法 Javadoc）
                Files.deleteIfExists(stale);
            }
        } catch (IOException e) {
            LOGGER.error("区块注册表落盘失败: {}", persistDir, e);
            throw new IllegalStateException("区块注册表落盘失败: " + persistDir, e);
        }
    }

    @Override
    public String describe() {
        return "本地 JSON (" + persistDir + ")";
    }
}
