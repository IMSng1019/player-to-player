package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.env.EnvironmentUploadBatch;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.Sha256;
import imsng.player_to_player.util.ThreadPools;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 显式允许的大型存档，按连接逐片收齐后才送给普通文件 CAS。片段确认只代表接收进度。
 * 每连接最多一份；接收中、正在校验和等待文件提交的内存一起计入总额。超时或断连释放空间。
 */
final class SavedDataFragments implements AutoCloseable {
    private static final long RETENTION = TimeUnit.SECONDS.toNanos(90);
    private final long capacity = Math.min(128L << 20, Runtime.getRuntime().maxMemory() / 4);
    private final Map<ControlConnection, Pending> pending = new IdentityHashMap<>();
    private final ScheduledFuture<?> cleanup;
    private long held;
    private boolean closed;

    private record Identity(String path, String base, String digest, String merge, int length) { }
    private static final class Pending {
        final Identity id;
        final byte[] bytes;
        final BooleanSupplier current;
        long touched = System.nanoTime();
        int position;
        Pending(Identity id, BooleanSupplier current) {
            this.id = id;
            this.current = current;
            bytes = new byte[id.length];
        }
    }

    SavedDataFragments() {
        cleanup = ThreadPools.scheduler().scheduleWithFixedDelay(this::expire, 30, 30, TimeUnit.SECONDS);
    }

    /** 完整字节继续占用接收配额，直到落盘工作完成。 */
    final class Complete implements AutoCloseable {
        private final Pending payload;
        private boolean released;

        private Complete(Pending payload) { this.payload = payload; }

        EnvironmentUploadBatch.Change verified() {
            if (!payload.current.getAsBoolean() || !Sha256.hex(payload.bytes).equals(payload.id.digest))
                throw new IllegalArgumentException("存档片段所属任期或完整摘要不符");
            return new EnvironmentUploadBatch.Change(payload.id.path, payload.id.base, payload.bytes);
        }

        @Override public void close() {
            synchronized (SavedDataFragments.this) {
                if (!released) held -= payload.bytes.length;
                released = true;
            }
        }
    }

    synchronized Complete receive(ControlConnection connection, ControlMessage request, int limit,
                                  BooleanSupplier current, JsonObject reply) {
        var json = request.json();
        var id = new Identity(JsonUtil.getString(json, "path", ""), JsonUtil.getString(json, "baseSha256", ""),
                JsonUtil.getString(json, "documentHash", ""), JsonUtil.getString(json, "mergeId", ""),
                JsonUtil.getInt(json, "totalLength", 0));
        int offset = JsonUtil.getInt(json, "offset", -1);
        byte[] fragment = request.binary();
        if (closed || json.has("files") || JsonUtil.getBoolean(json, "delete", false)
                || id.length <= EnvironmentUploadBatch.MAX_BYTES || id.length > limit
                || id.length > EnvironmentUploadBatch.MAX_DOCUMENT || id.path.length() > EnvironmentUploadBatch.MAX_PATH
                || !id.digest.matches("[0-9a-f]{64}") || !(id.base.isEmpty() || id.base.matches("[0-9a-f]{64}"))
                || offset < 0 || offset >= id.length || offset % EnvironmentUploadBatch.PART_BYTES != 0
                || fragment.length != Math.min(EnvironmentUploadBatch.PART_BYTES, id.length - offset))
            throw new IllegalArgumentException("非法存档片段");
        Pending state = pending.get(connection);
        if (state != null && (!state.id.equals(id) || !state.current.getAsBoolean())) {
            pending.remove(connection);
            held -= state.bytes.length;
            state = null;
        }
        if (state == null) {
            if (offset != 0 || held + id.length > capacity) {
                reply.addProperty("status", "failed");
                return null;
            }
            state = new Pending(id, current);
            pending.put(connection, state);
            held += id.length;
        }
        if (offset > state.position) throw new IllegalArgumentException("存档片段缺口");
        if (offset < state.position) {
            if (!Arrays.equals(fragment, 0, fragment.length, state.bytes, offset, offset + fragment.length))
                throw new IllegalArgumentException("重发的存档片段内容不一致");
        } else {
            System.arraycopy(fragment, 0, state.bytes, offset, fragment.length);
            state.position += fragment.length;
        }
        state.touched = System.nanoTime();
        if (state.position == id.length) {
            pending.remove(connection);
            return new Complete(state);
        }
        reply.addProperty("status", "partial");
        reply.addProperty("nextOffset", state.position);
        return null;
    }

    private synchronized void expire() {
        long now = System.nanoTime();
        pending.entrySet().removeIf(entry -> {
            var state = entry.getValue();
            if (entry.getKey().isOpen() && now - state.touched <= RETENTION) return false;
            held -= state.bytes.length;
            return true;
        });
    }

    @Override public synchronized void close() {
        closed = true;
        cleanup.cancel(false);
        for (Pending state : pending.values()) held -= state.bytes.length;
        pending.clear();
    }
}
