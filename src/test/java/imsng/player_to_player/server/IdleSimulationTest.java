package imsng.player_to_player.server;

import imsng.player_to_player.registry.ChunkKey;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 分配清单不能绕过已存在的持有者，也不能把所有无人机器同时交给多个组。 */
class IdleSimulationTest {
    @Test
    void exactOwnerThenStableNeighborThenSingleFallback() {
        var pos = new ChunkKey("minecraft:the_nether", -2, 8);
        var claims = new HashMap<ChunkKey, UUID>();
        var first = new UUID(0, 1);
        var second = new UUID(0, 2);
        var third = new UUID(0, 3);
        claims.put(new ChunkKey("minecraft:overworld", -2, 8), first);
        assertNull(IdleSimulation.destination(pos, claims::get, null));
        assertEquals(third, IdleSimulation.destination(pos, claims::get, third));
        claims.put(pos.neighbors4().get(0), second);
        assertEquals(second, IdleSimulation.destination(pos, claims::get, third));
        claims.put(pos.neighbors4().get(1), first);
        assertEquals(first, IdleSimulation.destination(pos, claims::get, third));
        claims.put(pos, second);
        assertEquals(second, IdleSimulation.destination(pos, claims::get, third));
    }
}
