package imsng.player_to_player.runtime;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * v15 预同步在两个计算进程之间使用独立有界帧。每个逻辑屏障都会结束当前帧，
 * 不跨越确认边界预读。预同步结束后同一条可靠通道继续承载原游戏隧道协议。
 * 数据摘要仍只覆盖原始记录字节，不含这里的封装头。
 */
final class PresyncFrames {
    private static final int MAGIC = 0x50534631;
    private static final int HEADER = Integer.BYTES * 2;
    private static final int LIMIT = 65536;
    private PresyncFrames() { }

    static final class Output extends OutputStream {
        private final OutputStream wire;
        private final byte[] buffer = new byte[LIMIT];
        private int next = HEADER;
        Output(OutputStream wire) { this.wire = wire; }

        @Override public void write(int value) throws IOException {
            buffer[next++] = (byte) value;
            if (next == LIMIT) emit();
        }

        @Override public void write(byte[] data, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, data.length);
            while (length > 0) {
                int take = Math.min(length, LIMIT - next);
                System.arraycopy(data, offset, buffer, next, take);
                offset += take;
                length -= take;
                next += take;
                if (next == LIMIT) emit();
            }
        }

        private void emit() throws IOException {
            if (next == HEADER) return;
            ByteBuffer.wrap(buffer).putInt(MAGIC).putInt(next - HEADER);
            wire.write(buffer, 0, next);
            next = HEADER;
        }

        @Override public void flush() throws IOException {
            emit();
            wire.flush();
        }
    }

    static final class Input extends InputStream {
        private final DataInputStream wire;
        private final byte[] buffer = new byte[LIMIT - HEADER];
        private final ByteBuffer header = ByteBuffer.allocate(HEADER);
        private int offset, end;
        Input(InputStream wire) { this.wire = new DataInputStream(wire); }

        private void fill() throws IOException {
            if (offset < end) return;
            wire.readFully(header.array());
            int length = header.getInt(4);
            if (header.getInt(0) != MAGIC || length <= 0 || length > buffer.length)
                throw new IOException("预同步封装标识或长度非法");
            wire.readFully(buffer, 0, length);
            offset = 0;
            end = length;
        }

        @Override public int read() throws IOException {
            fill();
            return buffer[offset++] & 255;
        }

        @Override public int read(byte[] bytes, int start, int length) throws IOException {
            Objects.checkFromIndexSize(start, length, bytes.length);
            if (length == 0) return 0;
            fill();
            int take = Math.min(length, end - offset);
            System.arraycopy(buffer, offset, bytes, start, take);
            offset += take;
            return take;
        }

        /** 交还通道前必须完整消费最后一帧，拒绝无声明的尾部。 */
        void requireBoundary() throws IOException {
            if (offset != end) throw new IOException("预同步帧中有未消费的额外数据");
        }
    }
}
