package imsng.player_to_player.runtime;

import imsng.player_to_player.group.ExitPayloadProtocol;
import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 每条备用流独占一份拼包器。网络回调只检查当前分片回执并加入有界队列，
 * 摘要、解码和压缩全部在本条流的独立发送线程执行。备用流背压不阻塞中心持久化。
 */
final class TickRelay {
    static final int LIMIT = 8 << 20;
    static final int PACKED_LIMIT = LIMIT + (64 << 10);
    private final UUID source;
    private byte[] buffer;
    private UUID transaction, instance;
    private int next;
    private long sequence, assembling;
    private String digest, expected;
    private volatile boolean waiting = true;
    private long nextRequest;

    TickRelay(UUID source) { this.source = source; }

    /** 限制重采频率。超大世界、持续拥堵时保留中心回源能力，不让每一刻都生成一次全量。 */
    synchronized boolean requestDue() {
        long now = System.nanoTime();
        if (!waiting || nextRequest != 0 && now - nextRequest < 0) return false;
        nextRequest = now + TimeUnit.SECONDS.toNanos(10);
        return true;
    }

    boolean needsBaseline() { return waiting; }

    void requireBaseline() { waiting = true; }

    static boolean acknowledged(ControlMessage request, ControlMessage response) {
        if (request.type() != MessageType.TICK_COMMIT || response.type() != MessageType.TICK_COMMIT) return false;
        var header = request.json();
        var ack = response.json();
        int total = JsonUtil.getInt(header, "totalBytes", -1);
        int index = JsonUtil.getInt(header, "part", -1);
        if (total < 1 || total > LIMIT || index < 0 || index >= ExitPayloadProtocol.fragmentCount(total)) return false;
        int remaining = total - index * ExitPayloadProtocol.FRAGMENT_BYTES;
        boolean last = remaining <= ExitPayloadProtocol.FRAGMENT_BYTES;
        String hash = JsonUtil.getString(header, "sha256", "");
        String id = JsonUtil.getString(header, "transaction", "");
        long seq = JsonUtil.getLong(header, "sequence", 0);
        return request.binary().length == Math.min(remaining, ExitPayloadProtocol.FRAGMENT_BYTES)
                && JsonUtil.getBoolean(ack, "accepted", false)
                && last == JsonUtil.getBoolean(ack, "committed", false)
                && (!last || JsonUtil.getLong(ack, "epoch", 0) > 0)
                && index == JsonUtil.getInt(ack, "part", -1)
                && seq > 0 && seq == JsonUtil.getLong(ack, "sequence", 0)
                && id.length() == 36 && id.equals(JsonUtil.getString(ack, "transaction", ""))
                && hash.length() == 64 && hash.equals(JsonUtil.getString(ack, "sha256", ""));
    }

    /** 只允许已通过 acknowledged 的分片进入。重复的确认不会回滚连续性游标。 */
    Packet append(ControlMessage part) throws IOException {
        var header = part.json();
        int index = header.get("part").getAsInt();
        int total = header.get("totalBytes").getAsInt();
        long seq = header.get("sequence").getAsLong();
        UUID id = UUID.fromString(header.get("transaction").getAsString());
        String sha = header.get("sha256").getAsString();
        if (seq <= sequence) return null;
        if (index == 0 && total > 0 && total <= LIMIT) {
            next = 0;
            buffer = new byte[total];
            transaction = id;
            expected = sha;
            assembling = seq;
        }
        if (buffer == null || !id.equals(transaction) || next != index || !expected.equals(sha)
                || total != buffer.length || assembling != seq) return lost();
        int offset = index * ExitPayloadProtocol.FRAGMENT_BYTES;
        if (part.binary().length != Math.min(total - offset, ExitPayloadProtocol.FRAGMENT_BYTES)) return lost();
        System.arraycopy(part.binary(), 0, buffer, offset, part.binary().length);
        if (++next < ExitPayloadProtocol.fragmentCount(total)) return null;
        byte[] wire = buffer;
        buffer = null;
        if (!sha.equals(Sha256.hex(wire))) return lost();
        TickFrame frame = TickFrame.decode(wire);
        if (!frame.owner().equals(source) || !frame.transaction().equals(id) || frame.sequence() != seq
                || instance != null && !instance.equals(frame.instance())) return lost();
        if (!frame.baseline() && (waiting || seq != sequence + 1 || !frame.previous().equals(digest))) return lost();
        Packet packed = Packet.pack(wire);
        instance = frame.instance();
        sequence = seq;
        digest = sha;
        waiting = false;
        return packed;
    }

    private Packet lost() {
        waiting = true;
        buffer = null;
        return null;
    }

    /** 变化列已有 NBT 压缩。整帧再次压缩主要消除大量相同的维度名和时钟。 */
    record Packet(int length, byte[] bytes) {
        static Packet pack(byte[] wire) throws IOException {
            var buffer = new ByteArrayOutputStream(4096);
            try (var zip = new GZIPOutputStream(buffer)) { zip.write(wire); }
            return new Packet(wire.length, buffer.toByteArray());
        }

        byte[] restore() throws IOException {
            if (length <= 0 || length > LIMIT || bytes.length < 1 || bytes.length > PACKED_LIMIT)
                throw new IOException("备用时间帧超过传输限制");
            try (var zip = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                byte[] wire = zip.readNBytes(length);
                if (wire.length != length || zip.read() != -1) throw new IOException("备用时间帧长度不一致");
                return wire;
            }
        }
    }
}
