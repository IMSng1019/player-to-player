package imsng.player_to_player.runtime;

import imsng.player_to_player.util.Sha256;
import net.fabricmc.api.ModInitializer;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 明确启用的规模测试。所有源文件、模组、配置、资源和标记都在本轮 JUnit 临时目录生成。
 * 真实 Loader 解析依赖并调用每个入口，核对启动环境、配置和资源，部分样本还带内置数据包。
 * 只能检验规模与生命周期，不能替代具体整合包的 Mixin、方块实体和第三方存储兼容性验证。
 */
record SyntheticModPack(int count) {
    private static final int RESOURCE_BYTES = 64 << 10;
    private static final String TEMPLATE = """
            package p2pbulk;
            public final class Load%d implements net.fabricmc.api.ModInitializer {
                public void onInitialize() {
                    String id = "%s";
                    var loader = net.fabricmc.loader.api.FabricLoader.getInstance();
                    var root = loader.getGameDir();
                    try (var stream = getClass().getResourceAsStream("/assets/" + id + "/proof.bin")) {
                        String expected = java.nio.file.Files.readString(root.resolve("config/" + id + ".txt"));
                        String hash = java.util.HexFormat.of().formatHex(
                                java.security.MessageDigest.getInstance("SHA-256").digest(stream.readAllBytes()));
                        if (!expected.equals(id + "|" + hash) || !loader.isModLoaded(id))
                            throw new IllegalStateException("fixture mismatch " + id);
                        var dir = java.nio.file.Files.createDirectories(root.resolve("fixture-result"));
                        java.nio.file.Files.writeString(dir.resolve(id + ".ok"),
                                loader.getEnvironmentType().name() + "|" + expected);
                    } catch (Exception error) { throw new IllegalStateException(id, error); }
                }
            }
            """;

    SyntheticModPack {
        if (count < 0 || count > 512) throw new IllegalArgumentException("合成模组数量应为 0 至 512");
    }

    static SyntheticModPack requested() {
        return new SyntheticModPack(Integer.parseInt(System.getProperty("p2p.worker.syntheticMods", "0")));
    }

    private static String id(int index) { return String.format(Locale.ROOT, "p2p_scale_%03d", index); }

    private static byte[] resource(int index) {
        byte[] result = new byte[RESOURCE_BYTES];
        new Random(0x152024L + index).nextBytes(result);
        return result;
    }

    void generate(Path temporary, Path environment) throws Exception {
        if (count == 0) return;
        var files = Files.createDirectory(temporary.resolve("synthetic-sources"));
        var classes = Files.createDirectory(temporary.resolve("synthetic-classes"));
        var loader = Path.of(ModInitializer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var arguments = new ArrayList<>(List.of("--release", "17", "-proc:none", "-encoding", "UTF-8",
                "-classpath", loader.toString(), "-d", classes.toString()));
        for (int i = 0; i < count; ++i) {
            var source = files.resolve("Load" + i + ".java");
            Files.writeString(source, String.format(Locale.ROOT, TEMPLATE, i, id(i)), StandardCharsets.UTF_8);
            arguments.add(source.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)));
        for (int i = 0; i < count; ++i) {
            String id = id(i);
            var resource = resource(i);
            Files.writeString(environment.resolve("config/" + id + ".txt"), id + "|" + Sha256.hex(resource),
                    StandardOpenOption.CREATE_NEW);
            var path = environment.resolve("mods/" + id + ".jar");
            try (var jar = new JarOutputStream(Files.newOutputStream(path, StandardOpenOption.CREATE_NEW))) {
                // 每八个样本构成一个依赖组，根模组额外携带独立命名空间的物品标签。
                String prerequisite = i % 8 == 0 ? "fabricloader" : id(i - i % 8);
                String descriptor = String.format(Locale.ROOT, """
                        {"schemaVersion":1,"id":"%s","version":"1.0.0","environment":"server",
                        "entrypoints":{"main":["p2pbulk.Load%d"]},"depends":{"%s":"*"}}
                        """, id, i, prerequisite);
                put(jar, "fabric.mod.json", descriptor.getBytes(StandardCharsets.UTF_8));
                String name = "p2pbulk/Load" + i + ".class";
                put(jar, name, Files.readAllBytes(classes.resolve(name)));
                put(jar, "assets/" + id + "/proof.bin", resource);
                if (i % 8 == 0)
                    put(jar, "data/" + id + "/tags/items/fixture.json", """
                            {"replace":false,"values":["minecraft:stone"]}
                            """.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static void put(JarOutputStream output, String name, byte[] bytes) throws IOException {
        output.putNextEntry(new JarEntry(name));
        output.write(bytes);
        output.closeEntry();
    }

    void addBuiltinPacks(ListTag enabled) {
        if (count == 0) return;
        for (int i = 0; i < count; i += 8) enabled.add(StringTag.valueOf(id(i)));
        enabled.subList(2, enabled.size()).sort(Comparator.comparing(Tag::getAsString));
    }

    void verify(Path working) throws IOException {
        if (count == 0) return;
        for (int i = 0; i < count; ++i) {
            var marker = working.resolve("fixture-result/" + id(i) + ".ok");
            assertEquals("SERVER|" + id(i) + "|" + Sha256.hex(resource(i)), Files.readString(marker));
        }
        System.out.printf(Locale.ROOT, "synthetic_mods_verified=%d data_packs=%d resource_bytes=%d%n",
                count, (count + 7) / 8, count * RESOURCE_BYTES);
    }
}
