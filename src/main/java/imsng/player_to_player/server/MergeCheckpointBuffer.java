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
    private static final int MAX_DRAFT_BYTES = 32 * 1024 * 1024;
    // 预存仅是有界候选，未经过冻结后的完整验证时禁止写入授权表、正式列表或 WAL。
    private record Draft(String digest, byte[] content, BooleanSupplier grant) { }
    private final Map<ChunkKey, Draft> drafts = new HashMap<>();
    private int draftBytes;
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

    boolean offer(JsonObject body, byte[] fragment, ChunkRegistry registry, ChunkDataHandlers data) {
        String kind = JsonUtil.getString(body, "kind", "");
        if ("reference".equals(kind)) return reference(body, fragment);
        return assemble(body, fragment, registry, data);
    }

    private synchronized boolean assemble(JsonObject body, byte[] fragment, ChunkRegistry registry, ChunkDataHandlers data) {
        if (sealed) return false;
        String kind = JsonUtil.getString(body, "kind", "");
        String key = JsonUtil.getString(body, "key", "");
        String digest = JsonUtil.getString(body, "sha256", "");
        int part = JsonUtil.getInt(body, "part", -1);
        int size = JsonUtil.getInt(body, "totalBytes", -1);
        if (size <= 0 || size > ExitPayloadProtocol.MAX_ASSEMBLED_BYTES || key.length() > 1024) return false;
        ChunkKey chunk = null;
        UUID player = null;
        if ("draft".equals(kind)) {
            if (part != 0 || fragment.length != size || size > ExitPayloadProtocol.FRAGMENT_BYTES
                    || drafts.size() >= 8192 || draftBytes + size > MAX_DRAFT_BYTES
                    || bytes + draftBytes + size > MAX_BYTES || !Sha256.hex(fragment).equals(digest)) return false;
            chunk = ChunkKey.parse(key);
            if (!chunk.asString().equals(key) || grants.containsKey(chunk) || drafts.containsKey(chunk)) return false;
            var grant = registry.claimAuthority(chunk, source);
            if (!grant.getAsBoolean()) return false;
            drafts.put(chunk, new Draft(digest, fragment.clone(), grant));
            draftBytes += size;
            return true;
        } else if ("chunk".equals(kind)) {
            chunk = ChunkKey.parse(key);
            if (size > ChunkDelta.MAX_PAYLOAD_BYTES || !key.equals(chunk.asString())) return false;
            removeDraft(chunk);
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
        if (!canInclude(size)) return false;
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

    private Draft removeDraft(ChunkKey key) {
        Draft draft = drafts.remove(key);
        if (draft != null) draftBytes -= draft.content().length;
        return draft;
    }

    /** 冻结数据优先。接近总配额时清空未用预存，发送端会逐条退回原分片路径。 */
    private boolean canInclude(int size) {
        if (bytes + size > MAX_BYTES) return false;
        if (bytes + size + draftBytes > MAX_BYTES) {
            drafts.clear();
            draftBytes = 0;
        }
        return true;
    }

    /** 精确读取长整型。小数、越界值和非数值不得先截断再用于身份校验。 */
    private static Long readClock(JsonObject body, String field) {
        var value = body.get(field);
        if (value == null) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("预同步时间必须是整数");
        return Long.valueOf(value.getAsString());
    }

    private boolean reference(JsonObject body, byte[] fragment) {
        String name = JsonUtil.getString(body, "key", "");
        int size = JsonUtil.getInt(body, "totalBytes", -1);
        String digest = JsonUtil.getString(body, "sha256", "");
        if (fragment.length != 0 || name.length() > 1024 || size <= 0 || size > ChunkDelta.MAX_PAYLOAD_BYTES)
            return false;
        ChunkKey key = ChunkKey.parse(name);
        if (!key.asString().equals(name)) return false;
        Draft draft;
        synchronized (this) {
            if (sealed || grants.containsKey(key)) return false;
            draft = removeDraft(key);
        }
        if (draft == null || !draft.grant().getAsBoolean()
                || !draft.digest().equals(JsonUtil.getString(body, "basis", ""))) return false;
        // 重建时不占用整个检查点的锁。压缩结果必须与源端最终字节完全一致，任何
        // NBT 顺序差异、时间差异或内容差异均退回全量帧，不允许仅按区块坐标复用。
        byte[] full;
        try {
            Long stamp = readClock(body, "lastUpdate");
            Long inhabited = readClock(body, "inhabitedTime");
            full = ChunkDataHandlers.restoreCheckpointClock(key, draft.content(), stamp, inhabited);
        } catch (java.io.IOException | IllegalArgumentException invalid) {
            return false;
        }
        if (full == null || full.length != size || !Sha256.hex(full).equals(digest)) return false;
        var delta = new ChunkDelta(key, 0, full, digest);
        synchronized (this) {
            if (sealed || grants.containsKey(key) || !draft.grant().getAsBoolean() || !canInclude(size))
                return false;
            grants.put(key, draft.grant());
            chunks.put(key, delta);
            bytes += size;
            return true;
        }
    }

    /** A 报 switched 后拒绝再增补快照，锁外不会再有未确认的解压任务。 */
    synchronized ExitCommitPayload seal(int expectedChunks) {
        if (sealed || expectedChunks != chunks.size() || grants.size() != chunks.size()
                || !players.keySet().equals(members)) {
            throw new IllegalStateException("冻结检查点中的玩家或区块清单不完整");
        }
        sealed = true;
        drafts.clear();
        draftBytes = 0;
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
