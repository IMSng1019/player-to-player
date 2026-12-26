package imsng.player_to_player.runtime;

import imsng.player_to_player.group.PresyncProtocol;
import imsng.player_to_player.metadata.MetadataTransferFence;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class PresyncFramesTest {
    @Test void frameBatchesClockUpdatesButNeverPullsTheNextGameHeader() throws Exception {
        var wire = new ByteArrayOutputStream();
        var out = new DataOutputStream(new PresyncFrames.Output(wire));
        for (int i = 0; i < 121; ++i)
            PresyncProtocol.writeChunkClocks(out, "minecraft:overworld;" + i + ";0", i, i + 70, null);
        assertEquals(0, wire.size(), "记录不应逐条把 IPC 缓冲刷空");
        PresyncProtocol.writeMarker(out, PresyncProtocol.TYPE_TAIL_DONE);
        var fence = new MetadataTransferFence("test", 2, 5);
        fence.write(out, false);
        byte[] game = new byte[]{9, 8, 7, 6};
        wire.write(game);
        class Counted extends ByteArrayInputStream {
            int calls;
            Counted(byte[] bytes) { super(bytes); }
            @Override public int read(byte[] b, int off, int len) { ++calls; return super.read(b, off, len); }
            @Override public int read() { ++calls; return super.read(); }
        }
        var counted = new Counted(wire.toByteArray());
        var input = new PresyncFrames.Input(counted);
        var in = new DataInputStream(input);
        for (int i = 0; i < 121; ++i) {
            assertEquals(PresyncProtocol.TYPE_CHUNK_CLOCKS, in.readByte());
            assertEquals("minecraft:overworld;" + i + ";0", in.readUTF());
            assertEquals(i, in.readLong());
            assertEquals(i + 70, in.readLong());
            assertEquals(0, in.readInt());
        }
        assertThrows(IOException.class, input::requireBoundary);
        assertEquals(PresyncProtocol.TYPE_TAIL_DONE, in.readByte());
        input.requireBoundary();
        assertEquals(2, counted.calls);
        assertEquals(fence, MetadataTransferFence.read(in, false));
        input.requireBoundary();
        assertEquals(4, counted.calls, "两次帧头与两次载荷读取");
        assertArrayEquals(game, counted.readAllBytes());
    }

    @Test void fragmentedAndOversizeRecordsAreBounded() throws Exception {
        var wire = new ByteArrayOutputStream();
        var bytes = new byte[360_000];
        new Random(9876).nextBytes(bytes);
        var out = new PresyncFrames.Output(wire);
        out.write(bytes);
        out.flush();
        var input = new PresyncFrames.Input(new ByteArrayInputStream(wire.toByteArray()) {
            @Override public int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(3, len)); }
        });
        assertArrayEquals(bytes, input.readNBytes(bytes.length));
        input.requireBoundary();
        for (int length : new int[]{-1, 0, 65536, Integer.MAX_VALUE}) {
            byte[] invalid = wire.toByteArray();
            ByteBuffer.wrap(invalid).putInt(4, length);
            assertThrows(IOException.class, () -> new PresyncFrames.Input(new ByteArrayInputStream(invalid)).read());
        }
        assertThrows(IOException.class, () -> new PresyncFrames.Input(
                new ByteArrayInputStream(wire.toByteArray(), 0, 100)).read());
    }
}
