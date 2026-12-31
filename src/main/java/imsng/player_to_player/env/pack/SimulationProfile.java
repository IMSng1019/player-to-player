package imsng.player_to_player.env.pack;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

import static imsng.player_to_player.env.ModPrefixResolver.Target.PRIMARY_CLIENT;

/**
 * 计算角色的执行约束，在中心分析 JAR 时生成。按安装包的实际字节判定，不靠名称猜测玩法，
 * 不尝试反射第三方静态字段。顶层声明对其携带的库负责，已解析子模组声明的更严格限制仍生效。
 */
public record SimulationProfile(Map<String, Scope> modules) {
    public static final String DECLARATION = "player_to_player:simulation";
    public enum Scope {
        CHUNK, SHARED, SINGLE, UNKNOWN, HASH_CHANGED;

        static Scope parse(String text) throws IOException {
            return switch (text) {
                case "chunk" -> CHUNK;
                case "shared" -> SHARED;
                case "single" -> SINGLE;
                default -> throw new IOException("计算范围只能是 chunk、shared 或 single");
            };
        }

        /** 服主可补充未声明的范围或收紧约束，不能把明确需要全服单例的包改成局部。 */
        Scope constrain(Scope rule) {
            if (rule == null || rule == UNKNOWN) return this;
            if (this == HASH_CHANGED || rule == HASH_CHANGED) return HASH_CHANGED;
            if (this == SINGLE || rule == SINGLE) return SINGLE;
            if (this == SHARED || rule == SHARED) return SHARED;
            return rule;
        }
    }

    public SimulationProfile {
        modules = Collections.unmodifiableMap(new TreeMap<>(modules));
    }

    static Scope declaration(JsonObject metadata) throws IOException {
        var custom = metadata.get("custom");
        if (custom == null || !custom.isJsonObject() || !custom.getAsJsonObject().has(DECLARATION))
            return Scope.UNKNOWN;
        var field = custom.getAsJsonObject().get(DECLARATION);
        if (!field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString())
            throw new IOException(DECLARATION + " 必须是字符串");
        return Scope.parse(field.getAsString());
    }

    static SimulationProfile inspect(Map<String, PackPlan.Artifact> artifacts, Map<String, FabricPackage> resolved,
                                     PackRules rules) {
        Map<String, Scope> modules = new TreeMap<>();
        // 服主已对某个 ID 做过精确审核时，新 JAR 自己声称兼容也不能替代这份审核。
        var pinned = new java.util.HashSet<String>();
        for (String key : rules.simulationScopes().keySet()) pinned.add(key.substring(0, key.indexOf('@')));
        for (var entry : artifacts.entrySet()) {
            var artifact = entry.getValue();
            if (!artifact.roles().contains(PRIMARY_CLIENT)) continue;
            String id = artifact.id();
            if (id.isEmpty()) {
                // 无 Fabric 描述的普通库不能证明只读；仅列出本机路径，不放入下发包。
                modules.put(entry.getKey(), Scope.UNKNOWN);
                continue;
            }
            var mod = resolved.get(id);
            Scope scope = mod != null ? mod.scope() : Scope.UNKNOWN;
            if (scope == Scope.UNKNOWN && (id.equals("player_to_player") || id.equals("fabric-api")))
                scope = Scope.CHUNK;
            Scope approved = rules.simulationScopes().get(id + "@" + artifact.sha256());
            modules.put(id, approved == null && pinned.contains(id) ? Scope.HASH_CHANGED : scope.constrain(approved));
        }
        resolved.forEach((id, mod) -> {
            // 只考虑最终被该角色解析到的版本，不让未选用的内嵌备选强制全服降级。
            var approved = rules.simulationScopes().get(id + "@" + mod.hash());
            var scope = approved == null && pinned.contains(id) ? Scope.HASH_CHANGED : mod.scope().constrain(approved);
            if (scope != Scope.UNKNOWN) modules.merge(id, scope, Scope::constrain);
        });
        return new SimulationProfile(modules);
    }

    /** 返回首个需要合组的原因，诊断用完整列表在本地 environment-report.json。 */
    public String restriction(boolean automaticCompatibility, boolean sharedWorldDocuments) {
        for (var entry : modules.entrySet()) {
            Scope scope = entry.getValue();
            if (scope == Scope.SINGLE || scope == Scope.HASH_CHANGED || scope == Scope.SHARED && !sharedWorldDocuments
                    || scope == Scope.UNKNOWN && automaticCompatibility)
                return entry.getKey() + "=" + scope;
        }
        return "";
    }
}
