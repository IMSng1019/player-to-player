package imsng.player_to_player.runtime;

import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.env.EnvironmentUploadStore;
import imsng.player_to_player.util.Sha256;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 部分模组在加载时无条件重写自己的配置。时间戳、选项排列和根据本机算力生成的说明
 * 会被误报为服主更新，还会使预热实例在晋升时失效。只在本次启动的独立工作目录中
 * 恢复可确认的纯格式变化。下载源、发布清单、真实选项修改和运行期间的回传规则都不动。
 */
final class WorkerStartupConfigs {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/startup-config");
    private static final String VMP = "config/vmp.properties";
    private static final String PACKET_FIXER = "config/packetfixer.properties";
    private static final String C2ME = "config/c2me.toml";
    private static final int LIMIT = 64 * 1024;
    private static final Pattern TIMESTAMP = Pattern.compile(
            "#[A-Za-z]{3} [A-Za-z]{3} [0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} [^\\s]+ [0-9]{4}");
    // 只匹配生成器的浅层表。极深的自定义表不能让正则在启动线程递归到栈溢出。
    private static final Pattern TABLE = Pattern.compile("\\[([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+){0,7})\\]");
    private static final Pattern OPTION = Pattern.compile(
            "([A-Za-z0-9_]+)\\s*=\\s*(true|false|-?[0-9]+|\"[A-Za-z0-9_]+\")");

    private WorkerStartupConfigs() { }

    static void restoreFormatting(Path source, Path runtime, EnvironmentManifest installed) {
        for (String path : List.of(VMP, PACKET_FIXER, C2ME)) {
            var expected = installed.files().get(path);
            if (expected == null || expected.size() > LIMIT) continue;
            try {
                byte[] generated = read(runtime.resolve(path));
                if (generated == null) continue;
                String hash = Sha256.hex(generated);
                if (hash.equals(expected.sha256())) continue;
                byte[] original = read(source.resolve(path));
                if (original == null || original.length != expected.size()
                        || !Sha256.hex(original).equals(expected.sha256())) continue;
                var decoder = StandardCharsets.UTF_8.newDecoder();
                String before = decoder.decode(ByteBuffer.wrap(original)).toString();
                String after = decoder.decode(ByteBuffer.wrap(generated)).toString();
                if (!equivalent(path, before, after)) continue;
                // 复用写入时的路径复查和乐观版本检查。并发编辑会阻止替换，仍走后续完整复验。
                EnvironmentUploadStore.apply(runtime, List.of(path), path, hash, original);
            } catch (IOException | SecurityException unavailable) {
                // 不可读、被占用或编码不明时保留文件。此前的预热校验与冷启动回退照常执行。
                LOGGER.debug("无法复原启动时的配置格式，保留现有文件 {}", path, unavailable);
            }
        }
    }

    private static byte[] read(Path file) throws IOException {
        RuntimeInstallation.requireNoLinks(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = stream.readNBytes(LIMIT + 1);
            return data.length > LIMIT ? null : data;
        }
    }

    private static boolean equivalent(String path, String before, String after) {
        if (VMP.equals(path) || PACKET_FIXER.equals(path)) {
            // Properties.store 只在已知的生成器注释后插入日期。不能扫描任意日期行，
            // 它可能是管理员注释，甚至是上一行属性值的续行。
            boolean packet = PACKET_FIXER.equals(path);
            int date = packet ? 3 : 1;
            String[] a = before.split("\\r?\\n", date + 2), b = after.split("\\r?\\n", date + 2);
            if (a.length != date + 2 || b.length != a.length) return false;
            if (packet) {
                if (!a[0].equals("#Packet Fixer config file.") || !a[1].startsWith("#Default values ")
                        || !a[2].startsWith("#Max values ")) return false;
            } else if (!a[0].equals("#Configuration file for VMP")) return false;
            for (int i = 0; i < date; i++) if (!a[i].equals(b[i])) return false;
            return TIMESTAMP.matcher(a[date]).matches() && TIMESTAMP.matcher(b[date]).matches()
                    && a[date + 1].equals(b[date + 1]);
        }
        var settings = c2meOptions(before);
        return settings != null && settings.equals(c2meOptions(after));
    }

    private record Settings(Map<String, String> options, List<String> comments) { }

    /**
     * 仅识别 C2ME 第三版生成器的简单标量格式。保留表作用域和原始值，布尔值与同名字符串
     * 不能等价。复杂表达式、重复字段、多行字符串、表数组及其他格式一律不猜测其语义。
     */
    private static Settings c2meOptions(String input) {
        var values = new HashMap<String, String>();
        var comments = new ArrayList<String>();
        String section = "";
        for (String raw : input.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.equals("#")) continue;
            if (line.startsWith("#")) {
                // 默认值说明受计算机的内存和核心数影响。其他注释可能是管理员手写的，
                // 允许随选项搬动，但增删或改写时保留原文件，不能静默抹除。
                if (!line.startsWith("# (Default:")) comments.add(line);
                continue;
            }
            var table = TABLE.matcher(line);
            if (table.matches()) {
                section = table.group(1) + ".";
                if (values.put(section, "") != null) return null;
                continue;
            }
            var option = OPTION.matcher(line);
            if (!option.matches() || values.put(section + option.group(1), option.group(2)) != null) return null;
        }
        comments.sort(null);
        return "3".equals(values.get("version")) ? new Settings(values, comments) : null;
    }
}
