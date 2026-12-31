package imsng.player_to_player.metadata;

import imsng.player_to_player.api.GlobalData;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GlobalTransactionsTest {
    @TempDir Path folder;
    private final ResourceLocation id = new ResourceLocation("fixture", "ledger");
    private final UUID a = UUID.randomUUID(), b = UUID.randomUUID();
    private final GlobalTransactions tx = new GlobalTransactions();

    GlobalTransactionsTest() {
        tx.register(id, 1, (group, current, replacement) -> replacement.isEmpty()
                || (replacement.get().getLong("left") >= 0 && replacement.get().getLong("right") >= 0
                && replacement.get().getLong("left") + replacement.get().getLong("right") == 100));
    }

    private CompoundTag balances(int left) {
        CompoundTag tag = new CompoundTag();
        tag.putLong("left", left);
        tag.putLong("right", 100 - left);
        return tag;
    }

    private GlobalTransactions.Outcome write(MetadataStore store, UUID source, long revision, UUID operation,
                                              CompoundTag next) throws Exception {
        return tx.commit(store, source, id, revision, 1, operation, Optional.ofNullable(next));
    }

    @Test void retriesNeverReapplyAPaymentAndOldValuesCannotReappearAfterDeletion() throws Exception {
        UUID id1 = UUID.randomUUID();
        try (var store = MetadataStore.open(folder, "test", new CompoundTag())) {
            var update = balances(95);
            var first = write(store, a, 0, id1, update);
            assertEquals(GlobalData.Status.COMMITTED, first.result().status());
            assertNotNull(first.patch());
            update.putInt("left", -500);
            first.result().snapshot().value().orElseThrow().putInt("left", -500);
            var conflict = write(store, b, 0, UUID.randomUUID(), balances(1));
            assertEquals(GlobalData.Status.CONFLICT, conflict.result().status());
            assertNull(conflict.patch());
            assertEquals(95, conflict.result().snapshot().value().orElseThrow().getLong("left"));
            assertThrows(IllegalArgumentException.class, () -> write(store, b, 0, id1, balances(3)));
            assertThrows(IllegalArgumentException.class, () -> write(store, b, 1, UUID.randomUUID(), balances(-1)));
            write(store, b, 1, UUID.randomUUID(), null);
            assertEquals(2L, tx.read(store.snapshot(), id).revision());
        }
        try (var reopened = MetadataStore.open(folder, "test", new CompoundTag())) {
            var retry = write(reopened, b, 0, id1, balances(95));
            assertEquals(GlobalData.Status.REPLAYED, retry.result().status());
            assertNull(retry.patch());
            assertEquals(1, retry.result().snapshot().revision());
            assertEquals(2, tx.read(reopened.snapshot(), id).revision());
            assertTrue(tx.read(reopened.snapshot(), id).value().isEmpty());
            assertEquals(GlobalData.Status.CONFLICT, write(reopened, a, 0, UUID.randomUUID(), balances(99)).result().status());
            assertEquals(3, write(reopened, a, 2, UUID.randomUUID(), balances(50)).result().snapshot().revision());
        }
    }

    @Test void twoGroupsRaceWithoutDependingOnTheGlobalClockVersion() throws Exception {
        try (var store = MetadataStore.open(folder, "test", new CompoundTag())) {
            var time = new CompoundTag();
            time.putLong("DayTime", 413);
            store.checkpointChanges(time, Set.of());
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            var calls = java.util.stream.Stream.of(a,b).map(who -> CompletableFuture.supplyAsync(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    return write(store, who, 0, UUID.randomUUID(), balances(who.equals(a) ? 40 : 70)).result().status();
                } catch (Exception ex) { throw new AssertionError(ex); }
            })).toList();
            assertEquals(Set.of(GlobalData.Status.COMMITTED, GlobalData.Status.CONFLICT),
                    Set.of(calls.get(0).get(8, TimeUnit.SECONDS), calls.get(1).get(8, TimeUnit.SECONDS)));
            assertEquals(413, store.snapshot().data().getLong("DayTime"));
            assertEquals(1, tx.read(store.snapshot(), id).revision());
        }
    }

    @Test void globalWriteQueuedByAnEarlierPrimaryCannotReachARecreatedGroup() throws Exception {
        var groups = new imsng.player_to_player.server.GroupTable();
        groups.createGroup(a);
        var earlier = groups.primaryAuthority(a);
        groups.removeClient(a);
        groups.createGroup(a);
        try (var store = MetadataStore.open(folder, "test", new CompoundTag())) {
            assertThrows(IllegalStateException.class, () -> groups.commitAsPrimary(earlier,
                    () -> write(store, a, 0, UUID.randomUUID(), balances(40))));
            assertEquals(0, store.snapshot().version());
            assertEquals(1, groups.commitAsPrimary(groups.primaryAuthority(a),
                    () -> write(store, a, 0, UUID.randomUUID(), balances(35))).result().snapshot().revision());
        }
    }

    @Test void multiDocumentVersionConflictValidationAndReplayAreAllOrNothing() throws Exception {
        var log = new ResourceLocation("fixture", "payout");
        tx.register(log, 2, (group, before, after) -> after.isEmpty()
                || after.orElseThrow().getLong("left") <= 80);
        var op = UUID.randomUUID();
        var first = Map.of(id, new GlobalData.Snapshot(0, 1, Optional.of(balances(70))),
                log, new GlobalData.Snapshot(0, 2, Optional.of(balances(30))));
        try (var store = MetadataStore.open(folder, "test", new CompoundTag())) {
            var posted = tx.commitAll(store, a, op, first);
            assertEquals(GlobalData.Status.COMMITTED, posted.result().status());
            assertEquals(2, posted.patch().set().size());
            assertEquals(1, store.snapshot().version(), "两个文档必须只有一条日志");
            var conflict = tx.commitAll(store, b, UUID.randomUUID(), Map.of(
                    id, new GlobalData.Snapshot(1, 1, Optional.of(balances(22))),
                    log, new GlobalData.Snapshot(0, 2, Optional.empty())));
            assertEquals(GlobalData.Status.CONFLICT, conflict.result().status());
            assertNull(conflict.patch());
            assertEquals(70, conflict.result().snapshots().get(id).value().orElseThrow().getLong("left"));
            assertEquals(30, conflict.result().snapshots().get(log).value().orElseThrow().getLong("left"));
            assertThrows(IllegalArgumentException.class, () -> tx.commitAll(store, b, UUID.randomUUID(), Map.of(
                    id, new GlobalData.Snapshot(1, 1, Optional.empty()),
                    log, new GlobalData.Snapshot(1, 2, Optional.of(balances(92))))));
            assertEquals(1, store.snapshot().version(), "被拒的批次中其他有效修改也不得提交");
            assertEquals(1, tx.read(store.snapshot(), id).revision());
            assertThrows(IllegalArgumentException.class, () -> write(store, b, 0, op, balances(70)));
            var removed = tx.commitAll(store, b, UUID.randomUUID(), Map.of(
                    id, new GlobalData.Snapshot(1, 1, Optional.empty()),
                    log, new GlobalData.Snapshot(1, 2, Optional.empty())));
            assertEquals(GlobalData.Status.COMMITTED, removed.result().status());
        }
        try (var restored = MetadataStore.open(folder, "test", new CompoundTag())) {
            var replay = tx.commitAll(restored, b, op, first);
            assertEquals(GlobalData.Status.REPLAYED, replay.result().status());
            assertNull(replay.patch());
            assertEquals(1, replay.result().snapshots().get(log).revision());
            assertEquals(2, tx.read(restored.snapshot(), log).revision());
            assertTrue(tx.read(restored.snapshot(), id).value().isEmpty());
            assertTrue(tx.read(restored.snapshot(), log).value().isEmpty());
        }
    }

    @Test void jointCheckIncludesUntouchedKeysAndCannotBeBypassedWithOneWrite() throws Exception {
        var other = new ResourceLocation("fixture", "reserve");
        var constraint = new ResourceLocation("fixture", "total");
        tx.register(other, 1, (writer, old, replacement) -> true);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var keys = new java.util.HashSet<>(Set.of(id, other));
        tx.addRule(constraint, keys, (writer, before, after) -> {
            calls.incrementAndGet();
            assertEquals(Set.of(id, other), before.keySet());
            assertEquals(before.keySet(), after.keySet());
            assertThrows(UnsupportedOperationException.class, () -> before.remove(id));
            assertThrows(UnsupportedOperationException.class, () -> after.clear());
            after.get(id).value().ifPresent(data -> data.putLong("left", 999));
            // 任意单份文档都满足自身的校验，还必须联合满足两份值之和为 100。
            return after.values().stream().mapToLong(snapshot ->
                    snapshot.value().map(value -> value.getLong("left")).orElse(0L)).sum() == 100;
        });
        keys.clear(); // 调用者随后修改集合也不能减少约束范围。
        UUID operation = UUID.randomUUID();
        var both = Map.of(id, new GlobalData.Snapshot(0, 1, Optional.of(balances(60))),
                other, new GlobalData.Snapshot(0, 1, Optional.of(balances(40))));
        try (var store = MetadataStore.open(folder, "test", new CompoundTag())) {
            assertThrows(IllegalArgumentException.class, () -> write(store, a, 0, UUID.randomUUID(), balances(60)));
            assertEquals(0, store.snapshot().version());
            assertEquals(GlobalData.Status.COMMITTED, tx.commitAll(store, a, operation, both).result().status());
            var denied = assertThrows(GlobalData.InvariantViolation.class,
                    () -> write(store, b, 1, UUID.randomUUID(), balances(75)));
            assertEquals(constraint, denied.rule());
            assertThrows(IllegalArgumentException.class, () -> tx.commit(store, b, other, 1, 1,
                    UUID.randomUUID(), Optional.empty()));
            assertEquals(1, store.snapshot().version());
            assertEquals(60, tx.read(store.snapshot(), id).value().orElseThrow().getLong("left"));
            assertEquals(40, tx.read(store.snapshot(), other).value().orElseThrow().getLong("left"));
            assertEquals(GlobalData.Status.CONFLICT, write(store, b, 0, UUID.randomUUID(), balances(99)).result().status());
        }
        try (var reopened = MetadataStore.open(folder, "test", new CompoundTag())) {
            assertEquals(GlobalData.Status.REPLAYED, tx.commitAll(reopened, b, operation, both).result().status());
            assertEquals(4, calls.get(), "冲突与重放均不应进入联合校验");
        }
    }

    @Test void unrelatedRulesDoNotRunAndInvalidRegistrationsFailEarly() throws Exception {
        var other = new ResourceLocation("fixture", "other");
        var rule = new ResourceLocation("fixture", "guard");
        GlobalData.Invariant reject = (writer, before, after) -> false;
        assertThrows(IllegalArgumentException.class, () -> tx.addRule(rule, Set.of(), reject));
        assertThrows(IllegalArgumentException.class, () -> tx.addRule(rule, Set.of(other), reject));
        tx.register(other, 1, (writer, old, next) -> true);
        tx.addRule(rule, Set.of(other), reject);
        assertThrows(IllegalArgumentException.class, () -> tx.addRule(rule, Set.of(id), reject));
        try (var store = MetadataStore.open(folder, "test", new CompoundTag())) {
            assertEquals(GlobalData.Status.COMMITTED, write(store, b, 0, UUID.randomUUID(), balances(42)).result().status());
            assertThrows(IllegalArgumentException.class, () ->
                    tx.commit(store, a, other, 0, 1, UUID.randomUUID(), Optional.of(balances(42))));
        }
    }

    @Test void batchPayloadsAreBoundedAndCopiedBeforePublication() {
        var raw = balances(55);
        var proposal = new GlobalData.Update(3, Optional.of(raw));
        raw.putLong("left", 1);
        proposal.value().orElseThrow().putLong("left", 2);
        assertEquals(55, proposal.value().orElseThrow().getLong("left"));
        var frame = Map.of(id, new GlobalData.Snapshot(3, 1, proposal.value()));
        assertEquals(frame, GlobalTransactions.decodeAll(GlobalTransactions.encodeAll(frame)));
        assertThrows(IllegalArgumentException.class, () -> GlobalTransactions.decodeAll(new CompoundTag()));
        assertThrows(IllegalArgumentException.class, () -> new GlobalData.Update(-1, Optional.empty()));
        var huge = new CompoundTag();
        for (int i = 0; i < 17; ++i)
            huge.put("fixture:k" + i, GlobalTransactions.encode(frame.get(id)));
        assertThrows(IllegalArgumentException.class, () -> GlobalTransactions.decodeAll(huge));
        var malformed = new CompoundTag();
        malformed.putString("example:test", "invalid");
        assertThrows(IllegalArgumentException.class, () -> GlobalTransactions.decodeAll(malformed));
    }

    @Test void onlyRegisteredChannelsWithValidShapesCanReachTheStore() throws Exception {
        try (var store = MetadataStore.open(folder, "test", new CompoundTag())) {
            assertThrows(IllegalArgumentException.class, () -> tx.register(id, 1, (g,s,v) -> true));
            assertThrows(IllegalArgumentException.class, () -> tx.commit(store, a,
                    new ResourceLocation("unknown", "test"), 0, 1, UUID.randomUUID(), Optional.empty()));
            assertThrows(IllegalArgumentException.class, () -> tx.commit(store, a, id, 0, 9,
                    UUID.randomUUID(), Optional.of(balances(3))));
            var huge = balances(3);
            huge.putByteArray("large", new byte[300000]);
            assertThrows(IllegalArgumentException.class, () -> write(store, a, 0, UUID.randomUUID(), huge));
            assertEquals(0, store.snapshot().version());
            assertEquals(0, tx.read(store.snapshot(), id).revision());
        }
    }
}
