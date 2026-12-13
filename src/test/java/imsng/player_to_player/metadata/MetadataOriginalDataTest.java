package imsng.player_to_player.metadata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MetadataOriginalDataTest {
    @TempDir Path world;

    @Test void holdsOnlyTheSelectedSaveUntilRecoveryAcceptsIt() throws IOException {
        assertTrue(MetadataOriginalData.take(world).isEmpty());
        CompoundTag original = new CompoundTag();
        original.putLong("DayTime", 12345L);
        original.putString("player_to_player:save", "offline-edit");
        original.putString("example:unregistered", "unmodified");
        CompoundTag root = new CompoundTag();
        root.put("Data", original);
        NbtIo.writeCompressed(root, world.resolve("level.dat"));
        MetadataOriginalData.deferSaves(world.resolve("."));
        try {
            assertTrue(MetadataOriginalData.savesDeferred(world));
            assertFalse(MetadataOriginalData.savesDeferred(world.resolve("other")));
            assertEquals(original, MetadataOriginalData.take(world));
            assertTrue(MetadataOriginalData.savesDeferred(world), "读出不代表通过了恢复检查");
        } finally {
            MetadataOriginalData.allowSaves(world);
        }
        assertFalse(MetadataOriginalData.savesDeferred(world));
    }

    @Test void missingOrMalformedSelectedSaveCannotSilentlyBecomeAnEmptyImport() throws IOException {
        MetadataOriginalData.deferSaves(world);
        try {
            assertThrows(IOException.class, () -> MetadataOriginalData.take(world));
            NbtIo.writeCompressed(new CompoundTag(), world.resolve("level.dat"));
            assertThrows(IOException.class, () -> MetadataOriginalData.take(world));
            Files.writeString(world.resolve("level.dat"), "broken");
            assertThrows(IOException.class, () -> MetadataOriginalData.take(world));
            assertTrue(MetadataOriginalData.savesDeferred(world));
        } finally {
            MetadataOriginalData.allowSaves(world);
        }
    }

    @Test void retainsOpaqueFieldsAndUnknownRulesWithoutRestoringManagedOrDeletedData() {
        CompoundTag old = new CompoundTag();
        CompoundTag mod = new CompoundTag();
        mod.putIntArray("data", new int[]{3, 2, 1});
        old.put("example:unregistered", mod);
        old.put("example:updated", mod.copy());
        old.put("CustomBossEvents", mod.copy());
        old.put("Player", mod.copy());
        old.putString("player_to_player:save", "private");
        old.putString("__p2pInstanceId", "private");
        old.putLong("RandomSeed", 42L);
        old.putLong("Time", 123L);
        CompoundTag oldRules = new CompoundTag();
        oldRules.putString("doDaylightCycle", "true");
        oldRules.putString("example:custom", "true");
        old.put("GameRules", oldRules);
        CompoundTag target = new CompoundTag();
        target.put("example:updated", new CompoundTag());
        CompoundTag newRules = new CompoundTag();
        newRules.putString("doDaylightCycle", "false");
        target.put("GameRules", newRules);

        MetadataOriginalData.preserve(target, old);
        assertEquals(3, target.size());
        assertTrue(target.getCompound("example:updated").isEmpty(), "模组明确写出的空对象不得被补回旧子项");
        assertEquals("false", newRules.getString("doDaylightCycle"));
        assertEquals("true", newRules.getString("example:custom"));
        mod.getIntArray("data")[0] = 9;
        assertArrayEquals(new int[]{3, 2, 1}, target.getCompound("example:unregistered").getIntArray("data"));
    }
}
