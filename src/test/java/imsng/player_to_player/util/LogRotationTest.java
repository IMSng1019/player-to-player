package imsng.player_to_player.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class LogRotationTest {
    @TempDir Path root;

    @Test
    void oldestOfFourArchivesIsReclaimedAndOtherLogsRemain() throws IOException {
        Path log = root.resolve("worker-console.log");
        Path unrelated = Files.writeString(root.resolve("old.log"), "untouched");
        for (int index = 0; index < 4; index++) {
            Files.write(log, new byte[]{(byte) index});
            LogRotation.rotateIfNeeded(log, 0);
            assertTrue(Files.exists(log));
            LogRotation.rotateIfNeeded(log, 16 * 1024 * 1024);
        }
        assertEquals("untouched", Files.readString(unrelated));
        for (int index = 1; index <= 3; index++) {
            Path archive = root.resolve("worker-console.log." + index + ".gz");
            try (var stream = new GZIPInputStream(Files.newInputStream(archive))) {
                assertEquals(4 - index, stream.read());
            }
        }
        try (var files = Files.list(root)) { assertEquals(4, files.count()); }
    }

    @Test
    void invalidArchiveTargetDoesNotRemoveOriginal() throws IOException {
        Path log = Files.writeString(root.resolve("worker-console.log"), "preserved");
        Files.createDirectory(root.resolve("worker-console.log.1.gz"));
        assertThrows(IOException.class, () -> LogRotation.rotateIfNeeded(log, 16 * 1024 * 1024));
        assertEquals("preserved", Files.readString(log));
        try (var files = Files.list(root)) { assertEquals(2, files.count()); }
    }
}
