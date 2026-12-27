package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class IdleTicketClientTest {
    private static final ChunkKey KEY = new ChunkKey("minecraft:the_nether", -2, 3);
    private static final ChunkKey OTHER = new ChunkKey("minecraft:overworld", -2, 3);
    private static final ChunkTickets.Snapshot PORTAL = new ChunkTickets.Snapshot(false, List.of(
            new ChunkTickets.Portal(new BlockPos(-32, 64, 48), 3, 17)));

    @Test void lastPlayerExitKeepsOnlyFullColumnsOfSurvivingTicketsInTheirOwnDimensions() {
        var portal = new CompoundTag();
        var forced = new CompoundTag();
        var pos = new ChunkPos(KEY.x(), KEY.z());
        ChunkTickets.write(pos, portal, PORTAL);
        ChunkTickets.write(pos, forced, new ChunkTickets.Snapshot(true, List.of()));
        var retained = IdleTicketClient.retainedColumns(java.util.Map.of(KEY, portal, OTHER, forced));
        assertEquals(49 + 25, retained.size());
        assertTrue(retained.contains(new ChunkKey(KEY.dimension(), 1, 6)));
        assertFalse(retained.contains(new ChunkKey(OTHER.dimension(), 1, 6)));
        assertTrue(retained.contains(new ChunkKey(OTHER.dimension(), 0, 5)));
        assertTrue(IdleTicketClient.retainedColumns(java.util.Map.of(KEY, new CompoundTag())).isEmpty());
    }

    @Test
    void repeatedCenterPollDoesNotRenewExpiredPortal() {
        var state = new IdleTicketClient.Assignments();
        var reply = new IdleTicketClient.Reply(Set.of(KEY), Set.of());
        state.receive(reply);
        assertTrue(state.needs(KEY));
        state.complete(KEY);
        state.receive(reply);
        assertFalse(state.needs(KEY));
        state.receive(new IdleTicketClient.Reply(Set.of(), Set.of()));
        state.receive(reply);
        assertTrue(state.needs(KEY));
    }

    @Test
    void committedHandoffSurvivesAnOlderPollAndDoesNotReuseItsForceFlag() {
        var state = new IdleTicketClient.Assignments();
        state.handoff(KEY);
        state.receive(new IdleTicketClient.Reply(Set.of(), Set.of()));
        assertTrue(state.needs(KEY));
        state.receive(new IdleTicketClient.Reply(Set.of(KEY), Set.of(KEY)));
        assertEquals(PORTAL, state.resolve(KEY, PORTAL));
        state.complete(KEY);
        assertFalse(state.needs(KEY));
    }

    @Test
    void centerForcedChunksWorkWithoutTerrainAndKeepExistingPortalLifetime() {
        var state = new IdleTicketClient.Assignments();
        var body = new JsonObject();
        var chunks = new JsonArray();
        chunks.add(KEY.asString());
        chunks.add(OTHER.asString());
        body.add("chunks", chunks);
        var forced = new JsonArray();
        forced.add(KEY.asString());
        body.add("forced", forced);
        state.receive(IdleTicketClient.parse(ControlMessage.of(MessageType.IDLE_TICKETS, body)));
        assertTrue(state.resolve(KEY, null).forced());
        var combined = state.resolve(KEY, PORTAL);
        assertTrue(combined.forced());
        assertEquals(PORTAL.portals(), combined.portals());
        assertNull(state.resolve(OTHER, null));
        state.complete(KEY);
        assertNull(state.resolve(KEY, null));
    }

    @Test
    void ignoredRequestsCannotClearAssignmentsOrInjectForeignForceKeys() {
        assertNull(IdleTicketClient.parse(ControlMessage.of(MessageType.ERROR)));
        var body = new JsonObject();
        body.addProperty("retry", true);
        assertNull(IdleTicketClient.parse(ControlMessage.of(MessageType.IDLE_TICKETS, body)));
        body.addProperty("retry", false);
        body.add("chunks", new JsonArray());
        var forced = new JsonArray();
        forced.add(KEY.asString());
        body.add("forced", forced);
        assertThrows(IllegalArgumentException.class,
                () -> IdleTicketClient.parse(ControlMessage.of(MessageType.IDLE_TICKETS, body)));
    }

    @Test
    void stopSaveKeepsEarlierRemainingTimeAndNewerTerrainFields() {
        var pos = new ChunkPos(KEY.x(), KEY.z());
        CompoundTag before = new CompoundTag();
        ChunkTickets.write(pos, before, PORTAL);
        CompoundTag last = new CompoundTag();
        last.putInt("revision", 123);
        ChunkTickets.preserve(before, last);
        assertEquals(123, last.getInt("revision"));
        assertEquals(PORTAL, ChunkTickets.read(pos, last));
        ChunkTickets.preserve(new CompoundTag(), last);
        assertFalse(ChunkTickets.read(pos, last).active());
    }
}
