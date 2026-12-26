package imsng.player_to_player.server;

import imsng.player_to_player.group.PlayerProgress;
import imsng.player_to_player.group.PlayerStateNbt;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerProgressPublishingTest {
    @TempDir Path root;
    private final UUID id = UUID.randomUUID();

    private byte[] player(int count) throws Exception {
        var tag = new CompoundTag();
        tag.putString("Dimension", "minecraft:overworld");
        tag.putUUID("UUID", id);
        var pos = new ListTag();
        for (double n : new double[]{-2, 74, 1}) pos.add(DoubleTag.valueOf(n));
        tag.put("Pos", pos);
        PlayerProgress.importLegacy(root.resolve("fixture"), id, tag);
        tag.getCompound(PlayerProgress.KEY).putByteArray("stats",
                ("{\"stats\":{\"minecraft:custom\":{\"minecraft:jump\":" + count + "}}}").getBytes(StandardCharsets.UTF_8));
        return PlayerStateNbt.encode(tag);
    }

    @Test void deferringVanillaJsonStillPublishesTheFullDurableProfileAndCannotRollBackTheNextOwner() throws Exception {
        var dir = root.resolve("playerdata");
        var file = dir.resolve(id + ".dat");
        var mirror = root.resolve("stats").resolve(id + ".json");
        UUID transaction = UUID.randomUUID();
        assertTrue(PlayerDataFileStore.reserve(file, transaction));
        try {
            byte[] first = player(31);
            assertTrue(PlayerDataFileStore.writeCheckpoint(dir, id, first, transaction, false));
            assertArrayEquals(first, Files.readAllBytes(file));
            assertFalse(Files.exists(mirror));
            assertFalse(PlayerDataFileStore.refreshProgress(dir, id), "未完成事务不得对外发布半套进度");
        } finally {
            PlayerDataFileStore.release(file, transaction);
        }
        assertTrue(PlayerDataFileStore.refreshProgress(dir, id));
        assertTrue(Files.readString(mirror).contains("31"));
        assertTrue(PlayerDataFileStore.write(dir, id, player(77)));
        assertTrue(PlayerDataFileStore.refreshProgress(dir, id), "旧任务只携带 UUID，执行时必须取最新文件");
        assertTrue(Files.readString(mirror).contains("77"));
        assertFalse(Files.readString(mirror).contains("31"));
    }
}
