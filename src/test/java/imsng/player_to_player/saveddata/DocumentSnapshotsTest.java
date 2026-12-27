package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 地图可能占用上万字节。只要对象和脏代次没变，多个在线组读取时复用同一份不可变快照。 */
class DocumentSnapshotsTest {
    private static final class Sample extends SavedData implements DocumentSnapshots.Versioned {
        int writes;
        long revision;
        @Override public long player_to_player$dataVersion() { return revision; }
        @Override public CompoundTag save(CompoundTag state) {
            writes++;
            state.putByteArray("colors", new byte[16384]);
            state.putLong("seq", revision);
            return state;
        }
    }

    @Test void manyReadersReuseUntilTheNextMutationReplacementOrBarrier() {
        var capture = new DocumentSnapshots();
        var first = new Sample();
        CompoundTag old = capture.read("map_0", first, 9, false);
        for (int i = 0; i < 256; i++) assertSame(old, capture.read("map_0", first, 10, false));
        assertEquals(1, first.writes);
        first.revision++;
        assertEquals(1, capture.read("map_0", first, 11, false).getLong("seq"));
        assertEquals(0, old.getLong("seq"));
        assertEquals(2, first.writes);
        var next = new Sample();
        next.revision = 1;
        capture.read("map_0", next, 11, false);
        capture.read("map_0", next, 12, true);
        capture.read("map_0", next, 250, false);
        assertEquals(3, next.writes);
    }
}
