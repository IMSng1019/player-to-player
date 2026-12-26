package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** 严格提交使用单飞分片。中间回执只释放当前发送窗口，不能推进确认序号或给玩家放行。 */
public final class TickTransport {
    private TickTransport() { }

    public record Receipt(String digest, long epoch, boolean forceBaseline) { }

    /** 组员已变更且本次尚未写盘，允许暂停演算并重新取样。 */
    public static final class RosterChanged extends IllegalStateException {
        public RosterChanged() { super("时间帧成员已变化"); }
    }

    /** 只对中心明确拒绝且确认未写入的基线错误，允许保留同一个 Tick 改发完整内容。 */
    public static final class Rebase extends IllegalStateException {
        public Rebase() { super("中心已撤销时间帧的差量基线"); }
    }

    public static CompletableFuture<Receipt> send(TickFrame.Prepared frame,
                                                   Function<ControlMessage, CompletableFuture<ControlMessage>> request) {
        return send(frame, request, 0);
    }

    static ControlMessage part(TickFrame.Prepared frame, int index) {
        var header = new JsonObject();
        header.addProperty("transaction", frame.frame().transaction().toString());
        header.addProperty("sequence", frame.frame().sequence());
        header.addProperty("sha256", frame.digest());
        header.addProperty("totalBytes", frame.byteCount());
        header.addProperty("part", index);
        return ControlMessage.of(MessageType.TICK_COMMIT, header, frame.fragment(index));
    }

    private static CompletableFuture<Receipt> send(TickFrame.Prepared frame,
            Function<ControlMessage, CompletableFuture<ControlMessage>> request, int index) {
        try {
            return request.apply(part(frame, index)).thenCompose(reply -> {
                var json = reply.json();
                if (reply.type() != MessageType.TICK_COMMIT
                        || !frame.frame().transaction().toString().equals(JsonUtil.getString(json, "transaction", ""))
                        || !frame.digest().equals(JsonUtil.getString(json, "sha256", ""))
                        || frame.frame().sequence() != JsonUtil.getLong(json, "sequence", -1)
                        || index != JsonUtil.getInt(json, "part", -1))
                    throw new IllegalStateException("时间帧回执与本次请求不匹配");
                if (!JsonUtil.getBoolean(json, "accepted", false)) {
                    if (JsonUtil.getBoolean(json, "rebase", false)) throw new Rebase();
                    if ("roster_changed".equals(JsonUtil.getString(json, "code", ""))) throw new RosterChanged();
                    throw new IllegalStateException("时间帧未被中心接受: " + JsonUtil.getString(json, "code", "rejected"));
                }
                boolean end = index + 1 == ExitPayloadProtocol.fragmentCount(frame.byteCount());
                if (JsonUtil.getBoolean(json, "committed", false) != end)
                    throw new IllegalStateException("时间帧尚未完整提交");
                if (!end) return send(frame, request, index + 1);
                long epoch = JsonUtil.getLong(json, "epoch", 0);
                if (epoch <= 0) throw new IllegalStateException("时间帧没有耐久序号");
                return CompletableFuture.completedFuture(new Receipt(frame.digest(), epoch,
                        JsonUtil.getBoolean(json, "forceBaseline", false)));
            });
        } catch (RuntimeException error) { return CompletableFuture.failedFuture(error); }
    }
}
