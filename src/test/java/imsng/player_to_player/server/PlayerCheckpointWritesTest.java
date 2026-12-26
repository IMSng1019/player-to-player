package imsng.player_to_player.server;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PlayerCheckpointWritesTest {
    private final Map<UUID, byte[]> players = new LinkedHashMap<>();

    private void prepare(int count) {
        for (int i = 0; i < count; i++) players.put(UUID.randomUUID(), new byte[]{(byte) i});
    }

    @Test
    void twoIndependentWritersRunInParallelButEachPlayerIsPublishedOnce() {
        prepare(9);
        var saved = ConcurrentHashMap.<UUID>newKeySet();
        var threads = ConcurrentHashMap.<Thread>newKeySet();
        var both = new CountDownLatch(2);
        var executor = Executors.newSingleThreadExecutor();
        try {
            MergeCheckpointStore.writePlayers(players, executor, (id, bytes) -> {
                if (threads.add(Thread.currentThread())) both.countDown();
                await(both);
                assertSame(players.get(id), bytes);
                assertTrue(saved.add(id));
            });
            assertEquals(2, threads.size());
            assertEquals(players.keySet(), saved);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void foregroundFailureWaitsForAlreadyStartedWritesAndPreservesBothErrors() throws Exception {
        prepare(2);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = CompletableFuture.supplyAsync(() -> assertThrows(IllegalStateException.class, () ->
                    MergeCheckpointStore.writePlayers(players, executor, (id, bytes) -> {
                        entered.countDown();
                        if (bytes[0] == 1) await(release);
                        throw new IllegalStateException("file-" + bytes[0]);
                    })));
            await(entered);
            assertFalse(result.isDone(), "写入未排空时不能通知上层重新处理同一事务");
            release.countDown();
            var failed = result.get(5, TimeUnit.SECONDS);
            assertEquals("file-0", failed.getMessage());
            assertEquals(1, failed.getSuppressed().length);
            assertEquals("file-1", failed.getSuppressed()[0].getMessage());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void backgroundFailureAlsoPreventsCompletion() {
        prepare(2);
        var failure = assertThrows(IllegalStateException.class, () ->
                MergeCheckpointStore.writePlayers(players, Runnable::run, (id, bytes) -> {
                    if (bytes[0] == 1) throw new IllegalStateException("后台写入失败");
                }));
        assertEquals("后台写入失败", failure.getMessage());
    }

    @Test
    void singlePlayerStaysLocalAndBusyExecutorFallsBackWithoutLosingFiles() {
        prepare(1);
        MergeCheckpointStore.writePlayers(players, command -> fail("单人不投递额外任务"), (id, bytes) -> { });
        players.clear();
        prepare(3);
        var saved = new java.util.ArrayList<UUID>();
        MergeCheckpointStore.writePlayers(players, command -> { throw new RejectedExecutionException(); },
                (id, bytes) -> saved.add(id));
        assertEquals(List.copyOf(players.keySet()), saved);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
