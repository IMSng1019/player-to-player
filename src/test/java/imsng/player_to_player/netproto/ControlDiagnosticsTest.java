package imsng.player_to_player.netproto;

import com.google.gson.JsonObject;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.timeout.IdleStateEvent;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class ControlDiagnosticsTest {
    @Test
    void registeredRelayMustAnswerAnOrderedPingWithoutConsumingOtherReplies() {
        var connection = new NettyControlConnection(Map.of(), List.of(), false, Protocol.RID_BASE_DIALER);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        try {
            var request = connection.request(ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST));
            ControlMessage claim = channel.readOutbound();
            var ping = connection.request(ControlMessage.of(MessageType.PING));
            ControlMessage probe = channel.readOutbound();
            channel.writeInbound(claim.reply(MessageType.PONG, null, null));
            assertFalse(request.isDone());
            channel.writeInbound(probe.reply(MessageType.PONG, null, null));
            assertTrue(ping.isDone(), "登记后的 PONG 必须完成对应请求");
            assertEquals(MessageType.PONG, ping.join().type());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void silentControlChannelProbesBeforeDisconnectAndInboundResetsTheCounter() {
        var connection = new NettyControlConnection(Map.of(), List.of(), true, Protocol.RID_BASE_ACCEPTOR);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        try {
            // 连续写入时也可能遭遇单向中断，必须基于读空闲探测。
            connection.setPeerId(java.util.UUID.randomUUID());
            for (int i = 0; i < 3; i++) {
                channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);
                assertTrue(connection.isOpen());
                assertEquals(i == 0, connection.isResponsive());
                assertEquals(MessageType.PING, ((ControlMessage) channel.readOutbound()).type());
            }
            channel.writeInbound(ControlMessage.of(MessageType.PONG));
            assertTrue(connection.isResponsive());
            for (int i = 0; i < 4; i++) {
                channel.pipeline().fireUserEventTriggered(IdleStateEvent.READER_IDLE_STATE_EVENT);
                assertEquals(i < 3, connection.isOpen());
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void exceptionReasonsUseFixedCodesRatherThanPrivateEndpointText() {
        assertEquals("reset", NettyControlConnection.failureKind(new java.net.SocketException("connection reset")));
        assertEquals("aborted", NettyControlConnection.failureKind(new IOException("主机中止了连接")));
        assertEquals("unknown", NettyControlConnection.failureKind(new IOException("private contents")));
    }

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
