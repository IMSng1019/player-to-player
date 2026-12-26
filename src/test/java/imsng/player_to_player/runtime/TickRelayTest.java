package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.ExitPayloadProtocol;
import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TickRelayTest {
    final UUID host = UUID.randomUUID();
    final ChunkKey key = new ChunkKey("minecraft:overworld", 4, 7);
    final TickFrame.Encoder encoder = new TickFrame.Encoder(host);

    TickFrame.Prepared sample(int time, boolean baseline, int size) throws IOException {
        var tag = new CompoundTag();
        tag.putInt("xPos", key.x());
        tag.putInt("zPos", key.z());
        tag.putString("Status", "minecraft:full");
        tag.putLong("LastUpdate", time);
        tag.putLong("InhabitedTime", time + 9);
        tag.put(ChunkState.KEY, new CompoundTag());
        tag.getCompound(ChunkState.KEY).putInt("version", 1);
        var bytes = new byte[size];
        new java.util.Random(425).nextBytes(bytes);
        tag.putByteArray("test", bytes);
        var frame = encoder.prepare(time, Map.of(host, new byte[2048]), Map.of(key, tag), baseline);
        encoder.confirm(frame, frame.digest());
        return frame;
    }

    static ControlMessage part(TickFrame.Prepared frame, int index) {
        var meta = new JsonObject();
        meta.addProperty("transaction", frame.frame().transaction().toString());
        meta.addProperty("sequence", frame.frame().sequence());
        meta.addProperty("sha256", frame.digest());
        meta.addProperty("totalBytes", frame.byteCount());
        meta.addProperty("part", index);
        return ControlMessage.of(MessageType.TICK_COMMIT, meta, ExitPayloadProtocol.fragment(frame.wire(), index));
    }

    static ControlMessage ack(ControlMessage part, boolean end) {
        var meta = part.json().deepCopy();
        meta.addProperty("accepted", true);
        meta.addProperty("committed", end);
        if (end) meta.addProperty("epoch", 10);
        return ControlMessage.of(MessageType.TICK_COMMIT, meta);
    }

    @Test void onlyPublishContiguousMatchingFragmentsAfterACompleteReceipt() throws Exception {
        var chunks = new TickRelay(host);
        var seed = sample(1, true, 600_000);
        var head = part(seed, 0);
        var end = part(seed, 1);
        assertFalse(TickRelay.acknowledged(head, ack(head, true)));
        assertFalse(TickRelay.acknowledged(end, ack(end, false)));
        assertFalse(TickRelay.acknowledged(end, ack(head, false)));
        var bad = ack(end, true);
        bad.json().addProperty("sha256", "0".repeat(64));
        assertFalse(TickRelay.acknowledged(end, bad));
        assertTrue(TickRelay.acknowledged(head, ack(head, false)));
        assertTrue(TickRelay.acknowledged(end, ack(end, true)));
        assertNull(chunks.append(end));
        assertNull(chunks.append(head));
        var packet = chunks.append(end);
        assertArrayEquals(seed.wire(), packet.restore());
        assertNull(chunks.append(end));
        var flipped = part(seed, 1);
        flipped.binary()[2] ^= 1;
        assertNull(chunks.append(head));
        assertNull(chunks.append(flipped));
    }

    @Test void lateLinkSkipsUnusableDeltasAndCanRestartFromANewerBase() throws Exception {
        sample(1, true, 0);
        var stream = new TickRelay(host);
        var delta = sample(2, false, 0);
        assertNull(stream.append(part(delta, 0)));
        assertTrue(stream.needsBaseline());
        var seed = sample(3, true, 0);
        assertNotNull(stream.append(part(seed, 0)));
        assertFalse(stream.needsBaseline());
        var next = sample(4, false, 0);
        var packet = stream.append(part(next, 0));
        assertTrue(packet.bytes().length < next.byteCount());
        assertArrayEquals(next.wire(), packet.restore());
        assertNull(stream.append(part(next, 0)), "迟到确认不占第二次发送");
        assertFalse(stream.needsBaseline());
        sample(5, false, 0);
        assertNull(stream.append(part(sample(6, false, 0), 0)));
        assertTrue(stream.needsBaseline());
        assertNull(stream.append(part(seed, 0)));
        assertNotNull(stream.append(part(sample(7, true, 0), 0)));
        assertNull(new TickRelay(UUID.randomUUID()).append(part(seed, 0)));
    }

    @Test void rejectDamagedOrExpansionBeyondDeclaredSize() throws Exception {
        var frame = sample(1, true, 0);
        var packet = new TickRelay(host).append(part(frame, 0));
        assertThrows(IOException.class, () -> new TickRelay.Packet(-1, packet.bytes()).restore());
        assertThrows(IOException.class, () -> new TickRelay.Packet(frame.byteCount() - 1, packet.bytes()).restore());
        packet.bytes()[packet.bytes().length - 5] ^= 2;
        assertThrows(IOException.class, packet::restore);
    }
}
