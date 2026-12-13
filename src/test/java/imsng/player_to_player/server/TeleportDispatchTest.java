package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TeleportDispatchTest {
    private static ControlMessage result(boolean executed, boolean pending) {
        JsonObject json = new JsonObject();
        json.addProperty("executed", executed);
        json.addProperty("teleportPending", pending);
        json.addProperty("message", executed ? "ok" : "denied");
        return ControlMessage.of(MessageType.COMMAND_RELAY, json);
    }

    @Test void reselectsHostOnlyAfterExplicitNonExecution() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var answer = TeleportDispatch.send(() -> CompletableFuture.completedFuture(
                result(calls.incrementAndGet() == 2, true)));
        assertEquals("ok", answer.get(3, TimeUnit.SECONDS));
        assertEquals(2, calls.get());
    }

    @Test void timeoutOrRejectionMustNotReplayTeleport() {
        AtomicInteger calls = new AtomicInteger();
        var uncertain = TeleportDispatch.send(() -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new TimeoutException());
        });
        assertTrue(uncertain.join().contains("未确认"));
        assertEquals("denied", TeleportDispatch.send(() -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(result(false, false));
        }).join());
        assertEquals(2, calls.get());
    }
}
