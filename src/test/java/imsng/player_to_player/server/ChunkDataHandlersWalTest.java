package imsng.player_to_player.server;

import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkReleaseReceipt;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.RegistryMutationJournal;
import imsng.player_to_player.registry.RegistryStore;
import imsng.player_to_player.registry.ChunkWriteback;
import imsng.player_to_player.util.Sha256;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChunkDataHandlersWalTest {

    private static final UUID OWNER =
            UUID.fromString("8fd8f9de-6b13-4a85-a0b8-3e3f1e1cbf42");
    private static final ChunkKey KEY =
            new ChunkKey("minecraft:overworld", 2, -4);

    @TempDir
    Path temporary;

    @Test
    void withoutClockProposalOnlyExactBytesMayBeReusedByAnAuthorizedReader() throws Exception {
        byte[] payload = chunk(7);
        String digest = Sha256.hex(payload);
        var entry = new DurableChunkJournal.Entry(OWNER, KEY, 1, 23, payload, digest);
        var request = imsng.player_to_player.netproto.ControlMessage.of(
                imsng.player_to_player.netproto.MessageType.CHUNK_DATA_REQUEST);
        request.json().addProperty("cachedSha256", Sha256.hex(chunk(6)));
        var old = ChunkDataHandlers.replyFromJournal(request, new com.google.gson.JsonObject(), entry, null);
        assertArrayEquals(payload, old.binary());
        assertTrue(!old.json().has("reuseSha256"));
        request.json().addProperty("cachedSha256", digest);
        var hit = ChunkDataHandlers.replyFromJournal(request, new com.google.gson.JsonObject(), entry, null);
        assertEquals(0, hit.binary().length);
        assertEquals(digest, hit.json().get("reuseSha256").getAsString());
    }

    @Test
    void repeatedContentAfterInterveningWriteIsANewWalEvent() throws Exception {
        ChunkRegistry registry = new ChunkRegistry(new MemoryStore(), null);
        DurableChunkJournal journal = new DurableChunkJournal(temporary.resolve("wal"));
        try {
            SharedConstants.tryDetectVersion();
            assertTrue(registry.tryClaim(KEY, OWNER).granted());
            HandlerRegistry routes = (type, handler) -> {
            };
            ChunkDataHandlers handlers = ChunkDataHandlers.register(
                    routes, null, registry, journal);
            Method append = ChunkDataHandlers.class.getDeclaredMethod(
                    "appendDurableSingle", UUID.class, ChunkKey.class,
                    byte[].class, int.class);
            append.setAccessible(true);
            byte[] stateA = chunk(1);
            byte[] stateB = chunk(2);

            assertTrue((boolean) append.invoke(
                    handlers, OWNER, KEY, stateA, Integer.MAX_VALUE));
            assertTrue((boolean) append.invoke(
                    handlers, OWNER, KEY, stateB, Integer.MAX_VALUE));
            assertTrue((boolean) append.invoke(
                    handlers, OWNER, KEY, stateA, Integer.MAX_VALUE));

            assertArrayEquals(stateA, journal.latest(KEY).orElseThrow().payload());
            assertEquals(3, journal.batchCount(),
                    "A→B→A 是三个写入事件，第三个 A 不能命中第一次 A 的幂等键");
        } finally {
            journal.close();
            registry.shutdown();
        }
    }

    @Test
    void finalWalWriteAndOwnershipReleaseExcludeLateRealtimeBatch() throws Exception {
        ChunkRegistry registry = new ChunkRegistry(new MemoryStore(), null);
        DurableChunkJournal journal = new DurableChunkJournal(temporary.resolve("race-wal"));
        try {
            SharedConstants.tryDetectVersion();
            assertTrue(registry.tryClaim(KEY, OWNER).granted());
            HandlerRegistry routes = (type, handler) -> {
            };
            ChunkDataHandlers handlers = ChunkDataHandlers.register(
                    routes, null, registry, journal);
            Method appendBatch = ChunkDataHandlers.class.getDeclaredMethod(
                    "appendValidatedBatch", UUID.class, ChunkDeltaBatch.class, java.util.function.Predicate.class);
            var original = registry.uploadAuthority(OWNER);
            appendBatch.setAccessible(true);

            byte[] finalState = chunk(10);
            byte[] lateRealtimeState = chunk(9);
            UUID releaseId = UUID.randomUUID();
            CountDownLatch commitEntered = new CountDownLatch(1);
            CountDownLatch allowCommit = new CountDownLatch(1);
            CountDownLatch lateStarted = new CountDownLatch(1);
            CountDownLatch lateFinished = new CountDownLatch(1);

            ChunkWriteback.ReleaseTransaction transaction =
                    new ChunkWriteback.ReleaseTransaction() {
                        @Override
                        public ChunkWriteback.ReleaseResult replay() {
                            return null;
                        }

                        @Override
                        public ChunkWriteback.ReleaseResult commit(
                                boolean finalDataWritten) {
                            commitEntered.countDown();
                            await(allowCommit);
                            ChunkReleaseReceipt receipt = registry.completeRelease(
                                    new ChunkReleaseReceipt(
                                            releaseId, KEY, OWNER,
                                            finalState.length,
                                            Sha256.hex(finalState),
                                            finalDataWritten));
                            return new ChunkWriteback.ReleaseResult(
                                    finalDataWritten, receipt != null);
                        }
                    };

            CompletableFuture<ChunkWriteback.ReleaseResult> release =
                    CompletableFuture.supplyAsync(() -> handlers.finalizeAndRelease(
                            KEY, OWNER, finalState, transaction));
            assertTrue(commitEntered.await(5, TimeUnit.SECONDS));

            ChunkDeltaBatch lateBatch = new ChunkDeltaBatch(
                    UUID.randomUUID(), 0, 0,
                    List.of(ChunkDelta.of(KEY, 1, lateRealtimeState)));
            CompletableFuture<Boolean> lateWrite = CompletableFuture.supplyAsync(() -> {
                lateStarted.countDown();
                try {
                    return invokeBatch(appendBatch, handlers, lateBatch, original);
                } finally {
                    lateFinished.countDown();
                }
            });

            boolean completedBeforeOwnershipCommit;
            try {
                assertTrue(lateStarted.await(5, TimeUnit.SECONDS));
                completedBeforeOwnershipCommit =
                        lateFinished.await(250, TimeUnit.MILLISECONDS);
            } finally {
                allowCommit.countDown();
            }

            ChunkWriteback.ReleaseResult result = release.get(5, TimeUnit.SECONDS);
            assertTrue(result.finalDataWritten());
            assertTrue(result.released());
            assertTrue(!completedBeforeOwnershipCommit,
                    "运行期批次不得插入最终 WAL 写入与 ownership 提交之间");
            assertTrue(!lateWrite.get(5, TimeUnit.SECONDS),
                    "ownership 删除后迟到批次必须被拒绝");
            assertTrue(registry.tryClaim(KEY, OWNER).granted());
            assertTrue(!invokeBatch(appendBatch, handlers, lateBatch, original),
                    "即使原组重新取得同一坐标，也不能补写上轮的旧批次");
            assertArrayEquals(finalState,
                    journal.latest(KEY).orElseThrow().payload());
        } finally {
            journal.close();
            registry.shutdown();
        }
    }

    private static boolean invokeBatch(Method appendBatch,
                                       ChunkDataHandlers handlers,
                                       ChunkDeltaBatch batch, java.util.function.Predicate<ChunkKey> authority) {
        try {
            appendBatch.invoke(handlers, OWNER, batch, authority);
            return true;
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof IllegalStateException) {
                return false;
            }
            throw new RuntimeException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("等待并发测试条件超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("并发测试被中断", e);
        }
    }

    /** 一批中故意混入坏坐标、旧任期、空释放和他组列。有效列共享一次数据 WAL 刷盘。 */
    @Test
    void releasesShareOneForceAndReplayOnlyExactReceipts() throws Exception {
        SharedConstants.tryDetectVersion();
        var registry = new ChunkRegistry(new MemoryStore(), null);
        var keys = java.util.stream.IntStream.range(0, 7)
                .mapToObj(x -> new ChunkKey(KEY.dimension(), KEY.x() + x * 10, KEY.z())).toList();
        UUID other = UUID.randomUUID();
        for (int i = 0; i < keys.size(); i++) {
            assertTrue(registry.tryClaim(keys.get(i), i == 5 ? other : OWNER).granted());
        }
        var forced = new java.util.ArrayList<Integer>();
        Path dir = temporary.resolve("releases");
        try (var journal = new DurableChunkJournal(dir, (nanos, epoch, count) -> forced.add(count))) {
            var handlers = ChunkDataHandlers.register((type, handler) -> { }, null, registry, journal);
            var valid = release(keys.get(0), chunk(101));
            var second = release(keys.get(1), chunk(keys.get(1), 102));
            var clean = release(keys.get(2), new byte[0]);
            var wrong = release(keys.get(3), chunk(103));
            var stale = new ChunkWriteback.Release(UUID.randomUUID(), keys.get(4),
                    chunk(keys.get(4), 104), () -> false);
            var foreign = release(keys.get(5), chunk(keys.get(5), 105));
            var malformed = release(keys.get(6), new byte[]{9, 8, 7});
            var results = handlers.finalizeBatch(OWNER,
                    List.of(valid, second, clean, wrong, stale, foreign, malformed));
            for (var item : List.of(valid, second, clean)) {
                assertEquals(ChunkWriteback.Outcome.RELEASED, results.get(item.id()));
                assertNull(registry.ownerOf(item.key()));
            }
            for (var item : List.of(wrong, stale, foreign, malformed)) {
                assertEquals(ChunkWriteback.Outcome.REJECTED, results.get(item.id()));
                assertEquals(item == foreign ? other : OWNER, registry.ownerOf(item.key()));
                assertTrue(journal.latest(item.key()).isEmpty());
            }
            assertEquals(List.of(2), forced);
            assertTrue(journal.latest(clean.key()).isEmpty());
            assertTrue(registry.tryClaim(KEY, OWNER).granted());
            assertTrue(registry.tryClaim(second.key(), OWNER).granted());
            // 已失效的任期可以查到自己的旧回执，但不能影响同组后来重新取得的列。
            var retry = new ChunkWriteback.Release(valid.id(), KEY, chunk(101), () -> false);
            var conflict = new ChunkWriteback.Release(second.id(), second.key(), chunk(second.key(), 42), () -> true);
            var retried = handlers.finalizeBatch(OWNER, List.of(retry, conflict));
            assertEquals(ChunkWriteback.Outcome.RELEASED, retried.get(retry.id()));
            assertEquals(ChunkWriteback.Outcome.CONFLICT, retried.get(conflict.id()));
            assertEquals(OWNER, registry.ownerOf(KEY));
            assertEquals(OWNER, registry.ownerOf(second.key()));
            assertEquals(List.of(2), forced);
        }
        try (var reopened = new DurableChunkJournal(dir)) {
            assertEquals(1, reopened.batchCount());
            assertArrayEquals(chunk(101), reopened.latest(KEY).orElseThrow().payload());
            assertArrayEquals(chunk(keys.get(1), 102), reopened.latest(keys.get(1)).orElseThrow().payload());
        }
    }

    @Test
    void failedWorldOrRegistryLogNeverConfirmsOrDropsClaims() throws Exception {
        SharedConstants.tryDetectVersion();
        var mutations = temporary.resolve("ownership.log");
        var registry = new ChunkRegistry(new MemoryStore(), null, new RegistryMutationJournal(mutations));
        var known = new ChunkKey(KEY.dimension(), KEY.x() + 1, KEY.z());
        assertTrue(registry.tryClaim(KEY, OWNER).granted());
        assertTrue(registry.tryClaim(known, OWNER).granted());
        var items = List.of(release(KEY, chunk(7)), release(known, new byte[0]));
        Path dir = temporary.resolve("blocked-wal");
        try (var journal = new DurableChunkJournal(dir)) {
            var handlers = ChunkDataHandlers.register((type, handler) -> { }, null, registry, journal);
            // 用临时目录模拟文件不可写。先失败在数据日志，随后失败在回执日志。
            for (Path file : List.of(dir.resolve("chunks.wal"), mutations)) {
                Path previous = file.resolveSibling(file.getFileName() + ".before");
                if (Files.exists(file)) Files.move(file, previous);
                Files.createDirectory(file);
                assertThrows(IllegalStateException.class, () -> handlers.finalizeBatch(OWNER, items));
                for (var item : items) {
                    assertEquals(OWNER, registry.ownerOf(item.key()));
                    assertNull(registry.findReleaseReceipt(item.id(), item.key(), OWNER,
                            item.payload().length, Sha256.hex(item.payload())));
                }
                assertEquals(file.equals(mutations), journal.latest(KEY).isPresent());
                Files.move(file, file.resolveSibling(file.getFileName() + ".blocker"));
                if (Files.exists(previous)) Files.move(previous, file);
            }
            var result = handlers.finalizeBatch(OWNER, items);
            for (var item : items) {
                assertEquals(ChunkWriteback.Outcome.RELEASED, result.get(item.id()));
                assertNull(registry.ownerOf(item.key()));
            }
        }
        var recovered = new ChunkRegistry(new MemoryStore(), null, new RegistryMutationJournal(mutations));
        recovered.load();
        for (var item : items) {
            assertNull(recovered.ownerOf(item.key()));
            assertNotNull(recovered.findReleaseReceipt(item.id(), item.key(), OWNER,
                    item.payload().length, Sha256.hex(item.payload())));
        }
    }

    @Test
    void invalidDimensionCannotBlockAdjacentValidSnapshot() throws Exception {
        SharedConstants.tryDetectVersion();
        var registry = new ChunkRegistry(new MemoryStore(), null);
        var invalid = new ChunkKey("example:" + "x".repeat(260), KEY.x(), KEY.z());
        assertTrue(registry.tryClaim(KEY, OWNER).granted());
        assertTrue(registry.tryClaim(invalid, OWNER).granted());
        var good = release(KEY, chunk(1));
        var longName = release(invalid, chunk(2));
        try (var journal = new DurableChunkJournal(temporary.resolve("long-name"))) {
            var handlers = ChunkDataHandlers.register((type, handler) -> { }, null, registry, journal);
            var response = handlers.finalizeBatch(OWNER, List.of(good, longName));
            assertEquals(ChunkWriteback.Outcome.RELEASED, response.get(good.id()));
            assertEquals(ChunkWriteback.Outcome.REJECTED, response.get(longName.id()));
            assertEquals(OWNER, registry.ownerOf(invalid));
            assertTrue(journal.latest(invalid).isEmpty());
        }
    }

    private static ChunkWriteback.Release release(ChunkKey key, byte[] bytes) {
        return new ChunkWriteback.Release(UUID.randomUUID(), key, bytes, () -> true);
    }

    private static byte[] chunk(int value) throws Exception {
        return chunk(KEY, value);
    }

    private static byte[] chunk(ChunkKey key, int value) throws Exception {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", key.x());
        tag.putInt("zPos", key.z());
        tag.putInt("value", value);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, out);
        return out.toByteArray();
    }

    private static final class MemoryStore implements RegistryStore {
        private final Map<ChunkKey, UUID> values = new HashMap<>();

        @Override
        public Map<ChunkKey, UUID> load() {
            return Map.copyOf(values);
        }

        @Override
        public void save(Map<ChunkKey, UUID> snapshot) {
            values.clear();
            values.putAll(snapshot);
        }

        @Override
        public String describe() {
            return "memory";
        }
    }
}
