package imsng.player_to_player.api;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 单元检查只驱动存储适配器。主线程、真实授权及换主由 SplitMonitorProcessSmokeTest 另测。 */
class ChunkDocumentTest {
    private final ChunkPos pos = new ChunkPos(-1, 2);
    private final ChunkDocument.Storage data = new ChunkDocument.Storage();

    private static CompoundTag value(int amount) {
        var tag = new CompoundTag();
        tag.putInt("amount", amount);
        return tag;
    }

    @Test void staleWritesCannotReviveADeletedValueEvenAfterReload() {
        assertEquals(0, data.read(null, pos).revision());
        assertTrue(data.save(null, pos).isEmpty());
        assertTrue(data.replace(null, pos, 0, Optional.of(value(47))));
        assertFalse(data.replace(null, pos, 0, Optional.of(value(77))));
        assertEquals(47, data.read(null, pos).value().orElseThrow().getInt("amount"));
        assertTrue(data.replace(null, pos, 1, Optional.empty()));
        CompoundTag saved = data.save(null, pos).orElseThrow();
        data.unload(null, pos);
        assertTrue(data.save(null, pos).isEmpty());
        data.load(null, pos, 1, Optional.of(saved));
        assertEquals(2, data.read(null, pos).revision());
        assertTrue(data.read(null, pos).value().isEmpty());
        assertFalse(data.replace(null, pos, 0, Optional.of(value(13))));
        assertTrue(data.replace(null, pos, 2, Optional.of(value(84))));
        assertEquals(3, data.read(null, pos).revision());
    }

    @Test void localMutationOfInputSnapshotOrSaveCannotChangeTheAuthoritativeDocument() {
        CompoundTag raw = value(7);
        assertTrue(data.replace(null, pos, 0, Optional.of(raw)));
        raw.putInt("amount", 16);
        var snapshot = data.read(null, pos);
        snapshot.value().orElseThrow().putInt("amount", 22);
        var exported = data.save(null, pos).orElseThrow();
        exported.getCompound("value").putInt("amount", 39);
        assertEquals(7, data.read(null, pos).value().orElseThrow().getInt("amount"));
        assertEquals(0, data.read(null, new ChunkPos(2, -1)).revision());
        var incoming = data.save(null, pos).orElseThrow();
        data.load(null, pos, 1, Optional.of(incoming));
        incoming.getCompound("value").putInt("amount", 73);
        assertEquals(7, data.read(null, pos).value().orElseThrow().getInt("amount"));
    }

    @Test void invalidDocumentsNeverReplaceTheLastConfirmedValue() {
        assertTrue(data.replace(null, pos, 0, Optional.of(value(8))));
        var tooLarge = value(1);
        tooLarge.putByteArray("bytes", new byte[256 * 1024]);
        assertThrows(IllegalArgumentException.class, () -> data.replace(null, pos, 1, Optional.of(tooLarge)));
        for (var malformed : new CompoundTag[]{new CompoundTag(), value(0)}) {
            assertThrows(IllegalArgumentException.class, () -> data.load(null, pos, 1, Optional.of(malformed)));
        }
        var invalid = new CompoundTag();
        invalid.putLong("revision", 1);
        invalid.putInt("value", 42);
        assertThrows(IllegalArgumentException.class, () -> data.load(null, pos, 1, Optional.of(invalid)));
        assertThrows(IllegalArgumentException.class, () -> data.load(null, pos, 2, data.save(null, pos)));
        assertEquals(8, data.read(null, pos).value().orElseThrow().getInt("amount"));
    }
}
