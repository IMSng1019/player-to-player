package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TeleportDispatchTest {
    private final UUID player = UUID.randomUUID();
    private final TeleportDispatch dispatch = new TeleportDispatch();

    @Test void timeoutIncludesOnlyLastKnownWaitReason() {
        var retries = new java.util.ArrayDeque<Runnable>();
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var controlled = new TeleportDispatch(retries::add, clock::get);
        var pending = result(false, true);
        pending.json().addProperty("teleportWait", "ownership");
        var answer = controlled.send(player, () -> CompletableFuture.completedFuture(pending));
        clock.set(TimeUnit.SECONDS.toNanos(15));
        retries.remove().run();
        assertTrue(answer.join().contains("区块授权"));
        assertTrue(answer.join().contains("未执行"));

        pending.json().addProperty("teleportWait", "untrusted");
        var unknown = controlled.send(player, () -> CompletableFuture.completedFuture(pending));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(15));
        retries.remove().run();
        assertFalse(unknown.join().contains("untrusted"));
        assertTrue(unknown.join().contains("未执行"));
    }

    @Test void laterTeleportCannotBeUndoneByFirstDestinationsRetry() throws Exception {
        var initial = new CompletableFuture<ControlMessage>();
        var attempts = new AtomicInteger();
        var first = dispatch.send(player, () -> attempts.incrementAndGet() == 1
                ? initial : CompletableFuture.completedFuture(result(true, false)));
        var second = dispatch.send(player, () -> CompletableFuture.completedFuture(result(true, false)));
        assertFalse(second.isDone(), "同一玩家有未确认请求时先等待回执");
        initial.complete(result(false, true));
        assertEquals("ok", second.get(3, TimeUnit.SECONDS));
        assertTrue(first.get(3, TimeUnit.SECONDS).contains("取代"));
        assertEquals(1, attempts.get(), "第一次还在加载目的区块，新 TP 生效后不得回传到旧位置");
    }

    private static ControlMessage result(boolean executed, boolean pending) {
        JsonObject json = new JsonObject();
        json.addProperty("executed", executed);
        json.addProperty("teleportPending", pending);
        json.addProperty("message", executed ? "ok" : "denied");
        return ControlMessage.of(MessageType.COMMAND_RELAY, json);
    }

    @Test void scheduledRetryCannotSupersedeANewerCommand() {
        var retries = new java.util.ArrayDeque<Runnable>();
        var controlled = new TeleportDispatch(retries::add);
        AtomicInteger calls = new AtomicInteger();
        var old = controlled.send(player, () -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(result(false, true));
        });
        var newer = controlled.send(player, () -> CompletableFuture.completedFuture(result(true, false)));
        retries.remove().run();
        assertTrue(old.join().contains("取代"));
        assertEquals("ok", newer.join());
        assertEquals(1, calls.get());
        assertTrue(retries.isEmpty());
    }

    @Test void onlyLatestUnsentTeleportWaitsAndOtherPlayersProceedIndependently() {
        var pending = new CompletableFuture<ControlMessage>();
        var first = dispatch.send(player, () -> pending);
        var middle = dispatch.send(player, () -> fail("不能下发已被取代的等待指令"));
        var last = dispatch.send(player, () -> CompletableFuture.completedFuture(result(true, false)));
        assertFalse(last.isDone());
        assertTrue(middle.join().contains("取代"));
        assertEquals("ok", dispatch.send(UUID.randomUUID(), () ->
                CompletableFuture.completedFuture(result(true, false))).getNow(null));
        pending.completeExceptionally(new TimeoutException());
        assertTrue(first.join().contains("未确认"));
        assertEquals("ok", last.join());
    }

    @Test void malformedPendingIsNotPermissionToRetry() {
        var retries = new java.util.ArrayDeque<Runnable>();
        var reply = result(false, true);
        reply.json().addProperty("executed", "unknown");
        var answer = new TeleportDispatch(retries::add).send(player, () -> CompletableFuture.completedFuture(reply));
        assertTrue(retries.isEmpty());
        assertTrue(answer.isDone());
    }

    @Test void cancellationWhileWaitingForMergeDoesNotTeleportAtTheNextHost() {
        var retries = new java.util.ArrayDeque<Runnable>();
        var controlled = new TeleportDispatch(retries::add);
        var routed = new AtomicInteger();
        var request = controlled.send(player, () -> {
            var pending = result(false, true);
            pending.json().addProperty("teleportWait", "ownership");
            return CompletableFuture.completedFuture(routed.incrementAndGet() == 1 ? pending : result(true, false));
        });
        assertTrue(request.cancel(false));
        assertEquals(1, retries.size());
        retries.remove().run();
        assertTrue(request.isCancelled());
        assertEquals(1, routed.get(), "取消后即使目标组已经就绪，也不能再次路由旧传送");
        assertTrue(retries.isEmpty());
        assertEquals("ok", controlled.send(player, () -> CompletableFuture.completedFuture(result(true, false))).join());
    }

    @Test void reselectsHostOnlyAfterExplicitNonExecution() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var answer = dispatch.send(player, () -> CompletableFuture.completedFuture(
                result(calls.incrementAndGet() == 2, true)));
        assertEquals("ok", answer.get(3, TimeUnit.SECONDS));
        assertEquals(2, calls.get());
    }

    @Test void timeoutOrRejectionMustNotReplayTeleport() {
        AtomicInteger calls = new AtomicInteger();
        var uncertain = dispatch.send(player, () -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new TimeoutException());
        });
        assertTrue(uncertain.join().contains("未确认"));
        assertEquals("denied", dispatch.send(player, () -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(result(false, false));
        }).join());
        assertEquals(2, calls.get());
    }
}
