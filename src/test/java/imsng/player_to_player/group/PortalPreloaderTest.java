package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.SplitRegion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PortalPreloaderTest {
    @AfterEach
    void clearSession() {
        PortalPreloader.reset();
    }

    @Test
    void onlySameDestinationSharesCooldown() {
        ChunkKey nether = new ChunkKey("minecraft:the_nether", -1, 2);
        assertTrue(PortalPreloader.shouldProbe(nether, 0));
        assertFalse(PortalPreloader.shouldProbe(nether, 4999));
        assertTrue(PortalPreloader.shouldProbe(new ChunkKey("minecraft:overworld", -1, 2), 4999));
        assertTrue(PortalPreloader.shouldProbe(nether, 5000));
        PortalPreloader.reset();
        assertTrue(PortalPreloader.shouldProbe(nether, 5001));
    }

    @Test
    void ongoingEndMachineOnlyBlocksItsOwnLoadedIslands() {
        ChunkKey machine = new ChunkKey("minecraft:overworld", -1, -1);
        ChunkKey platform = new ChunkKey("minecraft:the_end", 6, 0);
        ChunkKey distant = new ChunkKey("minecraft:overworld", 100, 100);
        Set<ChunkKey> tracked = Set.of(machine, platform, distant);
        PortalPreloader.recordCrossing(machine, platform, 0);
        PortalPreloader.recordCrossing(machine, platform, 9_000);
        List<SplitRegion> active = PortalPreloader.machineRegions(tracked, Set.of(), 18_999);
        assertEquals(2, active.size(), "同一物料流按两端区块计一次");
        assertTrue(SplitRegionPlan.plan(tracked, List.of(point(machine)), List.of(point(platform)), active).isEmpty());
        assertTrue(SplitRegionPlan.plan(tracked, List.of(point(platform)), List.of(point(machine)), active).isEmpty());
        assertTrue(SplitRegionPlan.plan(tracked, List.of(point(distant)), List.of(point(machine)), active).isPresent());
        assertTrue(PortalPreloader.machineRegions(tracked, Set.of(), 19_000).isEmpty());
    }

    @Test
    void actualPortalTicketOutlivesObservationWhileUnloadedEndpointDoesNotBlock() {
        ChunkKey source = new ChunkKey("minecraft:overworld", 16, 10);
        ChunkKey exit = new ChunkKey("minecraft:the_nether", 2, 1);
        ChunkKey portalBlock = new ChunkKey(exit.dimension(), 3, 1);
        PortalPreloader.recordCrossing(source, exit, 0);
        assertTrue(PortalPreloader.machineRegions(Set.of(source), Set.of(), 100).isEmpty());
        assertEquals(2, PortalPreloader.machineRegions(Set.of(source, exit), Set.of(portalBlock), 60_000).size());
        assertTrue(PortalPreloader.machineRegions(Set.of(source, exit), Set.of(), 60_001).isEmpty());
        PortalPreloader.recordCrossing(source, exit, 60_002);
        PortalPreloader.reset();
        assertTrue(PortalPreloader.machineRegions(Set.of(source, exit), Set.of(portalBlock), 60_003).isEmpty());
    }

    private static SplitRegion point(ChunkKey key) {
        return new SplitRegion(key.dimension(), key.x(), key.x(), key.z(), key.z());
    }
}
