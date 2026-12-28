package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.p2p.P2PTransport;
import imsng.player_to_player.p2p.ReliableChannel;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** 用真实可靠流与接收器验证尾部顺序；未生成的边界区块不能成为迁移前置条件。 */
class PresyncSenderTest {
    @TempDir Path players;

    @AfterEach void clean() {
        PresyncStore.clear();
    }

    /** 末地独自死亡后，最后一个玩家票已撤，唯一的主世界重生请求还在等接管组。 */
    @Test
    void transferDeadPlayerWithoutAnyOwnedChunkAndKeepClickAcrossCommit() throws Exception {
        TestWorld world = new TestWorld();
        CompoundTag player = world.playerAt(new ChunkKey("minecraft:the_end", 6, 0));
        player.putFloat("Health", 0);
        player.putShort("DeathTime", (short) 25);
        player.putBoolean("player_to_player:respawn_requested", true);
        player.getList("Pos", 6).set(1, DoubleTag.valueOf(-295.667));
        world.player = player;
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            var proof = new PresyncSender(pair.a, world, "void-respawn", phase -> { }).run();
            var receiver = received.get(5, TimeUnit.SECONDS);
            assertEquals(0, proof.checkpointChunks());
            assertEquals(Set.of(world.playerId), world.checkpoints.keySet());
            var login = receiver.awaitPlayer(UUID.fromString(world.playerId));
            assertFalse(login.isDone());
            receiver.commit(Set.of(), proof.tailDigest());
            login.join();
            assertEquals(player, PlayerStateNbt.decodeValidated(Files.readAllBytes(players.resolve(world.playerId + ".dat"))));
            assertTrue(PresyncStore.includeUnconsumed(Set.of()).isEmpty());
        }
    }

    @Test
    void boundaryHandoffUsesOnlyFrozenWorldAndStillRequiresTheCentralCheckpoint() throws Exception {
        var key = new ChunkKey("minecraft:overworld", 1, 3);
        for (boolean reject : new boolean[]{true, false}) {
            TestWorld world = new TestWorld();
            world.boundary = true;
            world.rejectCheckpoint = reject;
            world.chunks.put(key, tag(key, 7));
            try (Pair pair = new Pair()) {
                var received = receive(pair, world);
                var sender = new PresyncSender(pair.a, world, "boundary", phase -> {
                    if ("snapshot_done".equals(phase)) {
                        assertEquals(0, world.captures, "接收方确认冻结前不能发送边界快照");
                        world.chunks.put(key, tag(key, 8));
                    }
                });
                if (reject) {
                    assertThrows(Exception.class, sender::run);
                    assertFalse(world.frozen);
                    assertEquals(1, world.captures);
                    pair.b.abort();
                    assertThrows(Exception.class, () -> received.get(5, TimeUnit.SECONDS));
                } else {
                    var proof = sender.run();
                    assertTrue(world.frozen);
                    assertEquals(1, world.captures);
                    assertEquals(1, proof.checkpointChunks());
                    var receiver = received.get(5, TimeUnit.SECONDS);
                    receiver.commit(Set.of(key), proof.tailDigest());
                    assertEquals(8, PresyncStore.take(key).getInt("revision"));
                }
            }
        }
    }

    @Test
    void finalMemoryStateOverridesOldSaveAndIncludesNewClaimsWithoutWaitingForUnknownChunks() throws Exception {
        ChunkKey loaded = new ChunkKey("minecraft:overworld", 26, 27);
        ChunkKey unknown = new ChunkKey("minecraft:overworld", 25, 27);
        ChunkKey newlyLoaded = new ChunkKey("minecraft:overworld", 27, 27);
        TestWorld world = new TestWorld();
        world.chunks.put(loaded, tag(loaded, 1));
        world.chunks.put(unknown, null); // 已获准但尚未生成；没有可读取的世界对象。
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            PresyncSender sender = new PresyncSender(pair.a, world, "tail-test", phase -> {
                if (phase.equals("snapshot_done")) {
                    world.chunks.put(loaded, tag(loaded, 2));
                    world.chunks.put(newlyLoaded, tag(newlyLoaded, 3));
                }
                if (phase.equals("caught_up")) {
                    // 旧存盘消息比内存修改更旧，不能放到最终内存快照之后覆盖它。
                    PresyncTaps.offer(loaded, tag(loaded, 1));
                }
            });
            var proof = sender.run();
            var receiver = received.get(5, TimeUnit.SECONDS);
            assertEquals(proof.tailDigest(), receiver.tailDigest());
            assertEquals(2, proof.checkpointChunks());
            assertEquals(Set.of(loaded.asString(), newlyLoaded.asString(), world.playerId), world.checkpoints.keySet());
            var waiting = PresyncStore.awaitPublication(loaded);
            var login = receiver.awaitPlayer(UUID.fromString(world.playerId));
            assertFalse(waiting.isDone());
            assertFalse(login.isDone());
            assertTrue(receiver.awaitPlayer(UUID.randomUUID()).isDone());
            assertNull(PresyncStore.take(loaded));
            assertFalse(Files.exists(players.resolve(world.playerId + ".dat")));
            receiver.commit(Set.of(loaded, newlyLoaded), proof.tailDigest());
            waiting.join();
            login.join();

            assertTrue(world.frozen, "成功后保持冻结，直到权威 COMMIT/ABORT");
            assertEquals(2, PresyncStore.take(loaded).getInt("revision"));
            assertEquals(3, PresyncStore.take(newlyLoaded).getInt("revision"));
            assertNull(PresyncStore.take(unknown), "不得为未知区块制造空 NBT");
            assertTrue(java.nio.file.Files.exists(players.resolve(world.playerId + ".dat")));
        }
    }

    @Test
    void releasedAfterInitialSnapshotCannotOverwriteNewerCentralVersion() throws Exception {
        ChunkKey key = new ChunkKey("minecraft:overworld", 4, 5);
        ChunkKey occupied = new ChunkKey("minecraft:overworld", -1, -2);
        TestWorld world = new TestWorld();
        world.chunks.put(key, tag(key, 1));
        world.chunks.put(occupied, tag(occupied, 1));
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            PresyncSender sender = new PresyncSender(pair.a, world, "unload-tail", phase -> {
                if (phase.equals("snapshot_done")) {
                    // A 在初始快照后保存 v2 并释放该块；B 仍暂存 v1，必须得到最后更新。
                    PresyncTaps.offer(key, tag(key, 2));
                    world.chunks.remove(key);
                }
            });
            var proof = sender.run();
            assertFalse(world.checkpoints.containsKey(key.asString()));
            received.get(5, TimeUnit.SECONDS).commit(Set.of(occupied), proof.tailDigest());
            assertNull(PresyncStore.take(key));
        }
    }

    @Test
    void abortDoesNotOverwritePlayerOrClearPreviousUnconsumedHandoff() throws Exception {
        TestWorld world = new TestWorld();
        Path official = players.resolve(world.playerId + ".dat");
        Files.writeString(official, "existing");
        ChunkKey previous = new ChunkKey("minecraft:overworld", 11, 12);
        ChunkKey key = new ChunkKey("minecraft:overworld", -1, -5);
        PresyncStore.put(previous, tag(previous, 71));
        world.chunks.put(key, tag(key, 4));
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            new PresyncSender(pair.a, world, "abort-after-ack", phase -> { }).run();
            var receiver = received.get(5, TimeUnit.SECONDS);
            assertEquals("existing", Files.readString(official));
            var login = receiver.awaitPlayer(UUID.fromString(world.playerId));
            var claim = PresyncStore.awaitPublication(key);
            receiver.cancel();
            receiver.cancel();
            assertThrows(java.io.IOException.class, () -> receiver.commit(Set.of(key), receiver.tailDigest()));
            assertTrue(login.isCompletedExceptionally());
            claim.join();
            assertEquals("existing", Files.readString(official));
            try (var files = Files.list(players)) {
                assertEquals(java.util.List.of(official), files.toList());
            }
            assertNull(PresyncStore.take(key));
            assertEquals(Set.of(previous), PresyncStore.includeUnconsumed(Set.of()));
            assertEquals(71, PresyncStore.take(previous).getInt("revision"));
        }
    }

    @Test
    void earlyCheckpointsReferenceOnlyTheUnchangedContentAndRetryARejectedReference() throws Exception {
        TestWorld world = new TestWorld();
        world.early = true;
        for (int i = 0; i < 160; ++i) {
            var key = new ChunkKey("minecraft:overworld", i, 0);
            var before = tag(key, 1);
            before.putLong("LastUpdate", 100);
            before.putByteArray("payload", new byte[2048]);
            before.put("nested", reorderedSections(false));
            world.chunks.put(key, before);
        }
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            var proof = new PresyncSender(pair.a, world, "early-test", phase -> {
                if (!"snapshot_done".equals(phase)) return;
                world.chunks.replaceAll((key, old) -> {
                    CompoundTag changed = old.copy();
                    changed.putLong("LastUpdate", 101);
                    changed.put("nested", reorderedSections(true));
                    if (key.x() % 4 == 0) changed.putInt("revision", 2);
                    return changed;
                });
            }).run();
            assertEquals(160, proof.checkpointChunks());
            assertEquals(160, world.drafts.size());
            assertEquals(120, world.references);
            assertEquals(42, world.checkpoints.size(), "40 个变化区块、1 个回退区块、1 名玩家");
            var receiver = received.get(10, TimeUnit.SECONDS);
            receiver.commit(Set.copyOf(world.chunks.keySet()), proof.tailDigest());
            world.chunks.forEach((key, value) -> assertEquals(value, PresyncStore.take(key)));
        }
    }

    // 同哈希键在复合标签中插入顺序不同，列表内部的内容仍完全相同。
    private static ListTag reorderedSections(boolean reverse) {
        var section = new CompoundTag();
        section.putInt(reverse ? "Aa" : "BB", 1);
        section.putInt(reverse ? "BB" : "Aa", 1);
        section.putLong("LastUpdate", 99L); // 只能剥离区块根节点的时钟。
        var list = new ListTag();
        list.add(section);
        return list;
    }

    @Test
    void parallelTailKeepsFullCheckpointAndExactPlayerVisibleStateAcrossBatches() throws Exception {
        TestWorld world = new TestWorld();
        // 跨越捕获批次、并行编码批次和回执窗口，混合纯时间变化和真实内容变化。
        for (int i = 0; i < 660; i++) {
            ChunkKey key = new ChunkKey("minecraft:overworld", i % 30 - 15, i / 30 - 11);
            CompoundTag initial = tag(key, i);
            initial.putLong("LastUpdate", 100);
            world.chunks.put(key, initial);
        }
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            var proof = new PresyncSender(pair.a, world, "parallel-tail", phase -> {
                if (!"snapshot_done".equals(phase)) return;
                world.chunks.replaceAll((key, original) -> {
                    var next = original.copy();
                    next.putLong("LastUpdate", 101);
                    if (key.x() % 3 == 0) next.putInt("revision", 999);
                    return next;
                });
            }).run();
            assertEquals(660, proof.checkpointChunks());
            var receiver = received.get(10, TimeUnit.SECONDS);
            assertEquals(proof.tailDigest(), receiver.tailDigest());
            receiver.commit(Set.copyOf(world.chunks.keySet()), proof.tailDigest());
            for (var entry : world.chunks.entrySet()) {
                assertEquals(entry.getValue(), PresyncStore.take(entry.getKey()));
                byte[] bytes = world.checkpoints.get(entry.getKey().asString());
                assertArrayEquals(ChunkUploadService.compress(entry.getValue()), bytes);
            }
        }
    }

    @Test
    void timeOnlyTailRestoresFinalTimestampAndDropsReleasedChunk() throws Exception {
        TestWorld world = new TestWorld();
        ChunkKey key = new ChunkKey("minecraft:overworld", -9, -6);
        ChunkKey released = new ChunkKey("minecraft:overworld", 5, 3);
        CompoundTag before = tag(key, 10);
        before.putLong("LastUpdate", 700);
        world.chunks.put(key, before);
        world.chunks.put(released, tag(released, 7));
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            var proof = new PresyncSender(pair.a, world, "time-only", phase -> {
                if ("snapshot_done".equals(phase)) {
                    var after = before.copy();
                    after.putLong("LastUpdate", 712);
                    world.chunks.put(key, after);
                    world.chunks.remove(released);
                }
            }).run();
            received.get(5, TimeUnit.SECONDS).commit(Set.of(key), proof.tailDigest());
            assertEquals(700, before.getLong("LastUpdate"), "不能改动原存盘线程的 NBT");
            assertNull(PresyncStore.take(released));
            assertEquals(Set.of(key), PresyncStore.includeUnconsumed(Set.of()));
            assertEquals(712, PresyncStore.take(key).getLong("LastUpdate"));
        }
    }

    @Test
    void transferCannotSealUnfinishedRedstoneOrPublishAfterABoundaryCancellation() throws Exception {
        var key = new ChunkKey("minecraft:overworld", 6, 11);
        for (boolean cancel : new boolean[]{true, false}) {
            var world = new TestWorld();
            world.boundary = true;
            world.chunks.put(key, tag(key, 1));
            world.boundaryReached = new CompletableFuture<>();
            try (Pair pair = new Pair()) {
                var received = receive(pair, world);
                var sender = new PresyncSender(pair.a, world, "mid-turn", phase -> { });
                var sent = CompletableFuture.supplyAsync(() -> {
                    try { return sender.run(); }
                    catch (Exception failure) { throw new CompletionException(failure); }
                });
                world.boundaryRequested.get(5, TimeUnit.SECONDS);
                assertFalse(world.paused);
                assertFalse(sent.isDone());
                assertFalse(received.isDone());
                assertTrue(world.checkpoints.isEmpty());
                assertEquals(0, world.captures);
                // 这一步模拟同刻的后续计划刻、方块事件和其他维度完成结算。
                world.chunks.put(key, tag(key, 2));
                if (cancel) {
                    world.boundaryReached.cancel(false);
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> sent.get(5, TimeUnit.SECONDS));
                    assertFalse(world.frozen || world.paused);
                    assertFalse(world.boundaryReached.complete(null));
                    assertTrue(world.checkpoints.isEmpty());
                    pair.b.abort();
                    assertThrows(Exception.class, () -> received.get(5, TimeUnit.SECONDS));
                } else {
                    world.boundaryReached.complete(null);
                    var proof = sent.get(5, TimeUnit.SECONDS);
                    var receiver = received.get(5, TimeUnit.SECONDS);
                    receiver.commit(Set.of(key), proof.tailDigest());
                    assertEquals(tag(key, 2), PresyncStore.take(key));
                }
            }
        }
    }

    @Test
    void frozenColumnsCanStageDuringUploadDrainButNeverPublishPlayersOrFinishEarly() throws Exception {
        verifyDrainBarrier(false);
    }

    @Test
    void failedUploadDrainAbortsEvenAfterTheLastFrozenColumnWasStaged() throws Exception {
        verifyDrainBarrier(true);
    }

    private void verifyDrainBarrier(boolean fail) throws Exception {
        var world = new TestWorld();
        var key = new ChunkKey("minecraft:overworld", 7, 5);
        world.chunks.put(key, tag(key, 8));
        world.drain = new CompletableFuture<>();
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            var sender = new PresyncSender(pair.a, world, "drain-overlap", phase -> { });
            var sent = CompletableFuture.supplyAsync(() -> {
                try {
                    return sender.run();
                } catch (Exception error) {
                    throw new CompletionException(error);
                }
            });
            try {
                world.columnStaged.get(4, TimeUnit.SECONDS);
                assertTrue(world.frozen && world.paused);
                assertFalse(sent.isDone());
                assertFalse(received.isDone(), "排空前不得发送 TAIL_DONE");
                assertFalse(world.checkpoints.containsKey(world.playerId), "玩家要在所有在途回执之后再封口");
                assertFalse(Files.exists(players.resolve(world.playerId + ".dat")));
                if (fail) {
                    world.drain.completeExceptionally(new java.io.IOException("模拟未确认的普通上行"));
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> sent.get(5, TimeUnit.SECONDS));
                    assertFalse(world.frozen);
                    assertFalse(received.isDone());
                    assertFalse(world.checkpoints.containsKey(world.playerId));
                    pair.b.abort();
                    assertThrows(java.util.concurrent.ExecutionException.class, () -> received.get(5, TimeUnit.SECONDS));
                } else {
                    world.drain.complete(null);
                    var proof = sent.get(5, TimeUnit.SECONDS);
                    var receiver = received.get(5, TimeUnit.SECONDS);
                    assertTrue(world.frozen);
                    assertEquals(Set.of(key.asString(), world.playerId), world.checkpoints.keySet());
                    receiver.commit(Set.of(key), proof.tailDigest());
                    assertEquals(world.chunks.get(key), PresyncStore.take(key));
                }
            } finally {
                world.drain.completeExceptionally(new java.io.IOException("测试结束"));
            }
        }
    }

    @Test
    void checkpointFailureUnfreezesAndCannotAcknowledgeTail() throws Exception {
        TestWorld world = new TestWorld();
        ChunkKey key = new ChunkKey("minecraft:overworld", -3, 4);
        world.chunks.put(key, tag(key, 8));
        world.rejectCheckpoint = true;
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            var sender = new PresyncSender(pair.a, world, "checkpoint-rejected", phase -> { });
            assertThrows(Exception.class, sender::run);
            assertFalse(world.frozen);
            assertFalse(received.isDone(), "不得在中心拒绝后发送 TAIL_DONE");
            pair.b.abort();
            assertThrows(Exception.class, () -> received.get(5, TimeUnit.SECONDS));
            assertFalse(Files.exists(players.resolve(world.playerId + ".dat")));
        }
    }

    @Test
    void mismatchedDecisionCannotReleaseChunkOrPlayer() throws Exception {
        var world = new TestWorld();
        var key = new ChunkKey("minecraft:overworld", 12, 13);
        world.chunks.put(key, tag(key, 2));
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            new PresyncSender(pair.a, world, "bad-digest", phase -> { }).run();
            var receiver = received.get(5, TimeUnit.SECONDS);
            var waiting = PresyncStore.awaitPublication(key);
            var login = receiver.awaitPlayer(UUID.fromString(world.playerId));
            assertThrows(java.io.IOException.class, () -> receiver.commit(Set.of(key), "0".repeat(64)));
            assertTrue(waiting.isCompletedExceptionally());
            assertTrue(login.isCompletedExceptionally());
            assertFalse(Files.exists(players.resolve(world.playerId + ".dat")));
            assertNull(PresyncStore.take(key));
        }
    }

    @Test
    void failureReadingLoadedTailAbortsInsteadOfAcknowledgingIncompleteState() throws Exception {
        TestWorld world = new TestWorld();
        ChunkKey key = new ChunkKey("minecraft:overworld", 1, 2);
        world.chunks.put(key, tag(key, 1));
        world.failFrozenCapture = true;
        try (Pair pair = new Pair()) {
            var received = receive(pair, world);
            PresyncSender sender = new PresyncSender(pair.a, world, "failed-tail", ignored -> { });
            assertThrows(Exception.class, sender::run);
            assertFalse(world.frozen, "提交前失败须恢复原组");
            assertFalse(received.isDone(), "不得发送 TAIL_DONE 让接收器提前确认");
            pair.b.abort();
            assertThrows(Exception.class, () -> received.get(5, TimeUnit.SECONDS));
        }
    }

    private CompletableFuture<PresyncReceiver> receive(Pair pair, TestWorld world) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                var receiver = new PresyncReceiver(pair.b, players, "receiver",
                        Set.of(UUID.fromString(world.playerId)), ignored -> { });
                receiver.run();
                return receiver;
            } catch (Exception error) {
                throw new CompletionException(error);
            }
        });
    }

    @Test
    void bothRootTimesCanAdvanceWithoutResendingNestedChangesOrLosingFieldRemoval() throws Exception {
        var world = new TestWorld();
        world.early = true;
        for (int x = 0; x < 6; ++x) {
            var key = new ChunkKey("minecraft:overworld", x, 0);
            var value = tag(key, 5);
            value.putLong("LastUpdate", 100);
            value.putLong("InhabitedTime", 300);
            var nested = new CompoundTag();
            nested.putLong("InhabitedTime", 700);
            value.put("nested", nested);
            world.chunks.put(key, value);
        }
        var tx = UUID.randomUUID();
        try (var center = new imsng.player_to_player.server.MergeReplayCenter(
                UUID.fromString(world.playerId), tx, world.chunks.keySet(), 0);
             Pair pair = new Pair()) {
            world.center = center;
            var received = receive(pair, world);
            var proof = new PresyncSender(pair.a, world, tx.toString(), phase -> {
                if (!"snapshot_done".equals(phase)) return;
                world.chunks.replaceAll((key, original) -> {
                    var updated = original.copy();
                    updated.putLong("InhabitedTime", 1L << 41);
                    if (key.x() != 1) updated.putLong("LastUpdate", 120);
                    switch (key.x()) {
                        case 2 -> updated.getCompound("nested").putLong("InhabitedTime", 800);
                        case 3 -> updated.putInt("InhabitedTime", 400);
                        case 4 -> updated.remove("InhabitedTime");
                        case 5 -> updated.remove("LastUpdate");
                    }
                    return updated;
                });
            }).run();
            received.get(10, TimeUnit.SECONDS).commit(world.chunks.keySet(), proof.tailDigest());
            world.chunks.forEach((key, value) -> assertEquals(value, PresyncStore.take(key)));
            assertTrue(center.reusedCount() >= 2, "仅居住时间改变的列也应使用预存快照");
            center.verify(world.chunks, true, 0, 0, "edge");
        } finally {
            PresyncStore.clear();
        }
    }

    @Test
    void replayThroughRealCheckpointBuffer() throws Exception {
        String folder = System.getProperty("p2p.merge.replay");
        Map<ChunkKey, CompoundTag> initial = new LinkedHashMap<>();
        if (folder == null) {
            for (int i = 0; i < 24; ++i) {
                var key = new ChunkKey("minecraft:overworld", i, 0);
                var tag = tag(key, i);
                tag.put("sections", reorderedSections(false));
                tag.putLong("LastUpdate", 100);
                tag.putLong("InhabitedTime", 0);
                initial.put(key, tag);
            }
        } else readRegionSample(Path.of(folder), initial);
        assertTrue(initial.size() > 2);
        int rounds = folder == null ? 1 : 6;
        for (int nanos : new int[]{0, 400}) {
            for (int round = 0; round < rounds; ++round) {
                for (boolean ticks : new boolean[]{false, true}) {
                    for (boolean early : new boolean[]{false, true}) replay(initial, early, nanos, ticks);
                }
            }
        }
    }

    private void replay(Map<ChunkKey, CompoundTag> initial, boolean early, int nanos, boolean ticks) throws Exception {
        TestWorld world = new TestWorld();
        world.chunks.putAll(initial);
        world.early = early;
        UUID tx = UUID.randomUUID();
        try (var center = new imsng.player_to_player.server.MergeReplayCenter(
                UUID.fromString(world.playerId), tx, initial.keySet(), nanos);
             Pair pair = new Pair()) {
            world.center = center;
            var received = receive(pair, world);
            long start = System.nanoTime();
            var proof = new PresyncSender(pair.a, world, tx.toString(), phase -> {
                if (!"snapshot_done".equals(phase)) return;
                int index = 0;
                for (var entry : world.chunks.entrySet()) {
                    CompoundTag updated = entry.getValue().copy();
                    updated.putLong("LastUpdate", updated.getLong("LastUpdate") + 10);
                    if (index++ % 3 == 0) {
                        updated.putLong("InhabitedTime", updated.getLong("InhabitedTime") + 43);
                        if (ticks) {
                            // 另一轮在相同坐标添加方块计划刻，验证实际内容改变时仍然传输完整终态。
                            var list = updated.getList("block_ticks", 10);
                            var task = new CompoundTag();
                            task.putString("i", "minecraft:stone");
                            task.putInt("x", entry.getKey().x() << 4);
                            task.putInt("z", entry.getKey().z() << 4);
                            task.putInt("y", 64);
                            task.putInt("t", 8);
                            task.putInt("p", 0);
                            list.add(task);
                            updated.put("block_ticks", list);
                        }
                    }
                    entry.setValue(updated);
                }
            }).run();
            long finish = System.nanoTime();
            received.get(10, TimeUnit.SECONDS).commit(initial.keySet(), proof.tailDigest());
            world.chunks.forEach((key, value) -> assertEquals(value, PresyncStore.take(key)));
            center.verify(world.chunks, early, (finish - start) / 1_000_000, (finish - world.freezeAt) / 1_000_000,
                    ticks ? "ticks" : "clocks");
            if (System.getProperty("p2p.merge.replay") == null) {
                assertEquals(early ? (ticks ? 16 : 24) : 0, center.reusedCount());
            }
        } finally {
            PresyncStore.clear();
        }
    }

    /** 只读标准压缩的 FULL 地形，最多 660 列，不接触玩家数据或启动该目录中的模组。 */
    private static void readRegionSample(Path folder, Map<ChunkKey, CompoundTag> output) throws Exception {
        try (var files = Files.list(folder)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".mca")).sorted().toList()) {
                try (var input = new java.io.RandomAccessFile(path.toFile(), "r")) {
                    for (int i = 0; i < 1024; i++) {
                        input.seek(i * 4L);
                        int sector = input.readInt() >>> 8;
                        if (sector < 2) continue;
                        input.seek(sector * 4096L);
                        int bytes = input.readInt() - 1;
                        if (input.readUnsignedByte() != 2 || bytes <= 0 || bytes > 2 * 1024 * 1024) continue;
                        byte[] compressed = new byte[bytes];
                        input.readFully(compressed);
                        try (var nbt = new java.io.DataInputStream(new java.util.zip.InflaterInputStream(
                                new java.io.ByteArrayInputStream(compressed)))) {
                            var tag = net.minecraft.nbt.NbtIo.read(nbt, net.minecraft.nbt.NbtAccounter.create(64L << 20));
                            if (!tag.getString("Status").endsWith("full")) continue;
                            output.put(new ChunkKey("minecraft:overworld", tag.getInt("xPos"), tag.getInt("zPos")), tag);
                            if (output.size() >= 660) return;
                        }
                    }
                }
            }
        }
    }

    private static CompoundTag tag(ChunkKey key, int revision) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", key.x());
        tag.putInt("zPos", key.z());
        tag.putInt("revision", revision);
        return tag;
    }

    private static final class TestWorld implements PresyncSender.SnapshotSource {
        final Map<ChunkKey, CompoundTag> chunks = new LinkedHashMap<>();
        final Map<String, byte[]> checkpoints = new LinkedHashMap<>();
        final String playerId = UUID.randomUUID().toString();
        boolean frozen;
        boolean paused;
        boolean rejectCheckpoint;
        boolean failFrozenCapture;
        final CompletableFuture<Void> boundaryRequested = new CompletableFuture<>();
        CompletableFuture<Void> boundaryReached = CompletableFuture.completedFuture(null);
        CompletableFuture<Void> drain = CompletableFuture.completedFuture(null);
        final CompletableFuture<Void> columnStaged = new CompletableFuture<>();
        CompoundTag player;
        boolean boundary;
        boolean early;
        imsng.player_to_player.server.MergeReplayCenter center;
        long freezeAt;
        final Map<String, byte[]> drafts = new LinkedHashMap<>();
        int references;
        public boolean earlyCheckpoints() { return early; }
        int captures;
        public boolean boundarySync() { return boundary; }
        public CompletableFuture<Void> pauseUploads() {
            assertTrue(frozen);
            paused = true;
            return drain;
        }
        public CompletableFuture<ControlMessage> requestCheckpoint(ControlMessage frame) {
            if (center != null) return center.request(frame);
            assertEquals(MessageType.MERGE_CHECKPOINT, frame.type());
            String key = frame.json().get("key").getAsString();
            String kind = frame.json().get("kind").getAsString();
            boolean reject = rejectCheckpoint;
            if ("draft".equals(kind)) {
                assertFalse(frozen || paused);
                drafts.put(key, frame.binary());
            } else {
                assertTrue(paused && frozen);
                if ("reference".equals(kind)) {
                    assertEquals(0, frame.binary().length);
                    assertEquals(101, frame.json().get("lastUpdate").getAsLong());
                    assertEquals(imsng.player_to_player.util.Sha256.hex(drafts.get(key)),
                            frame.json().get("basis").getAsString());
                    reject = ++references == 1;
                } else {
                    checkpoints.put(key, frame.binary());
                    if ("chunk".equals(kind)) columnStaged.complete(null);
                }
            }
            JsonObject ack = new JsonObject();
            ack.addProperty("accepted", !reject);
            return CompletableFuture.completedFuture(ControlMessage.of(MessageType.MERGE_CHECKPOINT, ack));
        }
        public Executor executor() { return Runnable::run; }
        public Set<ChunkKey> claimedChunks() { return Set.copyOf(chunks.keySet()); }
        public CompoundTag captureChunk(ChunkKey key) {
            captures++;
            if (frozen && failFrozenCapture) throw new IllegalStateException("模拟最终序列化失败");
            return chunks.get(key);
        }
        public Map<String, CompoundTag> capturePlayers() {
            if (player != null) return Map.of(playerId, player);
            ChunkKey occupied = chunks.entrySet().stream().filter(entry -> entry.getValue() != null)
                    .findFirst().orElseThrow().getKey();
            return Map.of(playerId, playerAt(occupied));
        }
        CompoundTag playerAt(ChunkKey occupied) {
            CompoundTag tag = new CompoundTag();
            tag.putUUID("UUID", UUID.fromString(playerId));
            tag.putString("Dimension", occupied.dimension());
            ListTag pos = new ListTag();
            pos.add(DoubleTag.valueOf(occupied.x() * 16 + 15.75));
            pos.add(DoubleTag.valueOf(65));
            pos.add(DoubleTag.valueOf(occupied.z() * 16 + 15.75));
            tag.put("Pos", pos);
            return tag;
        }
        public CompletableFuture<Void> freeze() {
            boundaryRequested.complete(null);
            return boundaryReached.thenRun(() -> {
                frozen = true;
                freezeAt = System.nanoTime();
            });
        }
        public void resume() { frozen = false; }
    }

    private static final class Pair implements AutoCloseable {
        final Wire first = new Wire(), second = new Wire();
        final ReliableChannel a, b;
        Pair() {
            first.peer = second;
            second.peer = first;
            a = new ReliableChannel(first, "sender-test");
            b = new ReliableChannel(second, "receiver-test");
        }
        public void close() {
            a.abort(); b.abort();
            first.worker.shutdownNow(); second.worker.shutdownNow();
        }
    }

    private static final class Wire implements P2PTransport {
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        volatile Consumer<byte[]> receiver;
        volatile boolean open = true;
        Wire peer;
        public void send(byte[] bytes) {
            if (open && peer.open) peer.worker.execute(() -> {
                Consumer<byte[]> target = peer.receiver;
                if (target != null && peer.open) target.accept(bytes);
            });
        }
        public void setReceiver(Consumer<byte[]> target) { receiver = target; }
        public boolean isOpen() { return open; }
        public void close() { open = false; }
        public String describe() { return "memory"; }
    }
}
