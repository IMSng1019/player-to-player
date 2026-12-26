package imsng.player_to_player.server;

import imsng.player_to_player.compute.ComputeScore;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.monitor.MonitorSnapshot;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import imsng.player_to_player.registry.PlayerTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MonitorSnapshotTest {
    private final UUID a = new UUID(0, 1), b = new UUID(0, 2), second = new UUID(0, 3);
    private static final String WORLD = "minecraft:overworld", END = "minecraft:the_end";

    @Test
    void authorizedSnapshotIncludesGroupedLoadAndDimensionClippedOwnershipWithoutHardwareIdentity(@TempDir Path root) {
        var groups = new GroupTable();
        groups.createGroup(a);
        groups.createGroup(b);
        groups.addSecondary(a, second);
        var players = new PlayerTable();
        players.put(new PlayerTable.PlayerEntry(a, "Copper", WORLD, -0.9, 65, 16, a, "primary"));
        players.put(new PlayerTable.PlayerEntry(second, "Guest", WORLD, 24, 64, 16, a, "secondary"));
        players.put(new PlayerTable.PlayerEntry(b, "Pine", END, 20, 70, -48, b, "primary"));
        var registry = new ChunkRegistry(null, null);
        assertTrue(registry.tryClaim(new ChunkKey(WORLD, -1, 1), a).granted());
        assertTrue(registry.tryClaim(new ChunkKey(WORLD, 2, 1), b).granted());
        assertTrue(registry.tryClaim(new ChunkKey(END, -1, 1), b).granted());
        assertFalse(registry.tryClaim(new ChunkKey(WORLD, 1, 1), a).granted());
        var computes = new ComputeTable();
        var cpu = new ComputeScore("NeverTransmit", 1500, 0, "unknown", 3L << 30, 12L << 30);
        var metrics = new RuntimeLoad(12345, 12, 22, 2, 1, false, a, false, false, 0, 0).toJson();
        var writes = new com.google.gson.JsonArray();
        writes.add(new ChunkKey(WORLD, -1, 1).asString());
        writes.add(new ChunkKey(WORLD, 2, 1).asString()); // 另一组持有，拒绝画上错误标记。
        metrics.add("writes", writes);
        computes.update(a, cpu, RuntimeLoad.parse(metrics));
        computes.update(second, cpu, new RuntimeLoad(-1, 0, 12, 1, 0, true, a, true, false, 34, 100));
        var view = new MonitorSnapshot.View(WORLD, -1, 1, 1);
        try (var wal = new DurableChunkJournal(root)) {
            var snapshot = MonitorService.snapshot(view, List.of(WORLD, END), groups, players, registry, computes,
                    wal, id -> id.equals(b) ? MonitorSnapshot.Phase.SPLITTING : MonitorSnapshot.Phase.ACTIVE,
                    id -> id.equals(a) ? new MonitorSnapshot.FrameStatus(330, 29, 301, true) : null);
            var request = ControlMessage.of(MessageType.MONITOR_SNAPSHOT);
            request.json().addProperty("_rid", 77);
            var frame = snapshot.reply(request);
            assertEquals(77, frame.rid());
            assertFalse(frame.json().toString().contains("NeverTransmit"));
            assertFalse(frame.json().toString().contains(a.toString()));
            var decoded = MonitorSnapshot.decode(frame);
            assertEquals(snapshot.summary(), decoded.summary());
            assertEquals(3, decoded.summary().players());
            assertEquals(3, decoded.summary().claimed());
            assertEquals(2, decoded.summary().groups().size());
            assertEquals(2, decoded.summary().markers().size());
            assertEquals(2, decoded.summary().groups().get(0).members());
            assertEquals(34, decoded.summary().groups().get(0).replicas());
            assertEquals(new MonitorSnapshot.FrameStatus(330, 29, 301, true),
                    decoded.summary().groups().get(0).frames());
            assertNull(decoded.summary().groups().get(1).frames());
            assertEquals(12, decoded.summary().pending());
            assertEquals(1, decoded.ownerAt(view.index(-1, 1)));
            assertEquals(2, decoded.ownerAt(view.index(2, 1)));
            assertTrue(decoded.conflictAt(view.index(1, 1)));
            assertTrue(decoded.writingAt(view.index(-1, 1)));
            assertFalse(decoded.writingAt(view.index(2, 1)));
            assertEquals(0, decoded.ownerAt(view.index(1, 1)));
            assertEquals(MonitorSnapshot.Phase.SPLITTING, decoded.summary().groups().get(1).phase());
            assertEquals(-1, decoded.summary().groups().get(0).x());
            assertTrue(frame.binary().length < 512, "稀疏地图应按连续段压缩");
            assertThrows(IllegalArgumentException.class, () -> MonitorSnapshot.decode(
                    ControlMessage.of(MessageType.MONITOR_SNAPSHOT, frame.json(), new byte[]{0, 0, 1, 1})));
            assertThrows(IllegalArgumentException.class, () -> MonitorSnapshot.decode(
                    ControlMessage.of(MessageType.MONITOR_SNAPSHOT, frame.json(), new byte[]{1, 0, 1})));
        }
    }

    @Test
    void negativeCoordinatesUseFloorAndLowResolutionMarksMixedCells() {
        var view = new MonitorSnapshot.View(WORLD, 0, -8, 4);
        assertEquals(view.index(0, -8) - 1, view.index(-1, -8));
        assertEquals(view.index(-1, -8), view.index(-4, -8));
        assertEquals(-1, view.index(Integer.MAX_VALUE, 99));
        assertThrows(IllegalArgumentException.class, () -> new MonitorSnapshot.View(WORLD, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new MonitorSnapshot.View(WORLD, 0, 0, 3));
        var grid = new MonitorSnapshot.Grid();
        int at = view.index(-1, -8);
        grid.owner(at, 2);
        grid.owner(at, 3);
        assertEquals(MonitorSnapshot.MIXED, grid.ownerAt(at));
        grid.owner(at, 3);
        assertEquals(MonitorSnapshot.MIXED, grid.ownerAt(at));
    }
}
