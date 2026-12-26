package imsng.player_to_player.group;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import static org.junit.jupiter.api.Assertions.*;

class TickOutboxTest {
    @Test void nextWorldPulseWaitsForDurabilityAndPublishesOnlyThatFramesPackets() {
        var outbox = new TickOutbox(4);
        var delivered = new ArrayList<Integer>();
        var ack = new CompletableFuture<Void>();
        assertTrue(outbox.enqueue(() -> delivered.add(1)));
        assertTrue(outbox.enqueue(() -> {
            assertFalse(outbox.enqueue(() -> fail("已放行的包不能再次入队")));
            delivered.add(2);
        }));
        outbox.seal(ack);
        assertFalse(outbox.poll());
        assertFalse(outbox.drained().isDone());
        assertTrue(outbox.enqueue(() -> delivered.add(3)));
        assertThrows(IllegalStateException.class, () -> outbox.seal(CompletableFuture.completedFuture(null)));
        assertTrue(delivered.isEmpty());
        ack.complete(null);
        assertTrue(outbox.drained().isDone());
        assertTrue(delivered.isEmpty(), "后台 ACK 不能操作连接");
        assertTrue(outbox.poll());
        assertEquals(List.of(1,2), delivered);
        outbox.seal(CompletableFuture.completedFuture(null));
        assertTrue(outbox.poll());
        assertEquals(List.of(1,2,3), delivered);
    }

    @Test void rejectedRosterCanResealWithoutAcknowledgingOrLosingQueuedChanges() {
        var outbox = new TickOutbox(5);
        var delivered = new ArrayList<Integer>();
        outbox.enqueue(() -> delivered.add(5));
        outbox.seal(CompletableFuture.failedFuture(new TickTransport.RosterChanged()));
        outbox.enqueue(() -> delivered.add(8));
        assertThrows(CompletionException.class, outbox::poll);
        outbox.retry();
        assertTrue(delivered.isEmpty());
        outbox.seal(CompletableFuture.completedFuture(null));
        assertTrue(outbox.poll());
        assertEquals(List.of(5,8), delivered);
    }

    @Test void inputsWaitForEarlierCommitAndRemainOrdered() {
        var gate = new TickOutbox(4);
        var output = new ArrayList<Integer>();
        var pending = new CompletableFuture<Void>();
        gate.seal(pending);
        gate.input(() -> output.add(1));
        assertFalse(gate.poll());
        assertTrue(output.isEmpty());
        pending.complete(null);
        gate.input(() -> output.add(2));
        assertTrue(output.isEmpty());
        assertTrue(gate.poll());
        gate.releaseInputs();
        gate.input(() -> output.add(3));
        assertEquals(List.of(1,2,3), output);
    }

    @Test void offlineCaptureSurvivesLostAcknowledgmentWithoutReleasingTheNormalBarrier() {
        var box = new TickOutbox(3);
        var ack = new CompletableFuture<Void>();
        box.enqueue(() -> fail("断开的写者不得继续广播"));
        box.seal(ack);
        var normal = box.drained();
        var stop = box.exitReady();
        assertFalse(stop.isDone());
        box.isolate();
        assertTrue(stop.isDone());
        assertTrue(box.exitReady().isDone());
        assertFalse(normal.isDone(), "离线保存绝不能替代交接需要的中心回执");
        ack.completeExceptionally(new IllegalStateException("IPC 断开"));
        assertTrue(normal.isCompletedExceptionally());
        assertFalse(box.poll());

        var failed = new TickOutbox(1);
        failed.seal(CompletableFuture.failedFuture(new IllegalStateException("连接先断开")));
        assertTrue(failed.exitReady().isCompletedExceptionally());
        failed.isolate();
        assertDoesNotThrow(() -> failed.exitReady().join());
        assertTrue(failed.drained().isCompletedExceptionally());
    }

    @Test void failingOrClosingWorkersDoNotLeakAnyDeferredPacket() {
        var failed = new TickOutbox(3);
        failed.enqueue(() -> fail("失败的数据不得广播"));
        failed.seal(CompletableFuture.failedFuture(new IllegalStateException("failed disk")));
        assertThrows(CompletionException.class, failed::poll);
        var closed = new TickOutbox(1);
        var ack = new CompletableFuture<Void>();
        closed.enqueue(() -> fail("旧世界已经退出"));
        closed.seal(ack);
        assertThrows(IllegalStateException.class, () -> closed.enqueue(() -> {}));
        closed.close();
        ack.complete(null);
        assertFalse(closed.poll());
        assertTrue(closed.enqueue(() -> fail("关闭后也不能绕过门控")));
    }
}
