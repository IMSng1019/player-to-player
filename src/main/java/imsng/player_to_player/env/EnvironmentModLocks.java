package imsng.player_to_player.env;

import imsng.player_to_player.env.pack.PackPlan;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static imsng.player_to_player.env.ModPrefixResolver.Target.*;

/**
 * 服主明确选定的跨端同版要求。该小文件属于两边的启动清单，只记录允许下发的模块，
 * 不携带私有模组名和目录。即使内嵌库来自另一个外层模组，也要比较 Loader 最终选择的内容。
 */
record EnvironmentModLocks(Map<String, PackPlan.Pin> server, Map<String, PackPlan.Pin> client) {
    private static final int MAX_BYTES = 1024 * 1024;

    static byte[] encode(PackPlan plan) throws IOException {
        var locks = new EnvironmentModLocks(new TreeMap<>(plan.pins(PRIMARY_CLIENT)),
                new TreeMap<>(plan.pins(SECONDARY_CLIENT)));
        if (locks.server.isEmpty() && locks.client.isEmpty()) return null;
        byte[] bytes = JsonUtil.GSON.toJson(locks).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("跨端同版校验表过大");
        return bytes;
    }

    static List<String> check(Path path, EnvironmentManifest.Entry entry, String side,
                              Map<String, ClientEnvironmentCompatibility.LoadedMod> loaded) throws IOException {
        if (entry.size() > MAX_BYTES || Files.size(path) != entry.size()) throw new IOException("跨端同版校验表长度不符");
        byte[] bytes = Files.readAllBytes(path);
        if (!Sha256.hex(bytes).equals(entry.sha256())) throw new IOException("跨端同版校验表校验失败");
        try {
            var locks = JsonUtil.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), EnvironmentModLocks.class);
            var issues = new ArrayList<String>();
            (side.equals("server") ? locks.server : locks.client).forEach((id, expected) -> {
                var actual = loaded.get(id);
                if (actual == null || !expected.version().equals(actual.version()) || !expected.sha256().equals(actual.sha256()))
                    issues.add("跨端共享模组未加载或版本、内容不同 " + id + "，需要 " + expected.version());
            });
            return issues;
        } catch (RuntimeException invalid) {
            throw new IOException("跨端同版校验表无效", invalid);
        }
    }
}
