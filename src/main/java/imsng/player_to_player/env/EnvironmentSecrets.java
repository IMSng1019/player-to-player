package imsng.player_to_player.env;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 路径排除和角色归属之外的兜底。混合用途的配置不能直接删字段后运行，避免改变
 * 模组语义；识别到常见凭据时阻止新版本发布，只报告相对路径，绝不打印值。
 * 未识别的字段、二进制和外部服务的自定义格式仍需服主通过排除表处理。
 */
final class EnvironmentSecrets {
    static final class PrivateConfig extends IOException {
        PrivateConfig(String path) {
            super("配置疑似包含私有凭据，已阻止发布，请排除该路径或提供脱敏配置 " + path);
        }
    }

    private static final Set<String> EXTENSIONS = Set.of(
            "json", "json5", "jsonc", "toml", "yml", "yaml", "properties", "conf", "cfg", "ini", "xml");
    private static final Pattern FIELD = Pattern.compile(
            "(?i)(?:^|[\\s\\[\\{,.;<])['\"]?(?:(?:api|private|secret)[_.-]?key|(?:db|database|mysql|rcon)?[_.-]?"
                    + "(?:password|passwd|passphrase)|(?:access|refresh|auth|bot|discord|bearer)?[_.-]?token|"
                    + "(?:client|app|jwt)?[_.-]?secret|(?:discord[_.-]?)?webhook(?:[_.-]?url)?)"
                    + "['\"]?[ \\t]{0,64}[:=>][ \\t\\r\\n]{0,64}([^\\s]{1,16})");
    private static final Pattern KEY = Pattern.compile("-----BEGIN (?:[A-Z ]{1,32})?PRIVATE KEY-----");
    private static final int OVERLAP = 256;

    private EnvironmentSecrets() { }

    static boolean applicable(String path) {
        String name = path.toLowerCase(Locale.ROOT);
        if (name.startsWith("assets/") || name.startsWith("resourcepacks/") || name.contains("/datapacks/")) return false;
        int dot = name.lastIndexOf('.');
        return dot > name.lastIndexOf('/') && EXTENSIONS.contains(name.substring(dot + 1));
    }

    static void check(String path, Path content) throws IOException {
        if (!applicable(path)) return;
        try (var input = Files.newInputStream(content, LinkOption.NOFOLLOW_LINKS)) {
            if (sensitive(input)) throw new PrivateConfig(path);
        }
    }

    static boolean rejected(String path, byte[] bytes) {
        if (bytes == null || !applicable(path)) return false;
        try { return sensitive(new ByteArrayInputStream(bytes)); }
        catch (IOException unreadable) { return true; }
    }

    private static boolean sensitive(InputStream source) throws IOException {
        var input = new BufferedInputStream(source);
        input.mark(2);
        int first = input.read(), second = input.read();
        input.reset();
        boolean utf16 = (first == 0xfe && second == 0xff) || (first == 0xff && second == 0xfe);
        var reader = new InputStreamReader(input, utf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
        // 按固定大小窗口扫描。最后一段留到下一轮，避免被切开的空字符串或字段名产生误判。
        char[] buffer = new char[16384];
        int carry = 0;
        while (true) {
            int count = reader.read(buffer, carry, buffer.length - carry);
            int size = carry + Math.max(0, count);
            String text = new String(buffer, 0, size);
            if (KEY.matcher(text).find()) return true;
            var match = FIELD.matcher(text);
            while (match.find()) {
                if (count >= 0 && match.start() >= size - OVERLAP) break;
                String value = match.group(1);
                if (value.startsWith("\"\"") || value.startsWith("''") || value.startsWith("</")
                        || value.matches("(?i)null([,}\\]].*)?")) continue;
                return true;
            }
            if (count < 0) return false;
            carry = Math.min(size, OVERLAP);
            System.arraycopy(buffer, size - carry, buffer, 0, carry);
        }
    }
}
