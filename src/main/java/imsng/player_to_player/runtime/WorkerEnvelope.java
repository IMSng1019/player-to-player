package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;

/** 保留业务帧与二进制附件；远端 _rid 留在嵌套对象中，绝不与本机 IPC 序号混用。 */
public final class WorkerEnvelope {
    private WorkerEnvelope() { }

    /**
     * 同一渲染客户端经历多次主副切换时，中心控制连接保持，子 JVM 内的静态计数却会清零。
     * 父进程按激活顺序划分互不重叠的正 long 号段，低 40 位保留原序号，超限直接拒绝。
     * 预热不占号，重发同一子帧仍得到同一序号。中心另按本次成员归属检查，序号不授予写权。
     */
    static final class UploadSequences {
        private static final long RANGE = 1L << 40;
        private static final java.util.concurrent.atomic.AtomicLong NEXT = new java.util.concurrent.atomic.AtomicLong();
        private final long base = Math.multiplyExact(NEXT.getAndIncrement(), RANGE);

        ControlMessage forCenter(ControlMessage envelope) {
            ControlMessage nested = unwrap(envelope);
            if (nested.type() == MessageType.TICK_COMMIT) {
                // 与同一控制会话下的多次晋升顺序绑定，不能由计算服自行替换父端代次。
                nested.json().addProperty("workerGeneration", base / RANGE + 1);
            }
            if (nested.type() == MessageType.PLAYER_DATA_UPLOAD) {
                long local = imsng.player_to_player.util.JsonUtil.getLong(nested.json(), "uploadSequence", 0);
                if (local <= 0 || local >= RANGE) throw new IllegalArgumentException("子进程玩家上行序号越界");
                nested.json().addProperty("uploadSequence", base + local);
            }
            return nested;
        }
    }

    public static ControlMessage wrap(String op, ControlMessage message) {
        JsonObject json = new JsonObject();
        json.addProperty("op", op);
        json.addProperty("messageType", message.type().id());
        json.add("message", message.json().deepCopy());
        return ControlMessage.of(MessageType.WORKER_CONTROL, json, message.binary());
    }
    public static ControlMessage unwrap(ControlMessage message) {
        MessageType type = MessageType.fromId(message.json().get("messageType").getAsInt());
        if (type == null || type == MessageType.WORKER_CONTROL || type == MessageType.WORKER_EVENT)
            throw new IllegalArgumentException("非法的子进程业务帧类型");
        return ControlMessage.of(type, message.json().getAsJsonObject("message").deepCopy(), message.binary());
    }
}
