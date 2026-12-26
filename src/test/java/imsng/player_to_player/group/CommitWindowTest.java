package imsng.player_to_player.group;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class CommitWindowTest {
    @Test void neverAdvancesEarlyButAvoidsLosingAFiftyMillisecondPulseForAThreeMillisecondDelay() {
        var due = new AtomicBoolean();
        var pending = new CompletableFuture<Void>();
        var nanos = new AtomicLong();
        var ready = new CommitWindow(due::get, pending, () -> false, nanos::get);
        assertFalse(ready.getAsBoolean());
        nanos.set(50_000_000);
        due.set(true);
        assertFalse(ready.getAsBoolean());
        nanos.addAndGet(3_000_000);
        pending.complete(null);
        assertTrue(ready.getAsBoolean());
        due.set(false);
        assertFalse(ready.getAsBoolean(), "早到的确认不能绕过下一刻的原版截止时间");
    }

    @Test void repeatedPollsCannotPostponeTimeoutOrPretendTheWriteWasAcknowledged() {
        var pending = new CompletableFuture<Void>();
        var nanos = new AtomicLong();
        var ready = new CommitWindow(() -> true, pending, () -> false, nanos::get);
        assertFalse(ready.getAsBoolean());
        for (int i = 0; i < 24; ++i) {
            nanos.addAndGet(1_000_000);
            assertFalse(ready.getAsBoolean());
        }
        nanos.addAndGet(1_000_000);
        assertTrue(ready.getAsBoolean(), "最长宽限只能为半个原版游戏刻");
        assertFalse(pending.isDone(), "宽限到期后仍由 START 回调检查结果和暂停演算");
    }

    @Test void exitingAndFailedWritesCannotLeaveTheWorkerWaiting() {
        var aborted = new AtomicBoolean();
        var pending = new CompletableFuture<Void>();
        var ready = new CommitWindow(() -> true, pending, aborted::get, () -> 20);
        assertFalse(ready.getAsBoolean());
        aborted.set(true);
        assertTrue(ready.getAsBoolean());
        aborted.set(false);
        pending.completeExceptionally(new IllegalStateException("存储不可用"));
        assertTrue(ready.getAsBoolean());
        assertTrue(pending.isCompletedExceptionally());
    }
}
