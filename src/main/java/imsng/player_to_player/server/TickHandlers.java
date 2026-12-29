package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.group.ExitPayloadProtocol;
import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.monitor.MonitorSnapshot;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * 逐 Tick 提交的中心入口。任意时刻一条控制会话只接受一个计算进程提交链。
 * 分片暂存沿用退出协议的长度、总并发、字节和过期限制，不创建按帧常驻的后台任务。
 */
final class TickHandlers {
    private final ExitPayloadAssembler incoming = new ExitPayloadAssembler();
    private final ChunkUploadQueue queue = new ChunkUploadQueue(ThreadPools.io());
    private final ConcurrentHashMap<ControlConnection, Stream> streams = new ConcurrentHashMap<>();
    private final Function<UUID, TickCommitter> open;
    private final BiPredicate<ControlConnection, BooleanSupplier> write;
    private final boolean enabled;

    /** 最后一次真正推进的回执。重放相同回执不刷新时间，也不泄露进程号到监控客户端。 */
    record Progress(UUID instance, long sequence, long recorded) {
        MonitorSnapshot.FrameStatus view(RuntimeLoad.ReplicaPoint sample, long now) {
            int age = (int) Math.min(Integer.MAX_VALUE, Math.max(0, now - recorded) / 1_000_000);
            boolean current = sample != null && instance.equals(sample.instance()) && sample.sequence() <= sequence;
            return new MonitorSnapshot.FrameStatus(sequence, age, current ? sample.sequence() : 0,
                    current && sample.worker());
        }
    }

    MonitorSnapshot.FrameStatus progress(UUID owner, RuntimeLoad.ReplicaPoint sample) {
        if (!enabled) return null;
        var connection = HelloHandler.connectionOf(owner);
        var stream = connection == null ? null : streams.get(connection);
        Progress head = stream == null || !stream.commit.current() ? null : stream.head;
        return head == null ? new MonitorSnapshot.FrameStatus(0, -1, 0, false)
                : head.view(sample, System.nanoTime());
    }

    private static final class Stream {
        final long generation;
        final String token = UUID.randomUUID().toString();
        final TickCommitter commit;
        volatile Progress head;
        TickCommitter.Ticket ticket;
        // 同一连接在 IO 队列中串行重组，但断连和计算进程换代由网络线程发起。
        volatile ExitPayloadAssembler.Key frame;
        volatile boolean retired;
        int nextPart;
        Stream(long generation, TickCommitter commit) { this.generation = generation; this.commit = commit; }
    }

    TickHandlers(HandlerRegistry registry, boolean enabled, Function<UUID, TickCommitter> open,
                 BiPredicate<ControlConnection, BooleanSupplier> write) {
        this.open = open;
        this.write = write;
        this.enabled = enabled;
        registry.on(MessageType.TICK_COMMIT, this::receive);
    }

    static TickHandlers register(HandlerRegistry routes, GlobalConfig config, ChunkRegistry registry,
                                 GroupTable groups, PlayerTable players, DurableChunkJournal journal,
                                 MergeCheckpointStore store, ChunkDataHandlers chunks, ExitTransactionHandlers exits) {
        return new TickHandlers(routes, config.durableTickCommits,
                owner -> new TickCommitter(owner, registry, groups, players, journal, store, chunks),
                exits::writeRealtimeIfAllowed);
    }

    void disconnected(ControlConnection connection) { retire(streams.remove(connection)); }

    /** 已失效的流不可能再收齐分片。不要一直占用全服重组配额等待超时。 */
    private void retire(Stream stream) {
        if (stream == null) return;
        stream.retired = true;
        var frame = stream.frame;
        if (frame != null) incoming.discard(frame);
    }

    private void receive(ControlConnection connection, ControlMessage request) {
        UUID owner = connection.peerId();
        var header = request.json();
        long generation = JsonUtil.getLong(header, "workerGeneration", 0);
        long seq = JsonUtil.getLong(header, "sequence", 0);
        int index = JsonUtil.getInt(header, "part", -1);
        int total = JsonUtil.getInt(header, "totalBytes", -1);
        String sha = JsonUtil.getString(header, "sha256", "");
        if (!enabled || owner == null || generation <= 0 || seq <= 0 || index < 0 || total < 1
                || total > TickFrame.MAX_WIRE || sha.length() != 64 || request.binary().length > ExitPayloadProtocol.FRAGMENT_BYTES
                || HelloHandler.connectionOf(owner) != connection) {
            connection.send(error(request, "ineligible"));
            return;
        }
        UUID id;
        try { id = UUID.fromString(JsonUtil.getString(header, "transaction", "")); }
        catch (IllegalArgumentException invalid) { connection.send(error(request, "invalid_tick")); return; }
        Stream stream = streams.compute(connection, (key, current) -> {
            if (current != null && generation <= current.generation) return current;
            if (index != 0 || seq != 1) return current;
            var replacement = new Stream(generation, open.apply(owner));
            retire(current);
            return replacement;
        });
        if (stream == null || generation != stream.generation || !stream.commit.current()) {
            connection.send(error(request, "stale_worker"));
            return;
        }
        TickCommitter.Ticket admission = index == 0 ? stream.commit.ticket() : null;
        if (!queue.submit(connection, () -> {
            JsonObject reply = new JsonObject();
            reply.addProperty("sequence", seq);
            reply.addProperty("transaction", id.toString());
            reply.addProperty("part", index);
            reply.addProperty("sha256", sha);
            try {
                boolean accepted = write.test(connection, () -> {
                    if (streams.get(connection) != stream || stream.retired || !stream.commit.current()) return false;
                    var assembly = new ExitPayloadAssembler.Key(id, "tick", stream.token);
                    if (index == 0) {
                        // 同一帧超时重发也不能刷新旧授权。另一帧开始时才捕获新票。
                        if (!assembly.equals(stream.frame)) {
                            if (stream.frame != null) incoming.discard(stream.frame);
                            stream.ticket = admission;
                            stream.frame = assembly;
                        }
                        stream.nextPart = 0;
                    }
                    if (!assembly.equals(stream.frame) || stream.nextPart != index || stream.ticket == null) return false;
                    int count = ExitPayloadProtocol.fragmentCount(total);
                    var result = incoming.offer(assembly, index, count, total, sha, request.binary());
                    // 若断连正好发生在前面的检查与 offer 之间，首次清理可能早于这次登记。
                    // 按旧流独有的 token 再撤销一次，绝不会误删新计算进程重发的同号事务。
                    if (stream.retired) {
                        incoming.discard(assembly);
                        return false;
                    }
                    if (!result.accepted() || result.complete() != (index + 1 == count)) return false;
                    stream.nextPart++;
                    reply.addProperty("committed", result.complete());
                    if (!result.complete()) return true;
                    try {
                        var frame = TickFrame.decode(result.payload());
                        if (!id.equals(frame.transaction()) || seq != frame.sequence()) return false;
                        var ack = stream.commit.commit(stream.ticket, frame, sha);
                        if (stream.head == null || stream.head.sequence() < ack.sequence())
                            stream.head = new Progress(frame.instance(), ack.sequence(), System.nanoTime());
                        reply.addProperty("epoch", ack.durableEpoch());
                        return true;
                    } catch (IOException invalid) {
                        throw new IllegalArgumentException("无法验证时间帧", invalid);
                    }
                });
                reply.addProperty("accepted", accepted);
                if (!accepted) reply.addProperty("code", "tick_no_longer_valid");
            } catch (imsng.player_to_player.group.TickTransport.RosterChanged changed) {
                reply.addProperty("accepted", false);
                reply.addProperty("code", "roster_changed");
            } catch (TickCommitter.BaselineRequired expired) {
                reply.addProperty("accepted", false);
                reply.addProperty("rebase", true);
            } catch (RuntimeException failure) {
                reply.addProperty("accepted", false);
                reply.addProperty("code", "tick_rejected");
                LoggerFactory.getLogger("player_to_player/tick").warn(
                        "[P2P-DIAG] event=tick_rejected group={} seq={} cause={}", owner, seq, failure.toString());
            }
            connection.send(request.reply(MessageType.TICK_COMMIT, reply, null));
        })) connection.send(error(request, "tick_busy"));
    }

    private static ControlMessage error(ControlMessage request, String code) {
        JsonObject json = new JsonObject();
        json.addProperty("code", code);
        return request.reply(MessageType.ERROR, json, null);
    }
}
