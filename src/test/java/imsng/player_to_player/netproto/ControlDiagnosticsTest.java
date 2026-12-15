package imsng.player_to_player.netproto;

import com.google.gson.JsonObject;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class ControlDiagnosticsTest {
    @Test
    void reentrantRequestsDuringCloseMustNeverLoseTheirCompletion() {
        var connection = new NettyControlConnection(Map.of(), List.of(), false, Protocol.RID_BASE_DIALER);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        try {
            var inFlight = connection.request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST));
            // 断线会同步触发上游回调。由回调启动的重试若在 clear 前登记，连超时器都无法再找到它。
            var nested = inFlight.handle((reply, failure) ->
                    connection.request(ControlMessage.of(MessageType.CHUNK_RELEASE)));
            channel.close();
            assertTrue(nested.join().isCompletedExceptionally(), "断连回调中新发请求必须立即失败");
            var late = connection.request(ControlMessage.of(MessageType.PLAYER_DATA_REQUEST));
            assertTrue(late.isCompletedExceptionally(), "迟到的 IO 任务不应再等待请求超时");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void errorCodeMustBeBoundedAndSingleLine() {
        JsonObject json = new JsonObject();
        assertEquals("unknown", NettyControlConnection.errorCode(json));
        for (String unsafe : List.of("two\nlines", "a".repeat(49), "code=other", "address.invalid")) {
            json.addProperty("code", unsafe);
            assertEquals("unknown", NettyControlConnection.errorCode(json));
        }
        json.addProperty("code", "metadata_stale_term");
        assertEquals("metadata_stale_term", NettyControlConnection.errorCode(json));
    }

    @Test
    void errorAndCloseStillCompleteOnlyTheirOwnRequests() {
        var connection = new NettyControlConnection(Map.of(), List.of(), false, Protocol.RID_BASE_DIALER);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        try {
            var first = connection.request(ControlMessage.of(MessageType.CHUNK_DATA_REQUEST));
            var second = connection.request(ControlMessage.of(MessageType.METADATA_ACK));
            ControlMessage request = channel.readOutbound();
            JsonObject error = new JsonObject();
            error.addProperty("code", "not_owner");
            error.addProperty("message", "private-response-body");
            ControlMessage reply = request.reply(MessageType.ERROR, error, null);
            channel.writeInbound(reply);
            assertSame(reply, first.getNow(null));
            assertFalse(second.isDone());
            channel.close();
            assertInstanceOf(IOException.class, assertThrows(CompletionException.class, second::join).getCause());
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
