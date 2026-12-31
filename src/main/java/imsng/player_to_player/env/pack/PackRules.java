package imsng.player_to_player.env.pack;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import imsng.player_to_player.env.ModPrefixResolver.Target;
import imsng.player_to_player.util.ManagedPath;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

/**
 * 跨 JVM 共用的服主策略。与会自动补齐默认值的总配置分开存放，出现拼写错误、
 * 重复键和损坏内容时不回退到更宽松的规则。文件只由服主维护，不进入下载目录。
 */
public record PackRules(Map<String, Set<Target>> modRoles, Map<String, Set<Target>> pathRoles,
                        Map<String, String> pathOwners, Map<String, String> packOwners,
                        Set<String> lockstepMods, boolean shareUnknownConfigs,
                        Map<String, SimulationProfile.Scope> simulationScopes, SimulationNetworks simulationNetworks) {
    public static final String FILE = "environment-rules.json";

    public static PackRules load(Path file) throws IOException {
        ManagedPath.check(file.getParent());
        ManagedPath.check(file);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return parse("{}");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1024 * 1024)
            throw new IOException(FILE + " 必须是 1 MiB 以内的普通文件");
        return parse(Files.readString(file));
    }

    public static PackRules parse(String body) throws IOException {
        Map<String, Set<Target>> mods = new TreeMap<>(), paths = new TreeMap<>();
        Map<String, String> owners = new TreeMap<>(), packs = new TreeMap<>();
        Set<String> pins = new TreeSet<>(), fields = new HashSet<>();
        Map<String, SimulationProfile.Scope> scopes = new TreeMap<>();
        // 兼容未编写规则的旧整合包。已识别的私有归属和全局排除始终优先于此开关。
        boolean share = true;
        SimulationNetworks networks = SimulationNetworks.EMPTY;
        try (var reader = new JsonReader(new StringReader(body))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String field = reader.nextName();
                if (!fields.add(field)) throw new IOException(FILE + " 重复字段 " + field);
                switch (field) {
                    case "modRoles", "pathRoles", "pathOwners" -> {
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String name = reader.nextName();
                            if (field.equals("modRoles")) {
                                String[] key = name.split("@", 2);
                                validateId(key[0]);
                                if (key.length > 1 && key[1].isBlank()) throw new IOException("缺少模组版本 " + name);
                                if (mods.putIfAbsent(name, targets(reader)) != null) throw new IOException("重复模组 " + name);
                            } else {
                                String path = validatePath(name);
                                if (paths.containsKey(path) || owners.containsKey(path)) throw new IOException("重复路径 " + path);
                                if (field.equals("pathOwners")) {
                                    if (path.equals("mods") || path.startsWith("mods/") && path.lastIndexOf('/') == 4
                                            && path.endsWith(".jar"))
                                        throw new IOException("顶层模组请使用 modRoles 指定角色 " + path);
                                    owners.put(path, validateId(string(reader)));
                                } else paths.put(path, targets(reader));
                            }
                        }
                        reader.endObject();
                    }
                    case "packOwners" -> {
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String name = reader.nextName();
                            if (name.isBlank() || packs.putIfAbsent(name, validateId(string(reader))) != null)
                                throw new IOException("空白或重复的数据包 ID " + name);
                        }
                        reader.endObject();
                    }
                    case "lockstepMods" -> {
                        reader.beginArray();
                        while (reader.hasNext()) pins.add(validateId(string(reader)));
                        reader.endArray();
                    }
                    case "simulationNetworks" -> networks = SimulationNetworks.parse(reader);
                    case "simulationScopes" -> {
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String key = reader.nextName();
                            // 相同的模组版本号也可能对应多份不同的 JAR。更新后必须重新评估。
                            if (!key.matches("[a-z][a-z0-9_-]{1,63}@[0-9a-f]{64}"))
                                throw new IOException("计算范围必须绑定 模组ID@SHA-256");
                            if (scopes.putIfAbsent(key, SimulationProfile.Scope.parse(string(reader))) != null)
                                throw new IOException("重复的计算范围 " + key);
                        }
                        reader.endObject();
                    }
                    case "shareUnknownConfigs" -> share = reader.nextBoolean();
                    default -> throw new IOException(FILE + " 未知字段 " + field);
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("规则文件含额外内容");
        } catch (RuntimeException invalid) {
            throw new IOException(FILE + " 字段格式错误", invalid);
        }
        return new PackRules(Map.copyOf(mods), Map.copyOf(paths), Map.copyOf(owners), Map.copyOf(packs),
                Set.copyOf(pins), share, Map.copyOf(scopes), networks);
    }

    private static String string(JsonReader in) throws IOException {
        if (in.peek() != JsonToken.STRING) throw new IOException("期望字符串 " + in.getPath());
        return in.nextString();
    }

    private static Set<Target> targets(JsonReader in) throws IOException {
        var result = EnumSet.noneOf(Target.class);
        in.beginArray();
        while (in.hasNext()) {
            String name = string(in);
            result.add(switch (name) {
                case "server" -> Target.SERVER;
                case "proxy_server" -> Target.PROXY_SERVER;
                case "server_client" -> Target.PRIMARY_CLIENT;
                case "client" -> Target.SECONDARY_CLIENT;
                default -> throw new IOException("未知角色 " + name);
            });
        }
        in.endArray();
        return Set.copyOf(result);
    }

    static String validateId(String id) throws IOException {
        if (!id.matches("[a-z][a-z0-9_-]{1,63}")) throw new IOException("无效 Fabric 模组 ID " + id);
        return id;
    }

    private static String validatePath(String value) throws IOException {
        String path = value.toLowerCase(Locale.ROOT);
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.contains("\\") || path.contains(":") || path.indexOf('*') >= 0 || path.chars().anyMatch(Character::isISOControl))
            throw new IOException("请使用无通配符的相对路径 " + value);
        for (String part : path.split("/", -1)) {
            if (part.isBlank() || part.endsWith(".") || part.endsWith(" ")) throw new IOException("非法路径 " + value);
        }
        return path;
    }
}
