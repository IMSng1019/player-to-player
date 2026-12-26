package imsng.player_to_player.metadata;

import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import org.slf4j.LoggerFactory;

import java.util.EnumMap;
import java.util.HashMap;

/**
 * 在原版计数完成的 Tick 末尾上报。授权只在当前计算进程、当前元数据任期、当前请求中有效。
 * 使用发起方本机的单调时钟计算有效期；迟到响应不会延长额度或覆盖新一轮。
 */
public final class NaturalSpawnBudget {
    public interface Binding {
        void player_to_player$bindDimension(ServerLevel level);
    }

    private record Round(long term, long sent) { }
    private record Lease(Round round, SpawnLedger.Grant grant) { }
    private static volatile Lease lease;

    private NaturalSpawnBudget() { }

    /** 状态上报复用已有的一秒一次的元数据事件，不新增每列 RPC。 */
    static void report(MinecraftServer server, MetadataSnapshot snapshot, ControlConnection connection,
                       CompoundTag state) throws java.io.IOException {
        var levels = new HashMap<String, SpawnLedger.Sample>();
        for (var level : server.getAllLevels()) {
            var source = level.getChunkSource().getLastSpawnState();
            if (source == null) continue;
            var counts = new EnumMap<MobCategory, Integer>(MobCategory.class);
            source.getMobCategoryCounts().forEach((category, count) -> counts.put(category, count));
            levels.put(level.dimension().location().toString(), new SpawnLedger.Sample(source.getSpawnableChunkCount(), counts));
        }
        var round = new Round(snapshot.term(), System.nanoTime());
        // 交回上一轮的多组额度。单组仅在同一任期、租约有效时沿用原版，避免正常情况下周期性停刷。
        begin(round);
        state.put("NaturalSpawns", SpawnLedger.write(levels));
        var header = MetadataService.header(snapshot);
        header.addProperty("action", "state");
        connection.request(ControlMessage.of(MessageType.METADATA_EVENT, header, MetadataWire.encode(state)))
                .whenComplete((reply, failure) -> {
                    if (failure != null || reply == null || reply.type() != MessageType.METADATA_ACK
                            || !JsonUtil.getBoolean(reply.json(), "accepted", false)
                            || JsonUtil.getLong(reply.json(), "term", -1) != round.term()
                            || !snapshot.lineage().matches(reply.json())
                            || GroupRuntime.conn() != connection || !connection.isOpen()) return;
                    try {
                        install(round, SpawnLedger.Grant.decode(MetadataWire.decode(reply.binary())));
                    } catch (Exception error) {
                        LoggerFactory.getLogger("player_to_player/spawning").debug("自然生成额度未就绪", error);
                    }
                });
    }

    private static Round pending;
    private static synchronized void begin(Round round) {
        pending = round;
        var previous = lease;
        if (previous == null || previous.grant().coordinated() || previous.round().term() != round.term())
            lease = null;
    }

    private static synchronized void install(Round round, SpawnLedger.Grant grant) {
        if (pending == round && System.nanoTime() - round.sent() < SpawnLedger.LEASE_NANOS)
            lease = new Lease(round, grant);
    }

    public static synchronized void clear() {
        pending = null;
        lease = null;
    }

    /** 每个类别和每个实际生成候选都复查。只会额外拒绝，不会放宽原版的玩家局部上限。 */
    public static boolean allows(String dimension, MobCategory category, int currentCount) {
        var authority = lease;
        var snapshot = MetadataClient.snapshot();
        return authority != null && snapshot != null && snapshot.term() == authority.round().term()
                && System.nanoTime() - authority.round().sent() < SpawnLedger.LEASE_NANOS
                && authority.grant().allows(dimension, category, currentCount);
    }
}
