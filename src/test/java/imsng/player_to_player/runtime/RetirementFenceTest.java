package imsng.player_to_player.runtime;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RetirementFenceTest {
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

    @Test void rendererFailureStillStopsRetiredWriterWithoutReportingSuccessfulHandover() {
        var fence = new RetirementFence();
        var tx = UUID.randomUUID();
        fence.confirm(tx);
        var stop = new CompletableFuture<Void>();
        var result = fence.stop(tx, () -> { throw new IllegalStateException("old screen"); }, () -> stop);
        assertFalse(result.isDone());
        stop.complete(null);
        assertTrue(result.isCompletedExceptionally());
    }
}
