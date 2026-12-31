package imsng.player_to_player.env.pack;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipFile;

/** 单个容器的声明。只读取 fabric.mod.json 和 jars 明确引用的成员，分析阶段不装载模组类。 */
record FabricPackage(String id, Version version, String side, String hash, Set<String> provides,
                     List<Dependency> dependencies, List<FabricPackage> children, SimulationProfile.Scope scope) {
    record Dependency(String kind, String id, List<String> expressions, List<VersionPredicate> predicates) {
        boolean accepts(Version version) {
            return predicates.stream().anyMatch(rule -> rule.test(version));
        }
    }

    private static final class Budget {
        long bytes = 256L << 20;
        int count = 1024;
    }

    static FabricPackage read(Path jar, String hash) throws IOException {
        return read(jar, hash, 0, new Budget());
    }

    private static FabricPackage read(Path jar, String hash, int depth, Budget budget) throws IOException {
        if (depth > 8 || --budget.count < 0) throw new IOException("嵌套模组的层数或总数超限");
        try (var zip = new ZipFile(jar.toFile())) {
            var entry = zip.getEntry("fabric.mod.json");
            if (entry == null) return null;
            if (entry.getSize() < 0 || entry.getSize() > 1024 * 1024) throw new IOException("模组描述超过 1 MiB");
            JsonObject json;
            try (var input = zip.getInputStream(entry)) {
                byte[] data = input.readNBytes((int) entry.getSize() + 1);
                if (data.length != entry.getSize()) throw new IOException("模组描述长度异常");
                json = JsonUtil.parseObject(new String(data, StandardCharsets.UTF_8));
            }
            String id = PackRules.validateId(text(json.get("id")));
            Version version = Version.parse(text(json.get("version")));
            String side = imsng.player_to_player.env.ClientEnvironmentCompatibility.environment(json);
            var aliases = new TreeSet<String>();
            if (json.has("provides")) {
                for (var alias : json.getAsJsonArray("provides")) aliases.add(PackRules.validateId(text(alias)));
            }
            var dependencies = new ArrayList<Dependency>();
            boolean legacy = JsonUtil.getInt(json, "schemaVersion", 0) == 0;
            for (String field : List.of("depends", "breaks", "recommends", "conflicts", "suggests", "requires")) {
                if (!json.has(field) || (!legacy && field.equals("requires"))) continue;
                String kind = switch (field) {
                    case "requires" -> "depends";
                    case "conflicts" -> legacy ? "breaks" : "conflicts";
                    default -> field;
                };
                for (var item : json.getAsJsonObject(field).entrySet()) {
                    JsonElement value = item.getValue();
                    if (legacy && value.isJsonObject()) value = value.getAsJsonObject().get("version");
                    var versions = new ArrayList<String>();
                    if (value == null) versions.add("*");
                    else if (value.isJsonArray()) for (var v : value.getAsJsonArray()) versions.add(text(v));
                    else versions.add(text(value));
                    if (versions.isEmpty()) throw new IOException("依赖版本列表为空: " + item.getKey());
                    var predicates = new ArrayList<VersionPredicate>();
                    for (String v : versions) predicates.add(VersionPredicate.parse(v));
                    dependencies.add(new Dependency(kind, item.getKey(), List.copyOf(versions), List.copyOf(predicates)));
                }
            }
            var children = new ArrayList<FabricPackage>();
            if (json.has("jars")) {
                var seen = new HashSet<String>();
                for (JsonElement nested : json.getAsJsonArray("jars")) {
                    String file = text(nested.getAsJsonObject().get("file"));
                    if (!seen.add(file)) continue;
                    var part = zip.getEntry(file);
                    if (part == null || part.isDirectory() || part.getSize() < 0 || part.getSize() > budget.bytes)
                        throw new IOException(id + " 缺少或超大内嵌依赖 " + file);
                    budget.bytes -= part.getSize();
                    // 使用固定的私有临时文件名，不将 JAR 里的路径拼接到本地路径。
                    // ZipFile 按中央目录随机读取指定条目，避免为找一个描述展开全部游戏资源。
                    Path staged = Files.createTempFile("p2p-dependency-", ".jar");
                    try {
                        var digest = Sha256.newDigest();
                        try (var input = zip.getInputStream(part); var output = Files.newOutputStream(staged)) {
                            byte[] buffer = new byte[32768];
                            long left = part.getSize();
                            int n;
                            while ((n = input.read(buffer)) != -1) {
                                if ((left -= n) < 0) throw new IOException("内嵌模组超出声明大小");
                                output.write(buffer, 0, n);
                                digest.update(buffer, 0, n);
                            }
                            if (left != 0) throw new IOException("内嵌模组不完整");
                        }
                        FabricPackage child = read(staged, Sha256.toHex(digest.digest()), depth + 1, budget);
                        if (child != null) children.add(child);
                    } finally {
                        Files.deleteIfExists(staged);
                    }
                }
            }
            return new FabricPackage(id, version, side, hash, Set.copyOf(aliases), List.copyOf(dependencies),
                    List.copyOf(children), SimulationProfile.declaration(json));
        } catch (VersionParsingException | RuntimeException malformed) {
            throw new IOException("Fabric 模组描述或版本约束无效", malformed);
        }
    }

    private static String text(JsonElement item) throws IOException {
        if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()
                || item.getAsString().isBlank()) throw new IOException("Fabric 模组描述字段缺失或类型错误");
        return item.getAsString();
    }
}
