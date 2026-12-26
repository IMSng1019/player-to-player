package imsng.player_to_player.metadata;

import imsng.player_to_player.api.GlobalData;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;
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
