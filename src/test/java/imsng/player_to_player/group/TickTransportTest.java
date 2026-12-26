package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class TickTransportTest {
    private final UUID owner = UUID.randomUUID();

    private TickFrame.Prepared prepared() throws Exception {
        var data = new CompoundTag();
        data.putInt("xPos", 1);
        data.putInt("zPos", 2);
        data.putString("Status", "minecraft:full");
        var extra = new CompoundTag();
        extra.putInt("version", 1);
        data.put(ChunkState.KEY, extra);
        byte[] bytes = new byte[ExitPayloadProtocol.FRAGMENT_BYTES + 4096];
        new Random(44).nextBytes(bytes);
        data.putByteArray("content", bytes);
        return new TickFrame.Encoder(owner).prepare(44, Map.of(owner, new byte[]{5}),
                Map.of(new ChunkKey("minecraft:overworld", 1, 2), data), false);
    }

    private ControlMessage ack(ControlMessage part, boolean complete) {
        JsonObject reply = part.json().deepCopy();
        reply.addProperty("accepted", true);
        reply.addProperty("committed", complete);
        if (complete) reply.addProperty("epoch", 5);
        return ControlMessage.of(MessageType.TICK_COMMIT, reply);
    }

    @Test void fragmentCannotSubstituteForDurableReply() throws Exception {
        var update = prepared();
        var calls = new AtomicInteger();
        var hold = new CompletableFuture<ControlMessage>();
        var result = TickTransport.send(update, part -> {
            assertTrue(part.binary().length <= ExitPayloadProtocol.FRAGMENT_BYTES);
            if (calls.getAndIncrement() == 0) return CompletableFuture.completedFuture(ack(part, false));
            return hold;
        });
        assertEquals(2, calls.get());
        assertFalse(result.isDone());
        hold.complete(ack(TickTransport.part(update, 1), true));
        assertEquals(update.digest(), result.join().digest());
        assertEquals(5, result.join().epoch());
        assertThrows(java.util.concurrent.CompletionException.class, () ->
                TickTransport.send(update, part -> CompletableFuture.completedFuture(ack(part, true))).join());
        assertThrows(java.util.concurrent.CompletionException.class, () ->
                TickTransport.send(update, part -> CompletableFuture.completedFuture(ack(part, false))).join());
    }

    @Test void malformedOrMismatchedAcksAreNeverAccepted() throws Exception {
        var update = prepared();
        for (String field : new String[]{"transaction", "sequence", "sha256", "part", "accepted"}) {
            var outcome = TickTransport.send(update, part -> {
                var result = ack(part, part.json().get("part").getAsInt() == 1);
                result.json().remove(field);
                return CompletableFuture.completedFuture(result);
            });
            assertThrows(java.util.concurrent.CompletionException.class, outcome::join, field);
        }
    }
}
