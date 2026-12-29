package imsng.player_to_player.tools;

import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class TrialKitTest {
    @TempDir Path root;

    private Path createNotes(Path mod) throws IOException {
        Files.writeString(root.resolve("LICENSE"), "MIT");
        Path docs = Files.createDirectories(root.resolve("docs"));
        Files.writeString(docs.resolve("FIELD_TEST.md"), "[现场](verification/test.md#结果) [外部](https://example.org/)");
        Files.writeString(docs.resolve("unknown.md"), "not requested");
        Path audit = Files.createDirectories(docs.resolve("verification"));
        Files.writeString(audit.resolve("test.md"), "# 结果\n[返回](../FIELD_TEST.md) ![图](trial.png)");
        Files.write(audit.resolve("trial.png"), new byte[]{8, 4, 2});
        Files.writeString(root.resolve("config.json"), "private");
        Files.writeString(docs.resolve("private.json"), "private");
        return Files.writeString(docs.resolve("RELEASE-test.md"),
                "[异地联测](FIELD_TEST.md)\n| SHA-256 | `" + Sha256.hexOfFile(mod) + "` |\n");
    }

    @Test void theKitContainsOnlyTheActualModAndLinkedDocumentsWithVerifiableSums() throws Exception {
        var jar = Files.write(root.resolve("player_to_player-test.jar"), new byte[]{1, 7});
        var notes = createNotes(jar);
        var dist = root.resolve("dist/kit.zip");
        TrialKit.assemble(jar, notes, root.resolve("LICENSE"), dist);
        byte[] initial = Files.readAllBytes(dist);
        TrialKit.assemble(jar, notes, root.resolve("LICENSE"), dist);
        assertArrayEquals(initial, Files.readAllBytes(dist), "相同输入重复打包不应改变文件顺序和内嵌时间戳");
        try (var zip = new ZipFile(dist.toFile())) {
            var expected = Set.of(jar.getFileName().toString(), "README.txt", "LICENSE", "SHA256SUMS.txt",
                    "docs/RELEASE-test.md", "docs/FIELD_TEST.md", "docs/verification/test.md", "docs/verification/trial.png");
            assertEquals(expected, zip.stream().map(ZipEntry::getName).collect(Collectors.toSet()));
            assertEquals(expected.size(), zip.size());
            var sums = read(zip, "SHA256SUMS.txt").lines().toList();
            assertEquals(expected.size() - 1, sums.size());
            for (String name : expected) {
                if (name.equals("SHA256SUMS.txt")) continue;
                var data = zip.getInputStream(zip.getEntry(name)).readAllBytes();
                assertTrue(sums.contains(Sha256.hex(data) + "  " + name));
            }
            assertTrue(read(zip, "README.txt").contains("与发行说明一致"));
        }
        Files.write(jar, new byte[]{4, 8});
        TrialKit.assemble(jar, notes, root.resolve("LICENSE"), dist);
        try (var zip = new ZipFile(dist.toFile())) {
            assertTrue(read(zip, "README.txt").contains("本地构建"));
            assertTrue(read(zip, "README.txt").contains(Sha256.hexOfFile(jar)));
            assertArrayEquals(Files.readAllBytes(jar), zip.getInputStream(zip.getEntry(jar.getFileName().toString())).readAllBytes());
        }
    }

    @Test void repositorySourceLinksAreReadableInTheKitWithoutIncludingSourceFiles() throws Exception {
        var jar = Files.write(root.resolve("player_to_player-test.jar"), new byte[]{1, 2});
        var notes = createNotes(jar);
        String path = "src/test/java/imsng/player_to_player/runtime/Probe.java";
        String source = "[探针](../../" + path + ") 和 [现场](../FIELD_TEST.md)";
        var page = Files.writeString(notes.getParent().resolve("verification/test.md"), source);
        var zipFile = root.resolve("notes.zip");
        TrialKit.assemble(jar, notes, root.resolve("LICENSE"), zipFile);
        try (var kit = new ZipFile(zipFile.toFile())) {
            String document = read(kit, "docs/verification/test.md");
            assertTrue(document.contains("探针") && document.contains("`" + path + "`"));
            assertTrue(document.contains("[现场](../FIELD_TEST.md)"));
            assertNull(kit.getEntry(path));
        }
        assertEquals(source, Files.readString(page), "打包不能改动仓库里的导航链接");
    }

    @Test void invalidLinksCannotCollectRuntimeFilesOrDamageThePreviousKit() throws Exception {
        var jar = Files.write(root.resolve("player_to_player-test.jar"), new byte[]{8, 1});
        var notes = createNotes(jar);
        var dist = Files.writeString(root.resolve("kit.zip"), "previous");
        Files.writeString(root.resolve("private.md"), "unrelated file");
        for (String href : new String[]{"../private.md", "missing.md", "private.json", "../config.json",
                "../../src/test/java/imsng/player_to_player/Probe.java", "../src/test/java/other/Probe.java",
                "../src/test/java/imsng/player_to_player/../Other.java"}) {
            Files.writeString(notes, "[本机文件](" + href + ")");
            assertThrows(IOException.class, () -> TrialKit.assemble(jar, notes, root.resolve("LICENSE"), dist));
            assertEquals("previous", Files.readString(dist));
        }
    }

    private static String read(ZipFile zip, String name) throws IOException {
        return new String(zip.getInputStream(zip.getEntry(name)).readAllBytes(), StandardCharsets.UTF_8);
    }
}
