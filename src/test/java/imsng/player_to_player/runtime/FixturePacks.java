package imsng.player_to_player.runtime;

import imsng.player_to_player.env.ClientEnvironmentCompatibility;
import imsng.player_to_player.util.JsonUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;

/**
 * 仅用于没有真实中心世界的发行计算服夹具。沿声明的内嵌位置发现物理服务端资源，
 * 避免只看顶层 JAR 造成 DataPacks 假阳性。不修改运行时中心清单及原版加载校验。
 */
final class FixturePacks {
    private final Set<String> packs = new TreeSet<>();
    private long remaining = 256L << 20;
    private int entries = 4096;

    static Set<String> read(Path mods) throws IOException {
        var scan = new FixturePacks();
        try (var paths = Files.list(mods)) {
            for (Path file : paths.sorted().filter(p -> p.toString().endsWith(".jar")).toList()) {
                if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) scan.inspect(file, 0);
            }
        }
        return scan.packs;
    }

    private void inspect(Path file, int depth) throws IOException {
        if (depth > 8 || --entries < 0) throw new IOException("测试夹具的内嵌模组超过预算");
        try (var jar = new JarFile(file.toFile(), false)) {
            var descriptor = jar.getEntry("fabric.mod.json");
            if (descriptor == null) return;
            if (descriptor.getSize() < 0 || descriptor.getSize() > 1024 * 1024)
                throw new IOException("测试模组描述过大");
            com.google.gson.JsonObject metadata;
            try (var input = jar.getInputStream(descriptor)) {
                var bytes = input.readNBytes((int)descriptor.getSize() + 1);
                if (bytes.length != descriptor.getSize()) throw new IOException("模组描述长度错误");
                metadata = JsonUtil.parseObject(new String(bytes, StandardCharsets.UTF_8));
            }
            if (ClientEnvironmentCompatibility.environment(metadata).equals("client")) return;
            if (jar.stream().anyMatch(entry -> entry.getName().startsWith("data/")))
                packs.add(metadata.get("id").getAsString());
            if (!metadata.has("jars")) return;
            for (var nested : metadata.getAsJsonArray("jars")) {
                var member = jar.getEntry(nested.getAsJsonObject().get("file").getAsString());
                if (member == null || member.getSize() < 0 || member.getSize() > remaining)
                    throw new IOException("测试模组缺失内嵌依赖或资源过大");
                remaining -= member.getSize();
                // 使用本机随机文件名，不把归档内声明的路径当作本地路径。
                Path temporary = Files.createTempFile("p2p-fixture-", ".jar");
                try {
                    try (var in = jar.getInputStream(member); var out = Files.newOutputStream(temporary)) {
                        byte[] block = new byte[32768];
                        long left = member.getSize();
                        for (int n; (n = in.read(block)) >= 0;) {
                            if ((left -= n) < 0) throw new IOException("内嵌模组长度不符");
                            out.write(block, 0, n);
                        }
                        if (left != 0) throw new IOException("内嵌模组已截断");
                    }
                    inspect(temporary, depth + 1);
                } finally { Files.deleteIfExists(temporary); }
            }
        }
    }
}
