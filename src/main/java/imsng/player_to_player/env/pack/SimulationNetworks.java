package imsng.player_to_player.env.pack;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.Sha256;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 服主指定的设备网络键。只描述从哪些方块实体读取哪些标量字段，不执行脚本或反射模组对象。
 * 离线工具不依赖 MC 类路径，计算侧的 NBT 提取另在世界线程完成。
 */
public final class SimulationNetworks {
    public static final String FILE = ".p2p-simulation-networks.json";
    public static final SimulationNetworks EMPTY = new SimulationNetworks(Map.of());
    private static final int MAX_BYTES = 64 * 1024;
    private final Map<String, Map<String, List<String>>> definitions;

    private SimulationNetworks(Map<String, Map<String, List<String>>> definitions) {
        this.definitions = Collections.unmodifiableMap(definitions);
    }

    public Map<String, Map<String, List<String>>> definitions() { return definitions; }
    public boolean isEmpty() { return definitions.isEmpty(); }

    static SimulationNetworks parse(JsonReader reader) throws IOException {
        var result = new TreeMap<String, Map<String, List<String>>>();
        int count = 0;
        reader.beginObject();
        while (reader.hasNext()) {
            String family = id(reader.nextName());
            var types = new TreeMap<String, List<String>>();
            reader.beginObject();
            int arity = -1;
            while (reader.hasNext()) {
                if (++count > 64) throw new IOException("设备网络最多 64 个类型映射");
                String type = id(reader.nextName());
                var paths = new ArrayList<String>();
                reader.beginArray();
                while (reader.hasNext()) {
                    if (paths.size() >= 4 || reader.peek() != JsonToken.STRING)
                        throw new IOException("网络键需要一至四个路径字符串");
                    String path = reader.nextString();
                    if (path.length() > 128 || !path.matches("[a-zA-Z0-9_:-]+(?:[.][a-zA-Z0-9_:-]+){0,7}")
                            || paths.contains(path)) throw new IOException("网络键路径非法或重复");
                    paths.add(path);
                }
                reader.endArray();
                if (paths.isEmpty() || arity != -1 && arity != paths.size())
                    throw new IOException("同类设备网络必须指定等长的非空键 " + family);
                arity = paths.size();
                if (types.put(type, List.copyOf(paths)) != null)
                    throw new IOException("重复的设备网络类型 " + type);
            }
            reader.endObject();
            if (types.isEmpty() || result.put(family, Collections.unmodifiableMap(types)) != null)
                throw new IOException("设备网络类型表为空或重复 " + family);
        }
        reader.endObject();
        var rules = new SimulationNetworks(result);
        if (rules.encode().length > MAX_BYTES) throw new IOException("设备网络规则超过 64 KiB");
        return rules;
    }

    private static String id(String id) throws IOException {
        if (id.length() > 160 || !id.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IOException("设备网络和方块实体都需要完整的命名空间标识");
        return id;
    }

    public byte[] encode() {
        return JsonUtil.GSON.toJson(definitions).getBytes(StandardCharsets.UTF_8);
    }

    /** 永远不采纳工作目录中没有清单证据的规则，包括上一个世界或预热实例的遗留文件。 */
    public static SimulationNetworks installed(Path directory, EnvironmentManifest manifest) throws IOException {
        var entry = manifest.files().get(FILE);
        if (entry == null) return EMPTY;
        Path path = directory.resolve(FILE);
        ManagedPath.check(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || entry.size() > MAX_BYTES || Files.size(path) != entry.size())
            throw new IOException("设备网络规则缺失或长度不符");
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length != entry.size() || !Sha256.hex(bytes).equals(entry.sha256()))
                throw new IOException("设备网络规则与发布清单不一致");
            try (var reader = new JsonReader(new StringReader(new String(bytes, StandardCharsets.UTF_8)))) {
                var rules = parse(reader);
                if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("设备网络规则含多余字段");
                return rules;
            } catch (IllegalStateException invalid) {
                throw new IOException("设备网络规则格式不正确", invalid);
            }
        }
    }
}
