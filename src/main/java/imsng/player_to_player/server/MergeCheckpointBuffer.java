package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ChunkDelta;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.group.ExitPayloadProtocol;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * 一次合并的冻结快照。分片确认只表示暂存，完整性、原主资格与授权代次均在提交时再查。
 * 不持有组表/注册表锁时完成 NBT 解压，避免与正在卸载的区块争锁。
 */
final class MergeCheckpointBuffer {
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private final UUID id;
    private final UUID source;
    private final Set<UUID> members;
    private final ExitPayloadAssembler assembler = new ExitPayloadAssembler();
    private final Map<ChunkKey, BooleanSupplier> grants = new HashMap<>();
    private final Map<ChunkKey, ChunkDelta> chunks = new HashMap<>();
    private final Map<UUID, byte[]> players = new HashMap<>();
    private long bytes;
    private boolean sealed;

    MergeCheckpointBuffer(UUID id, UUID source, Set<UUID> members) {
        this.id = id;
        this.source = source;
        this.members = Set.copyOf(members);
    }

    synchronized boolean offer(JsonObject body, byte[] fragment, ChunkRegistry registry, ChunkDataHandlers data) {
        if (sealed) return false;
        String kind = JsonUtil.getString(body, "kind", "");
        String key = JsonUtil.getString(body, "key", "");
        String digest = JsonUtil.getString(body, "sha256", "");
        int part = JsonUtil.getInt(body, "part", -1);
        int size = JsonUtil.getInt(body, "totalBytes", -1);
        if (size <= 0 || size > ExitPayloadProtocol.MAX_ASSEMBLED_BYTES || key.length() > 1024) return false;
        ChunkKey chunk = null;
        UUID player = null;
        if ("chunk".equals(kind)) {
            chunk = ChunkKey.parse(key);
            if (size > ChunkDelta.MAX_PAYLOAD_BYTES || !key.equals(chunk.asString())) return false;
            BooleanSupplier grant = grants.get(chunk);
            if (grant == null) {
                grant = registry.claimAuthority(chunk, source);
                if (!grant.getAsBoolean()) return false;
                grants.put(chunk, grant);
            }
            if (!grant.getAsBoolean()) return false;
            ChunkDelta old = chunks.get(chunk);
            if (old != null) return old.sha256().equals(digest);
        } else if ("player".equals(kind)) {
            player = UUID.fromString(key);
            if (!members.contains(player) || !player.toString().equals(key)) return false;
            byte[] old = players.get(player);
            if (old != null) return Sha256.hex(old).equals(digest);
        } else return false;
        if (bytes + size > MAX_BYTES) return false;
        var result = assembler.offer(new ExitPayloadAssembler.Key(id, kind, key), part,
                ExitPayloadProtocol.fragmentCount(size), size, digest, fragment);
        if (!result.complete()) return result.accepted();
        if (chunk != null) {
            if (!data.validateExit(source, chunk, result.payload(), false)) return false;
            chunks.put(chunk, new ChunkDelta(chunk, 0, result.payload(), digest));
        } else {
            players.put(player, result.payload());
        }
        bytes += size;
        return true;
    }

    /** A 报 switched 后拒绝再增补快照，锁外不会再有未确认的解压任务。 */
    synchronized ExitCommitPayload seal(int expectedChunks) {
        if (sealed || expectedChunks != chunks.size() || grants.size() != chunks.size()
                || !players.keySet().equals(members)) {
            throw new IllegalStateException("冻结检查点中的玩家或区块清单不完整");
        }
        sealed = true;
        return new ExitCommitPayload(new ExitManifest(id, source, source, members, chunks.keySet()),
                players, List.copyOf(chunks.values()));
    }

    /** 调用方持有区块注册表与组表写锁。空载的已授权区块不应继承暂存阶段的旧 NBT。 */
    void verifyCurrent() {
        if (!sealed || grants.values().stream().anyMatch(grant -> !grant.getAsBoolean())) {
            throw new IllegalStateException("冻结检查点中有区块已被卸载或重新分配");
        }
    }
}
