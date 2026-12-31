package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkPreUnloadServiceTest {

    private static final ChunkKey KEY =
            new ChunkKey("minecraft:overworld", -7, 0);

    @Test
    void unloadDuringFailedTickDrainRemainsInTheIsolatedExitBundle() {
        var releases = new AtomicInteger();
        var service = service(false, false, true, releases, new AtomicReference<>(),
                new CompletableFuture<>(), new AtomicInteger());
        var ticks = new TickOutbox(1);
        ticks.seal(CompletableFuture.failedFuture(new IllegalStateException("最后一帧失去回执")));
        assertTrue(CompletableFuture.allOf(service.awaitQuiescent(), ticks.exitReady()).isCompletedExceptionally());
        // 此时普通释放已冻结，退出清单还未建立。副端掉线使远处的区块在本地隔离前卸载。
        var expected = new CompoundTag();
        expected.putInt("stock", 13);
        assertTrue(service.retainFrozenUnload(KEY, () -> expected));
        var fallback = new java.util.HashMap<ChunkKey, CompoundTag>();
        ticks.isolate();
        service.sealForLocalExit(fallback::put);
        assertEquals(expected, fallback.get(KEY));
        assertEquals(0, releases.get());
        assertTrue(ticks.drained().isCompletedExceptionally(), "本地副本不能替代中心确认");
    }

    @Test
    void normalExitCollectsTheLastUnloadBeforeManifestWithoutWritingAfterRetirement() {
        var service = service(false, false, true, new AtomicInteger(), new AtomicReference<>(),
                new CompletableFuture<>(), new AtomicInteger());
        var snapshots = new AtomicInteger();
        java.util.function.Supplier<CompoundTag> capture = () -> {
            var tag = new CompoundTag();
            tag.putInt("version", snapshots.incrementAndGet());
            return tag;
        };
        assertFalse(service.retainFrozenUnload(KEY, capture));
        service.awaitQuiescent().join();
        assertTrue(service.retainFrozenUnload(KEY, capture));
        assertTrue(service.retainFrozenUnload(KEY, capture));
        var preserved = new java.util.HashMap<ChunkKey, CompoundTag>();
        service.freezeForExit();
        service.drainFrozenSnapshots(preserved::put);
        assertEquals(2, preserved.get(KEY).getInt("version"));
        assertNull(service.snapshotForTransfer(KEY));
        service.retireAfterTransfer();
        assertFalse(service.retainFrozenUnload(KEY, capture));
        assertEquals(2, snapshots.get(), "普通运行和退休后都不能额外序列化区块");
    }

    @Test
    void localFallbackKeepsLastSnapshotWithoutFabricatingReleaseAck() {
        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger forgotten = new AtomicInteger();
        ChunkPreUnloadService service = service(false, false, true,
                new AtomicInteger(), new AtomicReference<>(), release, forgotten);
        var unloading = service.begin(KEY, true, this::snapshotFuture);
        var expected = service.snapshotForTransfer(KEY);
        var quiescent = service.awaitQuiescent();
        assertFalse(quiescent.isDone());
        var fallback = new java.util.HashMap<ChunkKey, CompoundTag>();
        service.sealForLocalExit(fallback::put);
        assertEquals(expected, fallback.get(KEY));
        assertTrue(quiescent.isDone());
        assertTrue(unloading.isDone());
        release.complete(null);
        assertEquals(0, forgotten.get());
    }

    @Test
    void immediateReloadWaitsForOldAckAndUploadCleanupOnlyAtSameCoordinate() {
        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger forgotten = new AtomicInteger();
        ChunkPreUnloadService service = service(false, false, true,
                new AtomicInteger(), new AtomicReference<>(), release, forgotten);
        service.begin(KEY, true, this::snapshotFuture);
        assertTrue(service.snapshotForTransfer(KEY) != null);
        CompletableFuture<Integer> observed = service.awaitRelease(KEY).thenApply(v -> forgotten.get());
        assertFalse(observed.isDone());
        assertTrue(service.awaitRelease(new ChunkKey("minecraft:the_end", -7, 0)).isDone());
        release.complete(null);
        assertEquals(1, observed.join());
        assertTrue(service.snapshotForTransfer(KEY) == null);
        assertTrue(service.awaitRelease(KEY).isDone());
    }

    @Test
    void idleUnloadsLeaveSpaceForTheWholeBatchAndStopDuringExit() {
        var ack = new CompletableFuture<Void>();
        var calls = new AtomicInteger();
        var service = service(false, false, true, calls, new AtomicReference<>(), ack, new AtomicInteger());
        // 本轮最多再清八列。已有 24 个待确认释放时还有余量，第 25 个必须让下一轮等待。
        for (int i = 0; i < 24; i++) {
            service.begin(new ChunkKey("minecraft:overworld", i, 0), false, this::snapshotFuture);
        }
        assertTrue(service.hasIdleCapacity());
        service.begin(KEY, false, this::snapshotFuture);
        assertEquals(25, calls.get());
        assertFalse(service.hasIdleCapacity());
        ack.complete(null);
        assertTrue(service.hasIdleCapacity());
        service.beginExitPreparation();
        assertFalse(service.hasIdleCapacity());
    }

    @Test
    void duplicateBeginSharesOneBarrierAndOneRelease() {
        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger releaseCalls = new AtomicInteger();
        ChunkPreUnloadService service = service(
                false, false, true, releaseCalls, new AtomicReference<>(),
                release, new AtomicInteger());

        CompletableFuture<Void> first = service.begin(KEY, false, this::snapshotFuture);
        CompletableFuture<Void> second = service.begin(KEY, true, this::snapshotFuture);

        assertSame(first, second);
        assertEquals(1, releaseCalls.get());
        assertFalse(first.isDone());
    }

    @Test
    void dirtyUnacknowledgedOrMissingBaselineEachRequiresFinalData() {
        assertFinalDataDecision(true, false, false, true);
        assertFinalDataDecision(false, true, false, true);
        assertFinalDataDecision(false, false, true, true);
        assertFinalDataDecision(false, false, false, false);
    }

    @Test
    void barrierCompletesOnlyAfterReleaseAckThenForgetsUploadState() {
        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger forgotten = new AtomicInteger();
        ChunkPreUnloadService service = service(
                false, false, true, new AtomicInteger(), new AtomicReference<>(),
                release, forgotten);

        CompletableFuture<Void> barrier = service.begin(KEY, false, this::snapshotFuture);

        assertFalse(barrier.isDone());
        assertEquals(0, forgotten.get());
        release.complete(null);
        assertTrue(barrier.isDone());
        assertFalse(barrier.isCompletedExceptionally());
        assertEquals(1, forgotten.get());
    }

    @Test
    void exitPreparationWaitsForBarriersAndFreezeRejectsNewBarrierCreation() {
        List<CompletableFuture<Void>> releases = new ArrayList<>();
        AtomicInteger releaseCalls = new AtomicInteger();
        ChunkPreUnloadService service = new ChunkPreUnloadService(
                ignored -> true,
                ignored -> false,
                ignored -> false,
                (key, payload) -> {
                    releaseCalls.incrementAndGet();
                    CompletableFuture<Void> future = new CompletableFuture<>();
                    releases.add(future);
                    return future;
                },
                ignored -> {
                },
                ignored -> new byte[]{1},
                Runnable::run);

        CompletableFuture<Void> first = service.begin(KEY, false, this::snapshotFuture);
        ChunkKey secondKey = new ChunkKey(KEY.dimension(), KEY.x() + 1, KEY.z());
        CompletableFuture<Void> second = service.begin(secondKey, false, this::snapshotFuture);
        service.beginExitPreparation();
        CompletableFuture<Void> quiescent = service.awaitQuiescent();

        assertFalse(quiescent.isDone());
        releases.get(0).complete(null);
        assertTrue(first.isDone());
        assertFalse(second.isDone());
        assertFalse(quiescent.isDone());

        releases.get(1).complete(null);
        assertTrue(second.isDone());
        assertTrue(quiescent.isDone());

        ChunkKey frozenKey = new ChunkKey(KEY.dimension(), KEY.x() + 2, KEY.z());
        CompletableFuture<Void> afterFreeze =
                service.begin(frozenKey, true, this::snapshotFuture);
        assertTrue(afterFreeze.isDone());
        assertFalse(afterFreeze.isCompletedExceptionally());
        assertEquals(2, releaseCalls.get(), "退出冻结后不得创建新的 release 屏障");
    }

    @Test
    void committedTransferReleasesSaveDependencyWithoutSendingLateSnapshot() {
        CompletableFuture<CompoundTag> snapshot = new CompletableFuture<>();
        AtomicInteger releaseCalls = new AtomicInteger();
        AtomicInteger forgotten = new AtomicInteger();
        ChunkPreUnloadService service = service(false, false, true,
                releaseCalls, new AtomicReference<>(), new CompletableFuture<>(), forgotten);
        CompletableFuture<Void> barrier = service.begin(KEY, true, () -> snapshot);
        assertFalse(barrier.isDone());

        service.retireAfterTransfer();

        assertTrue(barrier.isDone(), "COMMIT后旧所有者不应再阻塞原版保存依赖");
        assertFalse(barrier.isCompletedExceptionally());
        assertEquals(1, forgotten.get());
        snapshot.complete(snapshot());
        assertEquals(0, releaseCalls.get(), "COMMIT后的迟到快照无权再释放新主占用");
        assertTrue(service.begin(KEY, true, this::snapshotFuture).isDone());
        assertEquals(0, releaseCalls.get());
    }

    @Test
    void delayedRealtimeResponseCannotReleaseAfterRetirementOrLocalIsolation() {
        for (boolean retire : new boolean[]{true, false}) {
            var pending = new CompletableFuture<Void>();
            var releases = new AtomicInteger();
            var forgotten = new AtomicInteger();
            var service = new ChunkPreUnloadService(
                    key -> true, key -> true, key -> false, key -> pending,
                    (key, payload) -> {
                        releases.incrementAndGet();
                        return CompletableFuture.completedFuture(null);
                    },
                    key -> forgotten.incrementAndGet(), ignored -> new byte[]{1}, Runnable::run,
                    ignored -> { throw new AssertionError("已交权的旧服务不能发起重试"); });
            var unloading = service.begin(KEY, false, this::snapshotFuture);
            assertFalse(unloading.isDone());
            assertEquals(0, releases.get(), "最终释放应该排在旧实时请求之后");
            assertEquals(snapshot(), service.snapshotForTransfer(KEY), "等待时应允许预同步取得最后一帧");
            var local = new java.util.HashMap<ChunkKey, CompoundTag>();
            if (retire) service.retireAfterTransfer();
            else service.sealForLocalExit(local::put);
            assertTrue(unloading.isDone());
            pending.complete(null);
            assertEquals(0, releases.get());
            assertEquals(retire ? 1 : 0, forgotten.get());
            assertEquals(retire ? null : snapshot(), local.get(KEY));
        }
    }

    @Test
    void localSnapshotFailureKeepsBarrierAndRetriesWithFreshSnapshot() {
        AtomicInteger snapshots = new AtomicInteger();
        AtomicInteger releases = new AtomicInteger();
        AtomicReference<Runnable> retry = new AtomicReference<>();
        ChunkPreUnloadService service = new ChunkPreUnloadService(
                ignored -> true,
                ignored -> false,
                ignored -> true,
                ignored -> CompletableFuture.completedFuture(null),
                (key, payload) -> {
                    releases.incrementAndGet();
                    return CompletableFuture.completedFuture(null);
                },
                ignored -> {
                },
                ignored -> new byte[]{1},
                Runnable::run,
                retry::set);

        CompletableFuture<Void> barrier = service.begin(KEY, false, () -> {
            if (snapshots.incrementAndGet() == 1) {
                throw new IllegalStateException("snapshot failed");
            }
            return CompletableFuture.completedFuture(snapshot());
        });

        assertFalse(barrier.isDone(), "本地快照失败不能放行卸载");
        assertEquals(0, releases.get());
        retry.get().run();

        assertTrue(barrier.isDone());
        assertFalse(barrier.isCompletedExceptionally());
        assertEquals(2, snapshots.get());
        assertEquals(1, releases.get());
    }

    private void assertFinalDataDecision(boolean unsaved, boolean unacknowledged,
                                         boolean requiresInitialWrite,
                                         boolean expectPayload) {
        AtomicInteger snapshots = new AtomicInteger();
        AtomicReference<byte[]> payload = new AtomicReference<>();
        ChunkPreUnloadService service = service(
                unacknowledged, requiresInitialWrite, true,
                new AtomicInteger(), payload,
                CompletableFuture.completedFuture(null), new AtomicInteger());

        service.begin(KEY, unsaved, () -> {
            snapshots.incrementAndGet();
            return CompletableFuture.completedFuture(snapshot());
        }).join();

        assertEquals(expectPayload ? 1 : 0, snapshots.get());
        if (expectPayload) {
            assertEquals(1, payload.get().length);
        } else {
            assertNull(payload.get());
        }
    }

    private ChunkPreUnloadService service(
            boolean unacknowledged,
            boolean requiresInitialWrite,
            boolean claimed,
            AtomicInteger releaseCalls,
            AtomicReference<byte[]> payload,
            CompletableFuture<Void> release,
            AtomicInteger forgotten) {
        return new ChunkPreUnloadService(
                ignored -> claimed,
                ignored -> unacknowledged,
                ignored -> requiresInitialWrite,
                (key, bytes) -> {
                    releaseCalls.incrementAndGet();
                    payload.set(bytes);
                    return release;
                },
                ignored -> forgotten.incrementAndGet(),
                ignored -> new byte[]{1},
                Runnable::run);
    }

    private CompoundTag snapshot() {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", KEY.x());
        tag.putInt("zPos", KEY.z());
        return tag;
    }

    private CompletableFuture<CompoundTag> snapshotFuture() {
        return CompletableFuture.completedFuture(snapshot());
    }
}
