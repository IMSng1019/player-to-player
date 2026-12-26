package imsng.player_to_player.group;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.UUID;

import imsng.player_to_player.registry.ChunkKey;

/** 逐 Tick 复合帧编解码。区块与玩家已经独立 gzip，时间差异占两个长整型。 */
final class TickWire {
    private static final int MAGIC = 0x544b4631;
    private TickWire() { }

    static byte[] encode(TickFrame frame) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(8192);
        try (var out = new DataOutputStream(buffer)) {
            out.writeInt(MAGIC);
            uuid(out, frame.owner());
            uuid(out, frame.instance());
            uuid(out, frame.transaction());
            out.writeLong(frame.sequence());
            out.writeLong(frame.tick());
            out.writeUTF(frame.previous());
            var players = frame.players();
            out.writeInt(players.size());
            for (var id : players.keySet().stream().sorted().toList()) {
                uuid(out, id);
                payload(out, players.get(id));
            }
            out.writeInt(frame.columns().size());
            for (var column : frame.columns()) {
                if (column.key().dimension().length() > 256) throw new IOException("时间帧维度名过长");
                out.writeUTF(column.key().dimension());
                out.writeInt(column.key().x());
                out.writeInt(column.key().z());
                if (column.clockOnly()) {
                    out.writeInt(0);
                    out.writeLong(column.updated());
                    out.writeLong(column.inhabited());
                } else payload(out, column.full());
            }
            if (out.size() > TickFrame.MAX_WIRE) throw new IOException("时间帧超过总长度上限");
        }
        return buffer.toByteArray();
    }

    static TickFrame decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > TickFrame.MAX_WIRE)
            throw new IOException("时间帧长度非法");
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != MAGIC) throw new IOException("时间帧版本错误");
            UUID owner = uuid(in), instance = uuid(in), tx = uuid(in);
            long sequence = in.readLong(), tick = in.readLong();
            String previous = in.readUTF();
            int members = in.readInt();
            if (members < 1 || members > TickFrame.MAX_MEMBERS) throw new IOException("时间帧玩家数量非法");
            var players = new HashMap<UUID, byte[]>();
            for (int n = 0; n < members; n++) {
                UUID player = uuid(in);
                if (players.put(player, payload(in, in.readInt(), PlayerStateNbt.MAX_PLAYER_NBT_BYTES)) != null)
                    throw new IOException("时间帧玩家重复");
            }
            int rows = in.readInt();
            if (rows < 0 || rows > TickFrame.MAX_COLUMNS) throw new IOException("时间帧区块数量非法");
            var columns = new ArrayList<TickFrame.Column>(rows);
            for (int n = 0; n < rows; n++) {
                String dim = in.readUTF();
                if (dim.isBlank() || dim.length() > 256) throw new IOException("时间帧维度名称非法");
                var key = new ChunkKey(dim, in.readInt(), in.readInt());
                int length = in.readInt();
                if (length == 0) columns.add(new TickFrame.Column(key, null, in.readLong(), in.readLong()));
                else columns.add(new TickFrame.Column(key, payload(in, length, ChunkDelta.MAX_PAYLOAD_BYTES), 0, 0));
            }
            if (in.available() != 0) throw new IOException("时间帧含未声明的尾部");
            return new TickFrame(owner, instance, tx, sequence, tick, previous, players, columns);
        } catch (IllegalArgumentException ex) {
            throw new IOException("时间帧字段错误", ex);
        }
    }

    private static void payload(DataOutputStream out, byte[] payload) throws IOException {
        if ((long) out.size() + payload.length + 4 > TickFrame.MAX_WIRE) throw new IOException("时间帧过大");
        out.writeInt(payload.length);
        out.write(payload);
    }

    private static byte[] payload(DataInputStream in, int length, long limit) throws IOException {
        if (length < 1 || length > limit || length > in.available()) throw new IOException("时间帧的数据长度错误");
        return in.readNBytes(length);
    }

    private static void uuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }
    private static UUID uuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }
}
