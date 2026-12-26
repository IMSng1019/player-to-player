package imsng.player_to_player.server;

import imsng.player_to_player.group.PlayerStateNbt;
import imsng.player_to_player.group.TickFrame;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.Tag;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * 一个主端控制会话、一个组任期对应一个提交游标。实际的连接身份和退出保护由入口持有。
 * 所有输入先解码校验，临界区只复核本次执照并提交同一条复合日志。回执丢失时同一帧可重发。
 */
final class TickCommitter {
    record Ticket(BooleanSupplier primary, Predicate<ChunkKey> ownership, Map<UUID, PlayerUploadOrder> members) { }
    record Ack(UUID transaction, long sequence, long durableEpoch, String digest) { }
    private record Prior(BooleanSupplier grant) { }
    private record Position(String dimension, double x, double y, double z, String digest) { }
    private record Pending(String digest, Map<UUID, Position> positions,
                           Map<ChunkKey, Prior> proofs, Ticket original) { }

    private final UUID owner;
    private final ChunkRegistry registry;
    private final GroupTable groups;
    private final PlayerTable players;
    private final DurableChunkJournal journal;
    private final MergeCheckpointStore store;
    private final ChunkDataHandlers chunks;
    private final BooleanSupplier authority;
    private UUID instance;
    private long lastTick = -1;
    private Ack last;
    private Pending pending;
    private Map<ChunkKey, Prior> previous = Map.of();

    TickCommitter(UUID owner, ChunkRegistry registry, GroupTable groups, PlayerTable players,
                  DurableChunkJournal journal, MergeCheckpointStore store, ChunkDataHandlers chunks) {
        this.owner = owner;
        this.registry = registry;
        this.groups = groups;
        this.players = players;
        this.journal = journal;
        this.store = store;
        this.chunks = chunks;
        authority = groups.primaryAuthority(owner);
    }

    boolean current() { return authority.getAsBoolean(); }

    /** 收到第一片即捕获成员实例与可见的授予代次，不等解压或排队完成才获取。 */
    Ticket ticket() {
        var visible = registry.uploadAuthority(owner);
        return groups.withMutationLock(() -> {
            var members = new HashMap<UUID, PlayerUploadOrder>();
            for (var id : groups.membersOf(owner)) members.put(id, groups.playerUploads(owner, id));
            return new Ticket(authority, visible, Map.copyOf(members));
        });
    }

    private void requireCurrent(Ticket ticket, TickFrame frame) {
        if (!owner.equals(frame.owner()) || !authority.getAsBoolean() || ticket.primary() != authority
                || registry.isExitFrozen(owner)) throw new IllegalStateException("时间帧原组已退休");
        for (UUID id : frame.players().keySet()) {
            var member = ticket.members().get(id);
            if (member == null || member != groups.playerUploads(owner, id)) {
                // 已经进入存储层后，日志可能已落盘而 .dat 还在等待恢复。此时不能指示旧进程
                // 换一个成员集合重发，必须先恢复原事务，再由仍具备写权的实例继续。
                if (pending != null) throw new IllegalStateException("时间帧发布尚未结束，原组成员发生变化");
                throw new imsng.player_to_player.group.TickTransport.RosterChanged();
            }
        }
        for (var column : frame.columns()) {
            if (!ticket.ownership().test(column.key())) throw new IllegalStateException("时间帧没有有效区块授权");
        }
    }

    private Pending prepare(Ticket ticket, TickFrame frame, String digest) throws IOException {
        Map<UUID, byte[]> playerBytes = frame.players();
        var positions = new HashMap<UUID, Position>();
        var required = new java.util.HashSet<ChunkKey>();
        for (var entry : playerBytes.entrySet()) {
            var player = PlayerStateNbt.decodeValidated(entry.getValue());
            PlayerStateNbt.requiredAnchor(player, entry.getKey()).ifPresent(required::add);
            var pos = player.getList("Pos", Tag.TAG_DOUBLE);
            positions.put(entry.getKey(), new Position(player.getString("Dimension"),
                    pos.getDouble(0), pos.getDouble(1), pos.getDouble(2), Sha256.hex(entry.getValue())));
        }
        var proofs = new HashMap<ChunkKey, Prior>();
        long total = 0;
        for (var column : frame.columns()) {
            ChunkKey key = column.key();
            BooleanSupplier grant = registry.claimAuthority(key, owner);
            if (!grant.getAsBoolean()) throw new IllegalStateException("时间帧列未获授权");
            if (column.clockOnly()) {
                var seen = previous.get(key);
                var latest = journal.latest(key).orElse(null);
                if (seen == null || !seen.grant().getAsBoolean() || latest == null
                        || !latest.ownerId().equals(owner) || last == null || latest.durableEpoch() != last.durableEpoch())
                    throw new BaselineRequired();
                total += latest.payloadLengthEstimate();
            } else {
                byte[] bytes = column.restore(null);
                if (!chunks.validateExit(owner, key, bytes, false))
                    throw new IllegalArgumentException("时间帧内容校验失败");
                total += bytes.length;
            }
            if (total > TickFrame.MAX_WIRE) throw new IllegalArgumentException("时间帧内容超过总预算");
            required.remove(key);
            proofs.put(key, new Prior(grant));
        }
        if (!required.isEmpty()) throw new IllegalArgumentException("时间帧不含玩家的实际落点");
        return new Pending(digest, positions, proofs, ticket);
    }

    /** 只对明确没有发布的基线失配请求全量重采。不能把网络超时解释为一次未提交。 */
    static final class BaselineRequired extends IllegalStateException {
        BaselineRequired() { super("前一份区块基线已经失效"); }
    }

    synchronized Ack commit(Ticket ticket, byte[] wire) throws IOException {
        return commit(ticket, TickFrame.decode(wire), Sha256.hex(wire));
    }

    synchronized Ack commit(Ticket ticket, TickFrame frame, String digest) throws IOException {
        // 已提交的重试只返回原回执，不因副端恰好离线而误导源端重做已提交帧。
        if (last != null && last.digest().equals(digest) && ticket.primary() == authority
                && authority.getAsBoolean() && !registry.isExitFrozen(owner)) return last;
        requireCurrent(ticket, frame);
        if (frame.sequence() != (last == null ? 1 : last.sequence() + 1)
                || frame.tick() <= lastTick || (instance != null && !instance.equals(frame.instance()))
                || (!frame.baseline() && (last == null || !last.digest().equals(frame.previous()))))
            throw new IllegalStateException("时间帧缺失、乱序或实例已变化");
        if (pending != null && !pending.digest().equals(digest))
            throw new IllegalStateException("已有未完成的时间帧，禁止越过");
        Pending prepared = pending != null ? pending : prepare(ticket, frame, digest);
        // 与实时上行、卸载、组交接保持相同的锁序。遇到磁盘异常保留精确的原始提交，
        // 避免重试时从刚写入的日志重新计算不同内容。
        return chunks.withWriteBarrier(() -> groups.withMutationLock(() -> {
            requireCurrent(prepared.original(), frame);
            for (Prior proof : prepared.proofs().values()) {
                if (!proof.grant().getAsBoolean()) throw new IllegalStateException("时间帧授权已被替换");
            }
            if (journal.completedCheckpoint(frame.transaction()))
                throw new IllegalStateException("该事务号已用于其他提交");
            if (pending == null && !frame.baseline()) {
                for (var column : frame.columns()) {
                    if (!column.clockOnly()) continue;
                    var durable = journal.latest(column.key()).orElseThrow(BaselineRequired::new);
                    if (last == null || durable.durableEpoch() != last.durableEpoch()) throw new BaselineRequired();
                }
            }
            pending = prepared;
            long epoch;
            try {
                epoch = store.applyTick(frame, digest);
            } catch (IllegalArgumentException invalid) {
                pending = null;
                throw invalid;
            }
            prepared.positions().forEach((id, position) -> {
                prepared.original().members().get(id).confirmFrame(position.digest());
                players.updatePosition(id, owner, position.dimension(), position.x(), position.y(), position.z());
            });
            previous = prepared.proofs();
            instance = frame.instance();
            lastTick = frame.tick();
            last = new Ack(frame.transaction(), frame.sequence(), epoch, digest);
            pending = null;
            return last;
        }));
    }
}
