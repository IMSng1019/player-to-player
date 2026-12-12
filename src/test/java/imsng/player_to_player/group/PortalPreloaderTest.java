package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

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
}
