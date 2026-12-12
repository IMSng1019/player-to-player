package imsng.player_to_player.runtime;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

/** 文件级模拟多次启动、迟到的旧登录回复及同一成员重复连入。 */
class WorkerPlayerRestoreTest {
    @TempDir Path dir;
    private final UUID player = UUID.randomUUID();

    private CompoundTag at(int revision) {
        var tag = new CompoundTag();
        tag.putUUID("UUID", player);
        tag.putInt("revision", revision);
        return tag;
    }

    private int storedRevision() throws IOException {
        return NbtIo.readCompressed(dir.resolve(player + ".dat"), NbtAccounter.unlimitedHeap()).getInt("revision");
    }

    @Test
    void coldWorkerRefreshesDiskAndReconnectCannotReplaceLaterVanillaSave() throws Exception {
        var worker = new WorkerPlayerRestore();
        Path file = dir.resolve(player + ".dat");
        NbtIo.writeCompressed(at(1), file);
        worker.prepare(player, dir, () -> at(2), Runnable::run).join();
        assertEquals(2, storedRevision());
        NbtIo.writeCompressed(at(3), file);
        worker.prepare(player, dir, () -> at(2), Runnable::run).join();
        assertEquals(3, storedRevision());
        new WorkerPlayerRestore().prepare(player, dir, () -> at(4), Runnable::run).join();
        assertEquals(4, storedRevision());
    }

    @Test
    void lateReadCannotOverwriteAdoptedPlayerOrNewMembership() throws Exception {
        var worker = new WorkerPlayerRestore();
        var queued = new ArrayDeque<Runnable>();
        var old = worker.prepare(player, dir, () -> at(1), queued::add);
        var duplicate = worker.prepare(player, dir, () -> at(0), queued::add);
        assertEquals(1, queued.size());
        worker.retainMembers(Set.of());
        NbtIo.writeCompressed(at(2), dir.resolve(player + ".dat"));
        worker.adopted(Set.of(player));
        queued.remove().run();
        assertTrue(old.isCompletedExceptionally());
        assertTrue(duplicate.isCompletedExceptionally());
        assertEquals(2, storedRevision());
        worker.retainMembers(Set.of());
        worker.prepare(player, dir, () -> at(3), Runnable::run).join();
        assertEquals(3, storedRevision());
        try (var files = Files.list(dir)) { assertEquals(1L, files.count()); }
    }

    @Test
    void invalidIdentityFailsBeforeReplacementAndAllowsRetry() throws Exception {
        var worker = new WorkerPlayerRestore();
        var foreign = at(1);
        foreign.putUUID("UUID", UUID.randomUUID());
        assertThrows(CompletionException.class,
                () -> worker.prepare(player, dir, () -> foreign, Runnable::run).join());
        assertFalse(Files.exists(dir.resolve(player + ".dat")));
        worker.prepare(player, dir, () -> at(2), Runnable::run).join();
        assertEquals(2, storedRevision());
    }
}
