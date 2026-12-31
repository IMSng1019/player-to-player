package imsng.player_to_player.group;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PendingLightsTest {
    private final PendingLights lights = new PendingLights();
    private final ChunkPos from = new ChunkPos(-3, -5);
    private final ChunkPos across = new ChunkPos(-4, -6);
    private final ChunkPos unrelated = new ChunkPos(-5, -5);

    private boolean markerSurvives(ChunkPos pos, boolean value) {
        var tag = new CompoundTag();
        tag.putBoolean("isLightOn", value);
        tag.putString("custom", "kept");
        lights.protect(pos, tag);
        assertEquals("kept", tag.getString("custom"));
        return tag.contains("isLightOn");
    }

    @Test void onlyThisColumnAndItsNeighborsAreInvalidatedUntilAPositivePostUpdate() {
        assertTrue(markerSurvives(from, true));
        for (int i = 0; i < 20; i++) lights.changed(from.toLong());
        assertFalse(markerSurvives(from, true));
        assertFalse(markerSurvives(across, false), "部分光照实现只看标志是否存在");
        assertTrue(markerSurvives(unrelated, true));
        var requests = new ArrayList<CompletableFuture<Void>>();
        lights.advance(key -> {
            assertEquals(from.toLong(), key);
            var result = new CompletableFuture<Void>();
            requests.add(result);
            return result;
        });
        assertEquals(1, requests.size());
        requests.get(0).complete(null);
        assertFalse(markerSurvives(from, true), "回执线程不能在序列化途中提前撤销保护");
        lights.advance(key -> fail());
        assertTrue(markerSurvives(across, true));
    }

    @Test void laterChangesDoNotBorrowAnEarlierSuccessAndFailedBarriersNeverClearTheMark() {
        var first = new CompletableFuture<Void>();
        lights.changed(from.toLong());
        lights.advance(key -> first);
        lights.changed(from.toLong());
        lights.advance(key -> fail("每列不应重复提交在途任务"));
        first.complete(null);
        lights.advance(key -> CompletableFuture.failedFuture(new IllegalStateException("未确认")));
        assertFalse(markerSurvives(from, true));
        lights.advance(key -> CompletableFuture.completedFuture(null));
        assertFalse(markerSurvives(from, true));
        lights.advance(key -> fail());
        assertTrue(markerSurvives(from, true));
    }

    @Test void loadSpikesAreBoundedAndUnsubmittedColumnsStillRecompute() {
        for (int i = 0; i <= PendingLights.BUDGET; i++) lights.changed(ChunkPos.asLong(i, 0));
        var calls = new AtomicInteger();
        lights.advance(key -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        assertEquals(PendingLights.BUDGET, calls.get());
        assertFalse(markerSurvives(new ChunkPos(PendingLights.BUDGET, 0), true));
        for (int i = 0; i < 3; ++i) lights.advance(key -> CompletableFuture.completedFuture(null));
        assertTrue(markerSurvives(new ChunkPos(PendingLights.BUDGET, 0), true));
    }
}
