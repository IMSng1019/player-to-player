package imsng.player_to_player.tools;

import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.Sha256;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 仅供 Gradle 的 testKit 使用，不进入游戏 JAR。以本次重映射文件和本版说明为入口，
 * 只沿本地文档链接收集 Markdown 与截图，绝不扫描运行目录或把整个项目打进分发包。
 */
public final class TrialKit {
    private static final Pattern LINK = Pattern.compile("\\]\\(([^)]+)\\)");
    // 仅把精确指向仓库测试源码的导航链接转成文字。既不读取源码，也不放宽文档目录边界。
    private static final Pattern TEST_SOURCE = Pattern.compile(
            "(?<!!)\\[([^\\[\\]\\r\\n]+)]\\(((?:\\.\\./)+)(src/test/java/imsng/player_to_player/"
                    + "(?:[A-Za-z_][A-Za-z0-9_]*/)*[A-Za-z_][A-Za-z0-9_]*\\.java)\\)");
    private static final Pattern RELEASE_SUM = Pattern.compile("(?m)^\\| SHA-256 \\| `([0-9a-f]{64})` \\|\\r?$");

    private TrialKit() { }

    public static void main(String[] args) throws IOException {
        if (args.length != 4) throw new IllegalArgumentException("需要重映射文件、版本说明、许可证和输出位置");
        assemble(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
    }

    static void assemble(Path jar, Path notes, Path license, Path output) throws IOException {
        Path release = notes.toAbsolutePath().normalize();
        Path docs = release.getParent();
        var files = new TreeMap<String, byte[]>();
        String jarName = jar.getFileName().toString();
        if (!jarName.matches("player_to_player-[A-Za-z0-9.+_-]+\\.jar")) throw new IOException("无效的模组文件名");
        files.put(jarName, Files.readAllBytes(jar));
        files.put("LICENSE", Files.readAllBytes(license));

        var pending = new ArrayDeque<Path>();
        pending.add(release);
        pending.add(docs.resolve("FIELD_TEST.md"));
        ManagedPath.check(docs);
        while (!pending.isEmpty()) {
            Path file = pending.removeFirst();
            if (!file.startsWith(docs)) throw new IOException("联测文档链接越界: " + file);
            Path relative = docs.relativize(file);
            String name = "docs/" + relative.toString().replace('\\', '/');
            if (files.containsKey(name)) continue;
            if (!name.endsWith(".md") && !name.endsWith(".png")) throw new IOException("不支持的联测附件: " + name);
            Path part = docs;
            for (Path item : relative) {
                if (!item.toString().matches("[A-Za-z0-9_][A-Za-z0-9._-]*")) throw new IOException("非法文档名称: " + name);
                part = part.resolve(item);
                ManagedPath.check(part);
            }
            byte[] contents = Files.readAllBytes(file);
            if (!name.endsWith(".md")) {
                files.put(name, contents);
                continue;
            }
            String toProject = "../".repeat(relative.getNameCount());
            String document = TEST_SOURCE.matcher(new String(contents, StandardCharsets.UTF_8)).replaceAll(match ->
                    java.util.regex.Matcher.quoteReplacement(match.group(2).equals(toProject)
                            ? match.group(1) + "（仓库路径 `" + match.group(3) + "`）" : match.group()));
            files.put(name, document.getBytes(StandardCharsets.UTF_8));
            var links = LINK.matcher(document);
            while (links.find()) {
                String link = links.group(1);
                if (link.startsWith("#") || link.contains("://")) continue;
                String path = link.split("#", 2)[0];
                if (path.isBlank() || path.contains("\\") || path.contains(":") || path.startsWith("/"))
                    throw new IOException("需要相对文档链接: " + name);
                pending.add(file.getParent().resolve(path).normalize());
            }
        }

        String digest = Sha256.hex(files.get(jarName));
        String guide = "docs/" + release.getFileName();
        var declared = RELEASE_SUM.matcher(new String(files.get(guide), StandardCharsets.UTF_8));
        String status = declared.find() && digest.equals(declared.group(1))
                ? "本包模组的校验值与发行说明一致。"
                : "本地构建。发行说明的实测记录来自其他构建，部署前请重新验收此文件。";
        String readme = """
                金织 Player to Player 联测包

                %s
                模组文件为 %s
                SHA-256 为 %s

                1. 先阅读 %s，核对 Minecraft、Java、Fabric Loader 和 Fabric API 版本。
                2. 等所有玩家正常退出并完成写回，再停服并完整备份世界、世界身份标记、配置与注册表。
                3. 在隔离测试世界使用本包的模组 JAR，保留匹配的 Fabric API，移除旧版金织。中心、中转和所有玩家端须使用同一份 JAR。
                4. 用 SHA256SUMS.txt 对照文件。组内接管可能传递玩家存档，只与可信节点联测，避免将控制和环境端口直接暴露给无关人员。
                5. 按 docs/FIELD_TEST.md 复测。需要分享结果时只发送脱敏指标，保留原始日志和存档在本机。
                """.formatted(status, jarName, digest, guide);
        files.put("README.txt", ("\ufeff" + readme).getBytes(StandardCharsets.UTF_8));
        var sums = new StringBuilder();
        files.forEach((name, value) -> sums.append(Sha256.hex(value)).append("  ").append(name).append('\n'));
        files.put("SHA256SUMS.txt", sums.toString().getBytes(StandardCharsets.UTF_8));

        // 仅在成功写完整个压缩包后替换目标。同一套输入固定内部顺序与时间戳，便于重复核对。
        Path target = output.toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "kit-", ".tmp");
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(temp))) {
                for (var item : files.entrySet()) {
                    var entry = new ZipEntry(item.getKey());
                    entry.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
                    zip.putNextEntry(entry);
                    zip.write(item.getValue());
                    zip.closeEntry();
                }
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        System.out.println("联测包 " + target.getFileName() + " 文件数=" + files.size()
                + " SHA-256=" + Sha256.hexOfFile(target));
    }
}
