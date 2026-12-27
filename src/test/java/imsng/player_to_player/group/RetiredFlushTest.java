package imsng.player_to_player.group;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class RetiredFlushTest {
    @Test void onlyTheRetiredDimensionCanPackItsFinalSingleValueSections() {
        var map = new Object();
        var other = new Object();
        var ids = new net.minecraft.core.IdMapper<String>();
        ids.add("uniform");
        var strategy = net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES;
        var section = new net.minecraft.world.level.chunk.PalettedContainer<>(ids, ids.byId(0), strategy);
        java.util.function.Supplier<Boolean> optimized = () -> UniformSectionPacking.tryPack(section, strategy) != null;
        assertFalse(RetiredFlush.serialize(map, optimized));
        RetiredFlush.dimension(map, () -> {
            assertTrue(RetiredFlush.serialize(map, optimized));
            assertFalse(RetiredFlush.serialize(other, optimized));
            assertFalse(CompletableFuture.supplyAsync(() -> RetiredFlush.serialize(map, optimized)).join());
            RetiredFlush.dimension(other, () -> assertFalse(RetiredFlush.serialize(map, optimized)));
            assertThrows(IllegalStateException.class, () -> RetiredFlush.serialize(map, () -> {
                throw new IllegalStateException("原版写入异常");
            }));
            assertFalse(optimized.get());
            assertTrue(RetiredFlush.serialize(map, optimized));
        });
        assertFalse(RetiredFlush.serialize(map, optimized));
    }

    @Test void theRetiredUnloadPassCountsMatchingWritesButNeverDefersAFlush() {
        var map = new Object();
        var other = new Object();
        var steps = new ArrayList<String>();
        int written = RetiredFlush.drain(map, () -> {
            steps.add(RetiredFlush.serialize(map, () -> "同一维度"));
            steps.add(RetiredFlush.serialize(other, () -> "另一个维度"));
            RetiredFlush.terrain(map, () -> {
                boolean deferred = RetiredFlush.defer(map, new CompletableFuture<>(), () -> fail("卸载阶段不能延迟"));
                assertFalse(deferred);
                steps.add("原地刷新");
            });
            assertEquals(1, RetiredFlush.drain(other, () -> RetiredFlush.serialize(other, () -> 7)));
            steps.add(RetiredFlush.serialize(map, () -> "恢复外层"));
        });
        assertEquals(List.of("同一维度", "另一个维度", "原地刷新", "恢复外层"), steps);
        assertEquals(2, written);
        assertEquals(0, RetiredFlush.drain(map, () -> { }));
    }

    @Test void onlyAMatchingFinalTerrainWriteCanWaitAlongsideEntitiesAndMustBeJoined() {
        var map = new Object();
        var steps = new ArrayList<String>();
        var work = new CompletableFuture<Void>();
        assertFalse(RetiredFlush.defer(map, work, () -> fail("普通存档不得延迟")));
        RetiredFlush.dimension(map, () -> {
            assertFalse(RetiredFlush.defer(map, work, () -> fail("非指定地形刷新")));
            RetiredFlush.terrain(map, () -> {
                steps.add("terrain");
                assertFalse(RetiredFlush.defer(new Object(), work, () -> fail("其他维度")));
                assertFalse(RetiredFlush.defer(map, CompletableFuture.completedFuture(null), () -> fail()));
                assertTrue(RetiredFlush.defer(map, work, () -> { work.join(); steps.add("verified"); }));
                assertFalse(RetiredFlush.defer(map, work, () -> fail("不得吞下第二次刷新")));
            });
            steps.add("entities");
            work.complete(null);
        });
        assertEquals(List.of("terrain", "entities", "verified"), steps);
        assertFalse(RetiredFlush.defer(map, new CompletableFuture<>(), () -> fail()));
    }

    @Test void aFailureStillDrainsBothWritersWithoutSwallowingEitherError() {
        var map = new Object();
        var work = new CompletableFuture<Void>();
        var joined = new AtomicBoolean();
        var failed = assertThrows(IllegalStateException.class, () -> RetiredFlush.dimension(map, () -> {
            RetiredFlush.terrain(map, () -> assertTrue(RetiredFlush.defer(map, work, () -> {
                joined.set(true);
                throw new IllegalArgumentException("terrain");
            })));
            throw new IllegalStateException("entities");
        }));
        assertTrue(joined.get());
        assertEquals("entities", failed.getMessage());
        assertEquals(1, failed.getSuppressed().length);
        assertEquals("terrain", failed.getSuppressed()[0].getMessage());
        assertFalse(RetiredFlush.defer(map, work, () -> fail()));
    }

    @Test void slotDoesNotLeakToNestedSavesOtherWorldThreadsOrAnotherDimension() {
        var map = new Object();
        var work = new CompletableFuture<Void>();
        RetiredFlush.dimension(map, () -> RetiredFlush.terrain(map, () -> {
            assertFalse(CompletableFuture.supplyAsync(() -> RetiredFlush.defer(map, work, () -> fail())).join());
            RetiredFlush.dimension(new Object(), () -> assertFalse(RetiredFlush.defer(map, work, () -> fail())));
            assertTrue(RetiredFlush.defer(map, work, () -> { }));
        }));
    }
}
