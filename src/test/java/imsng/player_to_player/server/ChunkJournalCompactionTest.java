package imsng.player_to_player.server;

import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ChunkDeltaBatch;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.registry.ChunkKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ChunkJournalCompactionTest {
    @TempDir Path root;
    private final UUID owner = UUID.randomUUID();
    private final UUID batch = UUID.randomUUID();
    private final ChunkKey key = new ChunkKey("mod:测试", 12, -20);

    private ChunkDeltaBatch version(int seq) {
        return version(seq, key, seq);
    }

    private ChunkDeltaBatch version(int seq, ChunkKey target, int value) {
        byte[] data = new byte[2048];
        java.nio.ByteBuffer.wrap(data).putInt(value);
        return new ChunkDeltaBatch(batch, 0, seq, List.of(ChunkDelta.of(target, value, data)));
    }

    private long bytes() throws IOException {
        try (var files = Files.list(root)) {
            return files.mapToLong(path -> path.toFile().length()).sum();
        }
    }

    @Test
    void repeatedWritesKeepOnlyLatestPayloadWithoutForgettingOldAcknowledgements() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            for (int i = 1; i <= 64; i++) wal.append(owner, version(i));
            long before = bytes();
            assertFalse(wal.compact(Long.MAX_VALUE));
            assertTrue(wal.compact(1));
            assertFalse(wal.compact(1), "没有新增数据不应重写检查点");
            assertTrue(bytes() < before / 4, "只保留一份区块和可重放回执");
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(64, wal.batchCount());
            assertEquals(1, wal.latestCount());
            assertEquals(64, wal.latest(key).orElseThrow().version());
            var retry = wal.append(owner, version(2));
            assertTrue(retry.duplicate());
            assertEquals(2, retry.durableEpoch());
            assertThrows(IllegalArgumentException.class, () -> wal.append(owner, version(2, key, 999)));
            assertEquals(65, wal.append(owner, version(65)).durableEpoch());
        }
    }

    @Test
    void repeatedRestartsPreservePriorAndNewDimensionsAndTruncateOnlyTheUncommittedTail() throws Exception {
        for (int round = 0; round < 6; round++) {
            try (var wal = new DurableChunkJournal(root)) {
                var other = new ChunkKey("minecraft:the_end", round, 1);
                wal.append(owner, version(2 * round, other, round));
                wal.append(owner, version(2 * round + 1));
                assertTrue(wal.compact(1));
            }
            Files.write(root.resolve("chunks.wal"), new byte[] {1, 2}, StandardOpenOption.APPEND);
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(7, wal.latestCount());
            assertEquals(12, wal.batchCount());
            assertEquals(11, wal.latest(key).orElseThrow().version());
            for (int i = 0; i < 6; i++) {
                assertEquals(i, wal.latest(new ChunkKey("minecraft:the_end", i, 1)).orElseThrow().version());
                assertTrue(wal.append(owner, version(2 * i + 1)).duplicate());
            }
            assertEquals(7, wal.drainTicketChanges().size());
            assertFalse(wal.hasTicketChanges());
        }
    }

    @Test
    void unconfirmedCompositeDataCannotBeDiscardedAndCompletedReceiptsRemainIdempotent() throws Exception {
        var exit = payload();
        var checkpoint = payload();
        try (var wal = new DurableChunkJournal(root)) {
            wal.appendExitCommit(exit);
            assertFalse(wal.compact(1), "尚未完成收尾的退出载荷必须保留");
            wal.appendCheckpoint(checkpoint);
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertTrue(wal.exitCommit(exit.manifest().shutdownId()).isPresent());
            wal.retireExit(exit.manifest());
            assertFalse(wal.compact(1), "玩家还未写入的合并检查点必须保留");
            wal.markCheckpointApplied(checkpoint.manifest().shutdownId());
            assertTrue(wal.compact(1));
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertTrue(wal.exitCommits().isEmpty());
            assertTrue(wal.pendingCheckpointPlayers().isEmpty());
            assertTrue(wal.appendExitCommit(exit).duplicate());
            assertTrue(wal.appendCheckpoint(checkpoint).duplicate());
            assertEquals(2, wal.durableEpoch());
            assertEquals(0, wal.batchCount());
            assertArrayEquals(new byte[]{1, 2}, wal.latest(key).orElseThrow().payload());
            assertThrows(IllegalArgumentException.class, () -> wal.appendExitCommit(
                    new ExitCommitPayload(exit.manifest(), Map.of(owner, new byte[]{3}), exit.chunkDeltas())));
        }
    }

    @Test
    void cannotPublishWhenTemporaryFileIsBlocked() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(1));
            byte[] original = Files.readAllBytes(root.resolve("chunks.wal"));
            Path obstacle = Files.createDirectory(root.resolve("chunks.wal.next"));
            assertThrows(IOException.class, () -> wal.compact(1));
            assertArrayEquals(original, Files.readAllBytes(root.resolve("chunks.wal")));
            assertTrue(Files.isDirectory(obstacle));
            wal.append(owner, version(2));
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(2, wal.latest(key).orElseThrow().version());
        }
    }

    @Test
    void damagedCatalogMagicIsNeverMistakenForAnIncompleteLegacyFrame() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(1));
            assertTrue(wal.compact(1));
            wal.append(owner, version(2));
        }
        Path active = root.resolve("chunks.wal");
        Path pending = root.resolve("chunks.wal.next");
        byte[] complete = Files.readAllBytes(active);
        // 第一字节损坏会把 PTCG 变成约 5 MiB 的合法旧帧长度，旧的尾部恢复会把文件清零。
        byte[] damaged = complete.clone();
        damaged[0] = 0;
        Files.write(active, damaged);
        Files.write(pending, complete);
        assertThrows(IllegalStateException.class, () -> new DurableChunkJournal(root));
        assertArrayEquals(damaged, Files.readAllBytes(active));
        assertArrayEquals(complete, Files.readAllBytes(pending));
        Files.write(active, complete);
        try (var reopened = new DurableChunkJournal(root)) {
            assertEquals(2, reopened.latest(key).orElseThrow().version());
        }
    }

    @Test
    void sealedSegmentAndUnrecognizableShortPrefixCannotBeTruncatedToZero() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(1));
            assertTrue(wal.compact(1));
        }
        Path active = root.resolve("chunks.wal");
        byte[] damaged = {0, 0, 1, 0, 0x50, 0x54};
        Files.write(active, damaged);
        assertThrows(IllegalStateException.class, () -> new DurableChunkJournal(root));
        assertArrayEquals(damaged, Files.readAllBytes(active));
    }

    @Test
    void inflatedRecordLengthMustNotDeleteAnAcknowledgedBatchOrItsSuccessors() throws Exception {
        Path active = root.resolve("chunks.wal");
        int offset;
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(1));
            offset = (int) Files.size(active);
            wal.append(owner, version(2));
            wal.append(owner, version(3));
        }
        byte[] valid = Files.readAllBytes(active);
        var damaged = valid.clone();
        java.nio.ByteBuffer.wrap(damaged).putInt(offset, valid.length + 1024);
        Files.write(active, damaged);
        assertThrows(IllegalStateException.class, () -> new DurableChunkJournal(root));
        assertArrayEquals(damaged, Files.readAllBytes(active));
        Files.write(active, valid);
        try (var reopened = new DurableChunkJournal(root)) {
            assertEquals(3, reopened.latest(key).orElseThrow().version());
        }
    }

    @Test
    void genuineTornHeaderAndPayloadCanBeRemovedForBothFrameFormats() throws Exception {
        // 同时覆盖第一种普通批次和带类型的退出帧。每次从全新的尾片启动，必须只回收未提交部分。
        for (boolean typed : List.of(false, true)) {
            Path folder = root.resolve(typed ? "exit" : "batch");
            Path active = folder.resolve("chunks.wal");
            byte[] prefix;
            try (var wal = new DurableChunkJournal(folder)) {
                wal.append(owner, version(1));
                assertTrue(wal.compact(1));
                prefix = Files.readAllBytes(active);
                if (typed) wal.appendExitCommit(payload());
                else wal.append(owner, version(2));
            }
            byte[] valid = Files.readAllBytes(active);
            int firstLength = java.nio.ByteBuffer.wrap(valid).getInt(prefix.length);
            for (int cut : List.of(1, 3, 4, 5, 8, 9, 10, 33, 37, 38, 70, firstLength + 3)) {
                Files.write(active, java.util.Arrays.copyOf(valid, prefix.length + cut));
                try (var wal = new DurableChunkJournal(folder)) {
                    assertEquals(1, wal.latest(key).orElseThrow().version());
                    assertArrayEquals(prefix, Files.readAllBytes(active));
                }
            }
        }
    }

    @Test
    void interruptedFirstSealWithValidLegacyPrefixCanStillRecoverATornAppend() throws Exception {
        Path active = root.resolve("chunks.wal");
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(1));
        }
        byte[] complete = Files.readAllBytes(active);
        // 首次生成新段但未发布时，旧的 chunks.wal 仍是唯一有效来源。
        Path orphan = root.resolve("chunks-" + UUID.randomUUID() + ".segment");
        Files.write(orphan, new byte[]{1});
        Files.write(root.resolve("chunks.wal.next"), new byte[]{2});
        Files.write(active, java.util.Arrays.copyOf(complete, 90), StandardOpenOption.APPEND);
        try (var reopened = new DurableChunkJournal(root)) {
            assertEquals(1, reopened.latest(key).orElseThrow().version());
            assertArrayEquals(complete, Files.readAllBytes(active));
            assertFalse(Files.exists(orphan));
        }
    }

    @Test
    void damagedOrMissingSegmentRefusesRecoveryWithoutTruncatingTheAcknowledgedTail() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(2));
            assertTrue(wal.compact(1));
            wal.append(owner, version(3));
        }
        Path segment;
        try (var files = Files.list(root)) {
            segment = files.filter(path -> path.toString().endsWith(".segment")).findFirst().orElseThrow();
        }
        byte[] original = Files.readAllBytes(root.resolve("chunks.wal"));
        byte[] data = Files.readAllBytes(segment);
        data[40] ^= 1;
        Files.write(segment, data);
        assertThrows(IllegalStateException.class, () -> new DurableChunkJournal(root));
        Files.delete(segment);
        assertThrows(IllegalStateException.class, () -> new DurableChunkJournal(root));
        assertArrayEquals(original, Files.readAllBytes(root.resolve("chunks.wal")));
    }

    @Test
    void newerWritesSurviveMultipleReceiptPagesAndSegmentMerges() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            for (int i = 1; i <= 300; ++i) {
                wal.append(owner, version(i));
                if (i % 50 == 0) assertTrue(wal.compact(1));
            }
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(300, wal.batchCount());
            for (int i = 1; i <= 300; i++) assertTrue(wal.append(owner, version(i)).duplicate());
            assertEquals(300, wal.latest(key).orElseThrow().version());
            assertFalse(wal.append(UUID.randomUUID(), version(1)).duplicate());
            assertEquals(301, wal.durableEpoch());
        }
    }

    @Test
    void restartAfterInterruptedPublicationKeepsPriorAuthorityAndCanCompactAgain() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(4));
            assertTrue(wal.compact(1));
            assertEquals(0, wal.storageStats().hotChunks());
            assertEquals(0, wal.storageStats().cacheBytes());
            wal.append(owner, version(5));
        }
        // 模拟目录和新段都已写好，但进程在切换前中断。以 chunks.wal 为唯一提交点。
        Files.copy(root.resolve("chunks.wal"), root.resolve("chunks.wal.next"));
        Path orphan = root.resolve("chunks-" + UUID.randomUUID() + ".segment");
        Files.write(orphan, new byte[]{1, 2});
        Path unrelated = Files.write(root.resolve("my-backup.segment"), new byte[]{3});
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(5, wal.latest(key).orElseThrow().version());
            assertFalse(Files.exists(orphan));
            assertTrue(Files.exists(unrelated));
            assertTrue(wal.compact(1));
            assertEquals(0, wal.storageStats().hotChunks());
            assertEquals(5, wal.latest(key).orElseThrow().version());
            assertEquals(2048, wal.storageStats().cacheBytes());
        }
    }

    @Test
    void appendAndReadDuringCompactionPreserveTheAcknowledgedSuffix() throws Exception {
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try (var wal = new DurableChunkJournal(root)) {
            wal.append(owner, version(0));
            var writer = pool.submit(() -> {
                start.await();
                for (int i = 1; i <= 80; ++i) {
                    assertEquals(i + 1, wal.append(owner, version(i)).durableEpoch());
                    assertEquals(i, wal.latest(key).orElseThrow().version());
                }
                return true;
            });
            var sealing = pool.submit(() -> {
                start.await();
                do {
                    wal.compact(1);
                } while (!writer.isDone());
                return true;
            });
            start.countDown();
            assertTrue(writer.get(60, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(sealing.get(60, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(81, wal.batchCount());
            assertEquals(81, wal.durableEpoch());
            assertEquals(80, wal.latest(key).orElseThrow().version());
            for (int i = 0; i <= 80; i++) assertTrue(wal.append(owner, version(i)).duplicate());
        }
    }

    @Test
    void freshEntriesOverrideTheReadCacheAndTicketRecoveryIsBounded() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            var entries = new java.util.ArrayList<ChunkDelta>();
            for (int i = 0; i < 1100; i++) entries.add(ChunkDelta.of(new ChunkKey("d", i, 0), i, new byte[]{1}));
            wal.append(owner, new ChunkDeltaBatch(batch, 0, 0, entries));
            wal.append(owner, version(1));
            assertTrue(wal.compact(1));
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(1101, wal.latestCount());
            assertTrue(wal.contains(key));
            assertEquals(1, wal.latest(key).orElseThrow().version());
            assertTrue(wal.storageStats().cacheBytes() > 0);
            wal.append(owner, version(2));
            assertEquals(0, wal.storageStats().cacheBytes());
            assertEquals(2, wal.latest(key).orElseThrow().version());
            int recovered = 0;
            while (wal.hasTicketChanges()) {
                var page = wal.drainTicketChanges();
                assertTrue(page.size() > 0 && page.size() <= 512);
                recovered += page.size();
            }
            assertEquals(1101, recovered);
        }
    }

    @Test
    void repeatedMachineWorkloadMatchesAllOneHundredPayloadsAfterReopen() throws Exception {
        // 和审查时的临时实验保持相同维度、NBT 字段、负载和随机种子。统计目录总大小，
        // 包括检查点前缀与不可变段，避免只测量变小的活动 WAL。
        var expected = new java.util.HashMap<ChunkKey, byte[]>();
        var random = new java.util.Random(11);
        long before;
        try (var wal = new DurableChunkJournal(root)) {
            for (int round = 1; round <= 50; ++round) {
                var deltas = new java.util.ArrayList<ChunkDelta>();
                for (int x = 0; x < 100; x++) {
                    var target = new ChunkKey("minecraft:overworld", x, 2);
                    var tag = new net.minecraft.nbt.CompoundTag();
                    tag.putLong("LastUpdate", 1234);
                    tag.putInt("xPos", x);
                    tag.putInt("zPos", 2);
                    tag.putInt("value", round);
                    byte[] extra = new byte[1024];
                    random.nextBytes(extra);
                    tag.putByteArray("synthetic", extra);
                    byte[] gzip = imsng.player_to_player.group.ChunkUploadService.compress(tag);
                    expected.put(target, gzip);
                    deltas.add(ChunkDelta.of(target, round, gzip));
                }
                wal.append(owner, new ChunkDeltaBatch(batch, 0, round, deltas));
            }
            before = bytes();
            assertTrue(wal.compact(1));
        }
        try (var wal = new DurableChunkJournal(root)) {
            assertEquals(100, wal.latestCount());
            assertEquals(50, wal.batchCount());
            assertEquals(0, wal.storageStats().hotChunks());
            expected.forEach((target, gzip) -> assertArrayEquals(gzip, wal.latest(target).orElseThrow().payload()));
            long after = bytes();
            System.out.printf("wal_workload before=%d after=%d latest=%d cache_bytes=%d%n",
                    before, after, wal.latestCount(), wal.storageStats().cacheBytes());
            assertTrue(after * 30 < before);
        }
    }

    @Test
    void largeWorldReadsKeepBoundedCacheAndStillReturnTheVeryFirstColumn() throws Exception {
        try (var wal = new DurableChunkJournal(root)) {
            for (int i = 0; i < 20; ++i) {
                ChunkKey target = new ChunkKey("d", i, 0);
                var delta = ChunkDelta.of(target, i, new byte[1024 * 1024]);
                wal.append(owner, new ChunkDeltaBatch(batch, 0, i, List.of(delta)));
                if (i % 5 == 4) assertTrue(wal.compact(1));
            }
            wal.forEachLatest(entry -> assertEquals(entry.key().x(), entry.version()));
            assertTrue(wal.storageStats().cacheBytes() <= 16L * 1024 * 1024);
            assertEquals(0, wal.latest(new ChunkKey("d", 0, 0)).orElseThrow().version());
            assertEquals(0, wal.storageStats().hotChunks());
        }
    }

    private ExitCommitPayload payload() {
        var manifest = new ExitManifest(UUID.randomUUID(), owner, owner, Set.of(owner), Set.of(key));
        return new ExitCommitPayload(manifest, Map.of(owner, new byte[]{12, 13}),
                List.of(ChunkDelta.of(key, 7, new byte[]{1, 2})));
    }
}
