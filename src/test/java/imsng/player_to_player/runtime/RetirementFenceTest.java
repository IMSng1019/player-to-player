package imsng.player_to_player.runtime;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RetirementFenceTest {
    @Test void stuckRetiredWorkerMustNotHoldTheGameScreenOrUnlockTheWorld() throws Exception {
        var fence = new RetirementFence(50);
        var tx = UUID.randomUUID();
        var worker = new CompletableFuture<Void>();
        assertFalse(fence.failed(tx));
        fence.confirm(tx);
        assertFalse(fence.failed(tx));
        var done = fence.stop(tx, () -> CompletableFuture.completedFuture(null), () -> worker);
        var error = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> done.get(3, java.util.concurrent.TimeUnit.SECONDS));
        assertInstanceOf(java.util.concurrent.TimeoutException.class, error.getCause());
        assertTrue(fence.failed(tx), "只有已确认交权的原事务可走退出提示");
        assertFalse(fence.failed(UUID.randomUUID()));
        assertFalse(worker.isDone(), "界面退出不能伪造计算服停服确认");
        worker.complete(null);
        assertTrue(fence.failed(tx), "迟到的停服信号不能重新开放已经失败的切换");
        assertThrows(IllegalStateException.class, () -> fence.directoryFence(tx,
                CompletableFuture.completedFuture(null), CompletableFuture.completedFuture(null)));
    }

    @Test void onlyConfirmedTransactionMayStartBothOperationsAndBothMustFinish() {
        for (boolean renderFirst : new boolean[]{true,false}) {
            var fence = new RetirementFence();
            var tx = UUID.randomUUID();
            var render = new CompletableFuture<Void>();
            var stopped = new CompletableFuture<Void>();
            AtomicInteger count = new AtomicInteger();
            assertThrows(IllegalStateException.class, () -> fence.stop(tx, () -> fail(), () -> fail()));
            fence.confirm(tx);
            assertThrows(IllegalStateException.class, () -> fence.stop(UUID.randomUUID(), () -> fail(), () -> fail()));
            var done = fence.stop(tx, () -> { count.incrementAndGet(); return render; },
                    () -> { count.incrementAndGet(); return stopped; });
            assertEquals(2, count.get(), "不能把原版停服串在渲染端清理之后");
            assertSame(done, fence.stop(tx, () -> fail(), () -> fail()));
            if (renderFirst) render.complete(null); else stopped.complete(null);
            assertFalse(done.isDone());
            if (renderFirst) stopped.complete(null); else render.complete(null);
            done.join();
            assertThrows(IllegalStateException.class, () -> fence.confirm(UUID.randomUUID()));
        }
    }

    @Test void playerCanRejoinAfterRealStopButOldDirectoryStaysLockedUntilProcessExit() {
        var fence = new RetirementFence();
        var tx = UUID.randomUUID();
        var oldProcess = new CompletableFuture<Void>();
        var earlierCleanup = new CompletableFuture<Void>();
        var stopped = new CompletableFuture<Void>();
        var rendered = new CompletableFuture<Void>();
        fence.confirm(tx);
        var handover = fence.stop(tx, () -> rendered, () -> stopped);
        assertThrows(IllegalStateException.class, () -> fence.directoryFence(tx, earlierCleanup, oldProcess));
        rendered.complete(null);
        assertThrows(IllegalStateException.class, () -> fence.directoryFence(tx, earlierCleanup, oldProcess));
        stopped.complete(null);
        assertTrue(handover.isDone());
        assertThrows(IllegalStateException.class, () -> fence.directoryFence(UUID.randomUUID(), earlierCleanup, oldProcess));
        var gate = fence.directoryFence(tx, earlierCleanup, oldProcess);
        assertFalse(gate.isDone());
        assertFalse(oldProcess.isDone());
        earlierCleanup.complete(null);
        assertFalse(gate.isDone(), "旧进程退出前不能开放安装目录");
        oldProcess.complete(null);
        assertDoesNotThrow(gate::join);
    }

    @Test void failureToReclaimTheProcessNeverAllowsNewWorldWrites() {
        var fence = new RetirementFence();
        var tx = UUID.randomUUID();
        fence.confirm(tx);
        fence.stop(tx, () -> CompletableFuture.completedFuture(null), () -> CompletableFuture.completedFuture(null));
        var oldProcess = new CompletableFuture<Void>();
        var gate = fence.directoryFence(tx, CompletableFuture.completedFuture(null), oldProcess);
        oldProcess.completeExceptionally(new IllegalStateException("旧进程仍然存活"));
        assertTrue(gate.isCompletedExceptionally());
    }

    @Test void rendererFailureStillStopsRetiredWriterWithoutReportingSuccessfulHandover() {
        var fence = new RetirementFence();
        var tx = UUID.randomUUID();
        fence.confirm(tx);
        var stop = new CompletableFuture<Void>();
        var result = fence.stop(tx, () -> { throw new IllegalStateException("old screen"); }, () -> stop);
        assertFalse(result.isDone());
        stop.complete(null);
        assertTrue(result.isCompletedExceptionally());
        assertTrue(fence.failed(tx));
        assertThrows(IllegalStateException.class, () -> fence.directoryFence(tx,
                CompletableFuture.completedFuture(null), CompletableFuture.completedFuture(null)));
    }
}
