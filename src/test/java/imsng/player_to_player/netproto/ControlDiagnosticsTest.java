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
