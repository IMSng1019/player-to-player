package imsng.player_to_player.group;

import imsng.player_to_player.server.PlayerDataFileStore;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerProgressTest {
    @TempDir Path root;
    private final UUID owner = UUID.randomUUID();

    private CompoundTag player() {
        var tag = new CompoundTag();
        tag.putUUID("UUID", owner);
        tag.putString("Dimension", "minecraft:overworld");
        var position = new ListTag();
        for (double coordinate : new double[]{1, 63, 2}) position.add(DoubleTag.valueOf(coordinate));
        tag.put("Pos", position);
        return tag;
    }

    private Path file(Path world, String kind) { return world.resolve(kind).resolve(owner + ".json"); }

    private void write(Path world, String kind, String body) throws IOException {
        var file = file(world, kind);
        Files.createDirectories(file.getParent());
        Files.writeString(file, body);
    }

    @Test void migrateOnlyOnceWithThePlayerAndMaterializeBeforeOpeningTheNextWorld() throws Exception {
        String stats = """
                {"stats":{"minecraft:custom":{"minecraft:play_time":303}},"DataVersion":3700}
                """;
        String criteria = """
                {"demo:route":{"criteria":{"first":"2026-12-26 10:00:00 +0000"},"done":true},"DataVersion":3700}
                """;
        Path source = root.resolve("saved"), next = root.resolve("new");
        write(source, "stats", stats);
        write(source, "advancements", criteria);
        var tag = player();
        PlayerProgress.importLegacy(source, owner, tag);
        byte[] bytes = PlayerStateNbt.encode(tag);
        var loaded = PlayerStateNbt.decodeValidated(bytes);
        write(source, "stats", "{}");
        PlayerProgress.importLegacy(source, owner, loaded);
        assertEquals(tag, loaded, "独立文件不能覆盖已确认的玩家快照");
        assertTrue(PlayerDataFileStore.write(next.resolve("playerdata"), owner, bytes));
        assertEquals(stats, Files.readString(file(next, "stats")));
        assertEquals(criteria, Files.readString(file(next, "advancements")));
        assertArrayEquals(bytes, Files.readAllBytes(next.resolve("playerdata").resolve(owner + ".dat")));
        assertThrows(IOException.class, () -> PlayerProgress.install(next, UUID.randomUUID(), loaded));
    }

    @Test void emptyAuthoritativeHistoryClearsAnOlderWorkersProgressAndNeverTouchesOtherPlayers() throws Exception {
        var tag = player();
        var world = root.resolve("target");
        PlayerProgress.importLegacy(root.resolve("fresh"), owner, tag);
        write(world, "stats", "{\"old\":1}");
        write(world, "advancements", "{\"old\":1}");
        var other = world.resolve("advancements").resolve(UUID.randomUUID() + ".json");
        Files.writeString(other, "other");
        PlayerProgress.install(world, owner, tag);
        assertFalse(Files.readString(file(world, "advancements")).contains("old"));
        assertFalse(Files.readString(file(world, "stats")).contains("old"));
        assertEquals("other", Files.readString(other));
        assertTrue(tag.contains(PlayerProgress.KEY, Tag.TAG_COMPOUND));
    }

    @Test void invalidSidecarsAndOversizedRecordsAreRejectedBeforeWritingAnyVanillaFile() throws Exception {
        var tag = player();
        var source = root.resolve("before");
        PlayerProgress.importLegacy(source, owner, tag);
        for (byte[] value : new byte[][]{"[]".getBytes(StandardCharsets.UTF_8),
                new byte[]{(byte) 0xc0, (byte) 0x80}, new byte[PlayerProgress.MAX_BYTES + 1]}) {
            var malformed = tag.copy();
            malformed.getCompound(PlayerProgress.KEY).putByteArray("advancements", value);
            assertThrows(IOException.class, () -> PlayerStateNbt.decodeValidated(PlayerStateNbt.encode(malformed)));
            assertThrows(IOException.class, () -> PlayerProgress.install(root, owner, malformed));
            assertFalse(Files.exists(file(root, "stats")));
        }
        var malformed = tag.copy();
        malformed.getCompound(PlayerProgress.KEY).remove("stats");
        assertFalse(PlayerDataFileStore.write(root.resolve("playerdata"), owner, PlayerStateNbt.encode(malformed)));
        assertFalse(Files.exists(file(root, "advancements")));
        write(source, "stats", "broken json");
        assertThrows(IOException.class, () -> PlayerProgress.importLegacy(source, owner, player()));
    }

    @Test void futureVersionsAndMalformedCriterionOrCounterTypesCannotReplaceVanillaFiles() throws Exception {
        var player = player();
        PlayerProgress.importLegacy(root.resolve("fresh"), owner, player);
        for (String json : new String[]{"{\"DataVersion\":3701}", "{\"DataVersion\":false}",
                "{\"demo:progress\":{\"criteria\":false}}", "{\"demo:progress\":{\"done\":\"yes\"}}"}) {
            var invalid = player.copy();
            invalid.getCompound(PlayerProgress.KEY).putByteArray("advancements", json.getBytes(StandardCharsets.UTF_8));
            assertThrows(IOException.class, () -> PlayerProgress.install(root, owner, invalid));
        }
        for (String json : new String[]{"{\"stats\":{\"demo:used\":true}}",
                "{\"stats\":{\"minecraft:custom\":{\"minecraft:jump\":-0.5}}}"}) {
            var invalid = player.copy();
            invalid.getCompound(PlayerProgress.KEY).putByteArray("stats", json.getBytes(StandardCharsets.UTF_8));
            assertThrows(IOException.class, () -> PlayerProgress.install(root, owner, invalid));
        }
        assertFalse(Files.exists(root.resolve("advancements")));
        assertFalse(Files.exists(root.resolve("stats")));
    }

    @Test void oldPayloadsWithoutAProfileStillDecodeAndCannotEraseLocalFiles() throws Exception {
        var raw = player();
        assertEquals(raw, PlayerStateNbt.decodeValidated(PlayerStateNbt.encode(raw)));
        write(root, "stats", "{\"legacy\":1}");
        PlayerProgress.install(root, owner, raw);
        assertEquals("{\"legacy\":1}", Files.readString(file(root, "stats")));
    }
}
