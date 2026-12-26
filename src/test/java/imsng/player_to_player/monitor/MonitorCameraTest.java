package imsng.player_to_player.monitor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MonitorCameraTest {
    @Test
    void fittingBothNegativeAndPositiveMarkersNeverCutsOffTheOuterOnes() {
        var camera = new MonitorCamera("minecraft:overworld", 0, 0);
        camera.fit(-340, 83, 229, 390, 184, 112);
        assertTrue(Math.abs(camera.view().x() - 229) * camera.pixels() / camera.view().span() < 92);
        assertTrue(Math.abs(camera.view().x() + 340) * camera.pixels() / camera.view().span() < 92);
        assertTrue(Math.abs(camera.view().z() - 390) * camera.pixels() / camera.view().span() < 56);
    }

    @Test
    void draggingAndZoomingPreserveNegativeWorldCoordinatesAndClampAtTheWorldEdge() {
        var camera = new MonitorCamera("minecraft:overworld", -12, 1);
        int x = camera.chunkX(-13);
        int z = camera.chunkZ(9);
        camera.zoomBy(1, -13, 9);
        assertEquals(x, camera.chunkX(-13));
        assertEquals(z, camera.chunkZ(9));
        camera.dragFrom(camera.view(), camera.pixels() * 2, -camera.pixels());
        assertEquals(x - 2 * camera.view().span(), camera.chunkX(-13));
        assertEquals(z + camera.view().span(), camera.chunkZ(9));
        camera.focus("minecraft:the_end", 1_875_000, -1_875_000);
        camera.dragFrom(camera.view(), -200, 200);
        assertEquals(1_875_000, camera.view().x());
        assertEquals(-1_875_000, camera.view().z());
        for (int i = 0; i < 32; ++i) camera.zoomBy(1, 0, 0);
        assertEquals(256, camera.view().span());
        for (int i = 0; i < 32; ++i) camera.zoomBy(-1, 0, 0);
        assertEquals(1, camera.view().span());
        assertEquals(8, camera.pixels());
    }
}
