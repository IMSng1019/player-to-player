package imsng.player_to_player.group;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * 预同步线协议（Phase 3，跑在 {@code ReliableChannel} 的有序可靠字节流上）。
 * <p>
 * 会话头（{@code TcpTunnel.writeHeader} 的 JSON，op=presync）之后，双向各自
 * 发送定长类型 + 变长载荷的记录流：
 * <pre>
 *   发送方（让出方 A）→ 接收方（接管方 B）：
 *     byte  CHUNK(1)          UTF chunkKey, int len, byte[len] gzip 区块 NBT
 *     byte  PLAYER(2)         UTF playerUuid, int len, byte[len] gzip 玩家 NBT
 *     byte  SNAPSHOT_DONE(3)  （快照阶段结束，其后为增量）
 *     byte  TAIL_DONE(4)      （尾部增量结束 —— A 已暂停演算，这是最终态）
 *     byte  CHUNK_STAMPED(7)  UTF chunkKey, long LastUpdate, int len, byte[len] 其余字段
 *     byte  CHUNK_TIME(8)     UTF chunkKey, long LastUpdate（仅更新当前事务中已有的基线）
 *     byte  CHUNK_CLOCKS(9)   UTF chunkKey, long LastUpdate, long InhabitedTime, int len, byte[len] 其余字段
 *                             v14 提前暂存模式，len 为 0 时仅更新本事务已有基线的两项时间
 *   接收方 B → 发送方 A：
 *     byte  ACK_SNAPSHOT(5)   （快照已全部入库）
 *     byte  ACK_TAIL(6)       （尾部已全部入库 —— A 可回报 switched）
 * </pre>
 * 除这两个根时间字段可独立更新外，记录为整块状态覆盖（同 key 后到覆盖先到）。相比逐 tick 事件
 * 重放，区块级全量覆盖是<b>幂等</b>的 —— 丢失中间版本无损最终一致，实现与
 * 校验都简单得多；代价是增量粒度粗（整区块），对家用带宽仍在可行范围
 * （单区块 gzip 后通常 5~50 KB）。
 * <p>
 * 单条记录载荷上限 {@value #MAX_RECORD_BYTES}（防恶意/病态数据撑爆内存）。
 */
public final class PresyncProtocol {

    /** 记录类型。 */
    public static final byte TYPE_CHUNK = 1;
    public static final byte TYPE_PLAYER = 2;
    public static final byte TYPE_SNAPSHOT_DONE = 3;
    public static final byte TYPE_TAIL_DONE = 4;
    public static final byte TYPE_ACK_SNAPSHOT = 5;
    public static final byte TYPE_ACK_TAIL = 6;
    public static final byte TYPE_CHUNK_STAMPED = 7;
    public static final byte TYPE_CHUNK_TIME = 8;
    public static final byte TYPE_CHUNK_CLOCKS = 9;

    /** 单条记录载荷上限（gzip 后的区块/玩家 NBT；正常数据远小于此）。 */
    public static final int MAX_RECORD_BYTES = 8 * 1024 * 1024;

    private PresyncProtocol() {
    }

    /** 写一条带键与载荷的记录（CHUNK/PLAYER；调用方串行化写入）。 */
    public static void writeRecord(DataOutputStream out, byte type, String key, byte[] payload)
            throws IOException {
        out.writeByte(type);
        out.writeUTF(key);
        writePayload(out, payload);
    }

    /** 时间增量按流顺序应用，省略负载时绝不允许接收方自行生成基线。 */
    public static void writeStampedChunk(DataOutputStream out, String key, long lastUpdate, byte[] payload)
            throws IOException {
        out.writeByte(payload == null ? TYPE_CHUNK_TIME : TYPE_CHUNK_STAMPED);
        out.writeUTF(key);
        out.writeLong(lastUpdate);
        if (payload != null) writePayload(out, payload);
        else out.flush();
    }

    /** v14 的成对时间修正，只有明确传入 null 才能发送无载荷增量。 */
    public static void writeChunkClocks(DataOutputStream out, String key, long lastUpdate, long inhabitedTime,
                                        byte[] payload) throws IOException {
        if (payload != null && payload.length == 0) throw new IOException("预同步区块载荷为空");
        out.writeByte(TYPE_CHUNK_CLOCKS);
        out.writeUTF(key);
        out.writeLong(lastUpdate);
        out.writeLong(inhabitedTime);
        if (payload != null) writePayload(out, payload);
        else {
            out.writeInt(0);
            out.flush();
        }
    }

    private static void writePayload(DataOutputStream out, byte[] payload) throws IOException {
        if (payload.length > MAX_RECORD_BYTES) throw new IOException("预同步记录超过单条上限");
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    /** 写一条无载荷标记（SNAPSHOT_DONE/TAIL_DONE/ACK_*）。 */
    public static void writeMarker(DataOutputStream out, byte type) throws IOException {
        out.writeByte(type);
        out.flush();
    }

    /** 读载荷（长度前缀 + 上限校验；超限视为协议错误抛异常断开）。 */
    public static byte[] readPayload(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > MAX_RECORD_BYTES) {
            throw new IOException("预同步记录长度非法: " + len);
        }
        byte[] payload = new byte[len];
        in.readFully(payload);
        return payload;
    }
}
