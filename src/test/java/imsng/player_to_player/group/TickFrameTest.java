package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class TickFrameTest {
    private final ChunkKey k = new ChunkKey("minecraft:overworld", -13, 21);
    private final ChunkKey remote = new ChunkKey("minecraft:the_nether", -13, 21);
    private final UUID me = UUID.randomUUID();
    private final Map<UUID, byte[]> players = Map.of(me, new byte[]{9, 4, 2});
    private final TickFrame.Encoder encoder = new TickFrame.Encoder(me);

    private CompoundTag column(long stamp, int diamonds) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", k.x());
        tag.putInt("zPos", k.z());
        tag.putString("Status", "minecraft:full");
        tag.putLong("LastUpdate", stamp);
        tag.putLong("InhabitedTime", stamp + 12);
        tag.putInt("diamonds", diamonds);
        tag.put(ChunkState.KEY, new CompoundTag());
        tag.getCompound(ChunkState.KEY).putInt("version", 1);
        return tag;
    }

    private Map<ChunkKey, CheckpointNbt.Measured> manyColumns(long stamp, int changed) {
        var active = new java.util.LinkedHashMap<ChunkKey, CheckpointNbt.Measured>();
        for (int x = 319; x >= 0; x--) {
            var key = new ChunkKey((x & 1) == 0 ? k.dimension() : remote.dimension(), x, k.z());
            var tag = column(stamp, x == changed ? 37 : 7);
            tag.putInt("xPos", x);
            active.put(key, new CheckpointNbt.Measured(tag));
        }
        return active;
    }

    @Test void concurrentDigestsKeepWireOrderingAndOnlyUseTheLastConfirmedBase() throws Exception {
        var active = manyColumns(20, -1);
        var expected = encoder.prepareMeasured(1, players, active, true);
        var pending = new java.util.ArrayDeque<Runnable>();
        var work = encoder.prepareConcurrent(1, players, active, false, pending::add, 32);
        assertEquals(4, pending.size(), "大型帧不能按列创建数百个任务");
        while (!pending.isEmpty()) {
            assertFalse(work.isDone());
            pending.removeLast().run();
        }
        var frame = work.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(0, encoder.sequence());
        for (int i = 0; i < 320; i++) {
            var right = frame.frame().columns().get(i);
            var left = expected.frame().columns().get(i);
            assertEquals(left.key(), right.key());
            assertArrayEquals(left.full(), right.full());
        }
        encoder.confirm(frame, frame.digest());
        var next = manyColumns(21, 23);
        var delta = encoder.prepareConcurrent(2, players, next, false, pending::add, 3);
        assertEquals(2, pending.size(), "给游戏主线程保留一个逻辑处理器");
        while (!pending.isEmpty()) pending.removeFirst().run();
        var result = delta.get().frame();
        assertEquals(frame.digest(), result.previous());
        assertEquals(319, result.columns().stream().filter(TickFrame.Column::clockOnly).count());
        assertEquals(23, result.columns().stream().filter(c -> !c.clockOnly()).findFirst().orElseThrow().key().x());
        assertEquals(1, encoder.sequence());
        var fallback = encoder.prepareConcurrent(2, players, next, true, pending::add, 1).get();
        assertTrue(pending.isEmpty());
        assertTrue(fallback.frame().baseline());
        assertTrue(fallback.frame().columns().stream().noneMatch(TickFrame.Column::clockOnly));
    }

    @Test void rejectedWorkDrainsSubmittedSlicesAndCannotPublishAPartialFrame() throws Exception {
        var pending = new java.util.ArrayDeque<Runnable>();
        var active = manyColumns(5, -1);
        var frame = encoder.prepareConcurrent(1, players, active, false, task -> {
            if (pending.size() >= 2) throw new java.util.concurrent.RejectedExecutionException("计算池已关闭");
            pending.add(task);
        }, 8);
        assertFalse(frame.isDone());
        assertEquals(2, pending.size());
        while (!pending.isEmpty()) pending.removeFirst().run();
        var failure = assertThrows(java.util.concurrent.ExecutionException.class, frame::get);
        assertInstanceOf(java.util.concurrent.RejectedExecutionException.class, failure.getCause());
        assertEquals(0, encoder.sequence());
        var tiny = encoder.prepareConcurrent(1, players, Map.of(k, new CheckpointNbt.Measured(column(5, 7))),
                false, pending::add, 8).get();
        assertTrue(pending.isEmpty());
        assertTrue(tiny.frame().baseline());
    }

    @Test void measuredColumnsRetainLimitsAndNeverWalkTheSameSnapshotAgain() throws Exception {
        class Counted extends CompoundTag {
            int reads;
            @Override public int sizeInBytes() {
                reads++;
                return super.sizeInBytes();
            }
        }
        var tag = new Counted();
        tag.merge(column(5, 27));
        var measured = new CheckpointNbt.Measured(tag);
        assertEquals(1, tag.reads);
        var initial = encoder.prepareMeasured(1, players, Map.of(k, measured), false);
        assertEquals(1, tag.reads);
        encoder.confirm(initial, initial.digest());
        var current = new Counted();
        current.merge(column(6, 27));
        var nextColumn = new CheckpointNbt.Measured(current);
        var next = encoder.prepareMeasured(2, players, Map.of(k, nextColumn), false);
        assertTrue(next.frame().columns().get(0).clockOnly());
        var forced = encoder.prepareMeasured(2, players, Map.of(k, nextColumn), true);
        assertTrue(forced.frame().baseline());
        assertEquals(1, current.reads, "同一脱离世界的快照在重建完整基线时也不重复计算大小");
        assertArrayEquals(encoder.prepare(2, players, Map.of(k, current.copy()), true).frame().columns().get(0).full(),
                forced.frame().columns().get(0).full());
        var large = column(7, 27);
        large.putByteArray("large", new byte[(int) CheckpointNbt.REPLICA_NBT_LIMIT]);
        var oversized = new CheckpointNbt.Measured(large);
        assertTrue(oversized.bytes() > CheckpointNbt.REPLICA_NBT_LIMIT);
        assertNull(oversized.base(k));
        assertNull(CheckpointNbt.replicaBase(k, large));
        assertTrue(encoder.prepareMeasured(3, players, Map.of(k, oversized), false)
                .frame().columns().get(0).full().length > 0);
    }

    @Test void sequencedDeltasRestoreClockChangesDropsAndCompletePlayers() throws Exception {
        var mirror = new TickFrame.Mirror(1 << 20);
        var first = encoder.prepare(10, players, Map.of(k, column(10, 3), remote, column(10, 5)), false);
        assertTrue(first.frame().baseline());
        assertTrue(mirror.apply(first.wire()));
        assertEquals(2, mirror.size());
        assertEquals(1, mirror.sequence());
        assertThrows(IllegalArgumentException.class, () -> encoder.confirm(first, "corrupt"));
        assertEquals(0, encoder.sequence());
        encoder.confirm(first, first.digest());
        var clock = encoder.prepare(11, Map.of(me, new byte[]{3}), Map.of(k, column(11, 3)), false);
        assertFalse(clock.frame().baseline());
        assertTrue(clock.frame().columns().get(0).clockOnly());
        assertTrue(mirror.apply(clock.wire()));
        assertTrue(mirror.apply(clock.wire()), "重复帧只返回原回执");
        assertEquals(1, mirror.size());
        assertNull(mirror.chunk(remote));
        assertArrayEquals(new byte[]{3}, mirror.player(me));
        assertEquals(column(11, 3), NbtIo.readCompressed(new ByteArrayInputStream(mirror.chunk(k)), NbtAccounter.create(8192)));
        encoder.confirm(clock, clock.digest());
        var changed = encoder.prepare(12, players, Map.of(k, column(12, 17)), false);
        assertFalse(changed.frame().columns().get(0).clockOnly());
        assertTrue(mirror.apply(changed.wire()));
        assertEquals(column(12, 17), NbtIo.readCompressed(new ByteArrayInputStream(mirror.chunk(k)), NbtAccounter.create(8192)));
        assertFalse(mirror.apply(first.wire()), "延迟的基线不能回滚影子实例");
        assertEquals(3, mirror.sequence());
        byte[] copy = mirror.chunk(k);
        copy[0] = 0;
        assertNotEquals(0, mirror.chunk(k)[0]);
    }

    @Test void gapRequiresNewBaselineAndFailedCommitCannotAdvanceTheSource() throws Exception {
        var reader = new TickFrame.Mirror(65536);
        var p1 = encoder.prepare(11, players, Map.of(k, column(11, 7)), false);
        assertTrue(reader.apply(p1.wire()));
        encoder.confirm(p1, p1.digest());
        var p2 = encoder.prepare(12, players, Map.of(k, column(12, 7)), false);
        encoder.confirm(p2, p2.digest());
        var p3 = encoder.prepare(13, players, Map.of(k, column(13, 7)), false);
        assertFalse(reader.apply(p3.wire()));
        assertEquals(1, reader.sequence());
        encoder.confirm(p3, p3.digest());
        var p4 = encoder.prepare(14, players, Map.of(k, column(14, 7)), true);
        assertTrue(reader.apply(p4.wire()));
        assertEquals(4, reader.sequence());
        assertThrows(IllegalStateException.class, () -> encoder.confirm(p2, p2.digest()));
        assertEquals(3, encoder.sequence());
        var tooSmall = new TickFrame.Mirror(20);
        assertFalse(tooSmall.apply(p4.wire()));
        assertEquals(0, tooSmall.sequence());
    }

    @Test void longClockRunKeepsOneOriginalPayloadAndCanOnlyBeOfferedToItsAuthority() throws Exception {
        var mirror = new TickFrame.Mirror(65536);
        long footprint = 0;
        for (int step = 1; step <= 125; ++step) {
            var state = encoder.prepare(step, players, Map.of(k, column(step, 21)), false);
            assertFalse(mirror.apply(UUID.randomUUID(), state.wire()), "不能信任帧里自报的来源");
            assertTrue(mirror.apply(me, state.wire()));
            encoder.confirm(state, state.digest());
            if (step == 1) footprint = mirror.bytes();
            assertEquals(footprint, mirror.bytes(), "纯时钟增量只保留一份压缩地形");
        }
        assertTrue(mirror.contains(k));
        assertFalse(mirror.contains(remote));
        assertEquals(column(125, 21), NbtIo.readCompressed(
                new ByteArrayInputStream(mirror.chunk(k)), NbtAccounter.create(8192)));
        assertArrayEquals(players.get(me), mirror.player(me));
    }

    @Test void wrongCoordinatesMalformedLengthsAndPartialFramesNeverPublish() throws Exception {
        var tag = column(30, 8);
        tag.putInt("xPos", 13);
        assertThrows(IllegalArgumentException.class, () -> encoder.prepare(30, players, Map.of(k, tag), false));
        var result = encoder.prepare(31, players, Map.of(k, column(31, 88)), false);
        byte[] wire = result.wire();
        assertEquals(Sha256.hex(wire), result.digest());
        var mirror = new TickFrame.Mirror(4096);
        for (int cut : List.of(0, 1, 40, wire.length - 1, wire.length + 1)) {
            assertThrows(IOException.class, () -> mirror.apply(Arrays.copyOf(wire, cut)));
            assertEquals(0, mirror.sequence());
        }
        assertTrue(mirror.apply(wire));
        var other = new TickFrame.Encoder(UUID.randomUUID());
        assertThrows(IllegalArgumentException.class, () -> other.prepare(1, players, Map.of(k, column(1, 2)), false));
        var impostor = new TickFrame.Encoder(me).prepare(1, players, Map.of(k, column(1, 3)), false);
        assertFalse(mirror.apply(impostor.wire()));
        assertEquals(1, mirror.sequence());
    }
}
