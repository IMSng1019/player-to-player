package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.CheckpointNbt;
import imsng.player_to_player.group.ChunkUploadService;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Assertions;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 仅测试使用的中心端。使用真实检查点组装器；模拟中心控制连接的顺序带宽和回执延迟。 */
public final class MergeReplayCenter implements AutoCloseable {
    private final ChunkRegistry registry = new ChunkRegistry(null, null);
    private final ChunkDataHandlers data = ChunkDataHandlers.register((type, handler) -> {}, null, registry);
    private final MergeCheckpointBuffer buffer;
    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(6);
    private final AtomicInteger reused = new AtomicInteger();
    private final int nanosPerByte;
    private long next;
    private long beforeBytes;
    private long tailBytes;

    public MergeReplayCenter(UUID owner, UUID transaction, Set<ChunkKey> keys, int nanosPerByte) {
        SharedConstants.tryDetectVersion();
        keys.forEach(key -> Assertions.assertTrue(registry.tryClaim(key, owner).granted()));
        buffer = new MergeCheckpointBuffer(transaction, owner, Set.of(owner));
        this.nanosPerByte = nanosPerByte;
    }

    public synchronized CompletableFuture<ControlMessage> request(ControlMessage frame) {
        var future = new CompletableFuture<ControlMessage>();
        String kind = frame.json().get("kind").getAsString();
        if ("draft".equals(kind)) beforeBytes += frame.binary().length;
        else tailBytes += frame.binary().length;
        long now = System.nanoTime();
        int size = frame.binary().length + frame.json().toString().getBytes(StandardCharsets.UTF_8).length + 12;
        next = Math.max(next, now) + (long) size * nanosPerByte;
        executor.schedule(() -> {
            try {
                boolean ok = buffer.offer(frame.json(), frame.binary(), registry, data);
                if ("reference".equals(kind) && ok) reused.incrementAndGet();
                JsonObject reply = new JsonObject();
                reply.addProperty("accepted", ok);
                future.complete(ControlMessage.of(MessageType.MERGE_CHECKPOINT, reply));
            } catch (Throwable failure) {
                future.completeExceptionally(failure);
            }
        }, 30_000_000L + next - now, TimeUnit.NANOSECONDS);
        return future;
    }

    public int reusedCount() { return reused.get(); }

    public void verify(Map<ChunkKey, CompoundTag> expected, boolean early, long totalMillis, long tailMillis,
                       String scenario) {
        var result = buffer.seal(expected.size());
        buffer.verifyCurrent();
        for (var delta : result.chunkDeltas()) {
            var target = expected.get(delta.key());
            Assertions.assertArrayEquals(ChunkUploadService.compress(early ? CheckpointNbt.ordered(target) : target),
                    delta.payload());
        }
        System.out.printf("checkpoint_replay early=%s nanos_per_byte=%d chunks=%d reused=%d before_bytes=%d "
                + "tail_bytes=%d total_ms=%d tail_ms=%d scenario=%s%n",
                early, nanosPerByte, expected.size(), reused.get(), beforeBytes, tailBytes, totalMillis, tailMillis, scenario);
        if (early) Assertions.assertTrue(reused.get() > 0);
    }

    @Override public void close() { executor.shutdownNow(); }
}
