package imsng.player_to_player.env;

import com.sun.nio.file.ExtendedOpenOption;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 复现计算服晋升时，安装已经完成但 PREPARED 日志还被另一个 Windows 读句柄占用的情形。 */
@EnabledOnOs(OS.WINDOWS)
class EnvironmentJournalWindowsTest {
    @TempDir Path root;

    @Test void temporaryReaderDuringCommitDoesNotAbortTheNewHost() throws Exception {
        runPublication(true);
    }

    @Test void permanentLockStillFailsAndAllowsRecoveryAfterTheReaderCloses() throws Exception {
        runPublication(false);
    }

    @Test void cancellationWhileTheJournalIsLockedRollsBackWithoutWaitingForTimeout() throws Exception {
        Path live = Files.createDirectory(root.resolve("live"));
        Files.writeString(live.resolve("value"), "old");
        var active = new java.util.concurrent.atomic.AtomicBoolean(true);
        var held = new AtomicReference<FileChannel>();
        try (var publication = new EnvironmentDirectoryTransaction((source, target) -> {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            if (!target.equals(live)) return;
            held.set(lockJournal());
            active.set(false);
        })) {
            publication.stage(live, new EnvironmentManifest(Map.of()));
            assertThrows(java.util.concurrent.CancellationException.class, () -> publication.commit(active::get));
            assertEquals("old", Files.readString(live.resolve("value")));
        } finally {
            if (held.get() != null) held.get().close();
        }
        EnvironmentDirectoryTransaction.recover(live);
        assertEquals("old", Files.readString(live.resolve("value")));
    }

    @Test void changedJournalCannotBePublishedOrRecoveredByThePreviousWriter() throws Exception {
        Path live = Files.createDirectory(root.resolve("live"));
        Files.writeString(live.resolve("value"), "old");
        var held = new AtomicReference<FileChannel>();
        var other = java.util.UUID.randomUUID().toString();
        try (var publication = new EnvironmentDirectoryTransaction((source, target) -> {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            if (!target.equals(live)) return;
            Path file = journal();
            String prepared = Files.readString(file);
            String original = imsng.player_to_player.util.JsonUtil.parseObject(prepared)
                    .get("transactionId").getAsString();
            Files.writeString(file, prepared.replace(original, other));
            held.set(lockJournal());
        })) {
            publication.stage(live, new EnvironmentManifest(Map.of()));
            var error = assertThrows(AccessDeniedException.class, () -> publication.commit());
            assertTrue(error.getSuppressed().length > 0, "旧事务必须拒绝代替其他安装执行回滚");
            assertTrue(Files.readString(journal()).contains(other));
            try (var names = Files.list(root)) {
                var backup = names.filter(p -> p.getFileName().toString().startsWith(".p2p-env-backup-"))
                        .findFirst().orElseThrow();
                assertEquals("old", Files.readString(backup.resolve("value")));
            }
        } finally {
            if (held.get() != null) held.get().close();
        }
    }

    private Path journal() throws IOException {
        try (var names = Files.list(root)) {
            return names.filter(p -> p.getFileName().toString().startsWith(".p2p-env-install-"))
                    .findFirst().orElseThrow();
        }
    }

    private FileChannel lockJournal() throws IOException {
        Path log = journal();
        assertTrue(Files.readString(log).contains("PREPARED"));
        return FileChannel.open(log, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE);
    }

    private void runPublication(boolean temporary) throws Exception {
        Path live = Files.createDirectory(root.resolve("live"));
        Files.writeString(live.resolve("value"), "old");
        var manifest = new EnvironmentManifest(Map.of("value", new EnvironmentManifest.Entry(
                Sha256.hex(new byte[]{1, 2, 3}), 3)));
        var held = new AtomicReference<FileChannel>();
        var reader = Executors.newSingleThreadScheduledExecutor();
        try (var publication = new EnvironmentDirectoryTransaction((source, target) -> {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            if (!target.equals(live)) return;
            var lock = lockJournal();
            held.set(lock);
            if (temporary) reader.schedule(() -> {
                try { lock.close(); } catch (IOException failure) { throw new IllegalStateException(failure); }
            }, 230, TimeUnit.MILLISECONDS);
        })) {
            Files.write(publication.stage(live, manifest).resolve("value"), new byte[]{1, 2, 3});
            long start = System.nanoTime();
            if (temporary) {
                assertDoesNotThrow(() -> publication.commit(), "短暂读句柄不能让接管永久失败");
                assertFalse(held.get().isOpen());
                assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(live.resolve("value")));
            } else {
                assertThrows(AccessDeniedException.class, () -> publication.commit());
                assertEquals("old", Files.readString(live.resolve("value")));
                assertTrue(held.get().isOpen());
            }
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3500,
                    "锁一直不释放时应有明确上限");
        } finally {
            if (held.get() != null) held.get().close();
            reader.shutdownNow();
            assertTrue(reader.awaitTermination(5, TimeUnit.SECONDS));
        }
        EnvironmentDirectoryTransaction.recover(live);
        try (var names = Files.list(root)) {
            assertEquals(java.util.List.of(live), names.toList());
        }
        if (temporary) assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(live.resolve("value")));
        else assertEquals("old", Files.readString(live.resolve("value")));
    }
}
