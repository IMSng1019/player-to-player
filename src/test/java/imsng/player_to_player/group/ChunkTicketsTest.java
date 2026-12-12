package imsng.player_to_player.group;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChunkTicketsTest {
    private final ChunkPos pos = new ChunkPos(-2, 5);
    private final BlockPos key = new BlockPos(-17, 67, 85);

    private ChunkTickets.Snapshot sample() {
        return new ChunkTickets.Snapshot(true, List.of(new ChunkTickets.Portal(key, 3, 3),
                new ChunkTickets.Portal(key.above(), 3, 0)));
    }

    @Test void restoresAgeAgainstNewClockWithoutGivingAnExtraLifetime() {
        assertEquals(300, TicketType.PORTAL.timeout());
        assertEquals(300, ChunkTickets.remaining(901, 901));
        assertEquals(0, ChunkTickets.remaining(901, 601));
        var portal = new ChunkTickets.Portal(key, 3, 7);
        long created = ChunkTickets.createdAt(2, portal);
        assertEquals(-291, created);
        assertEquals(7, ChunkTickets.remaining(2, created));
        assertEquals(0, ChunkTickets.remaining(9, created));
        assertThrows(IllegalStateException.class, () -> ChunkTickets.remaining(10, created));
    }

    @Test void stopPreservesOnlyTheTicketFieldAndDoesNotAliasEarlierNbt() {
        CompoundTag before = new CompoundTag();
        CompoundTag current = new CompoundTag();
        assertFalse(ChunkTickets.read(pos, before).active());
        ChunkTickets.write(pos, before, sample());
        current.putString("other", "final");
        ChunkTickets.preserve(before, current);
        before.getCompound("tickets").remove("portals");
        assertEquals("final", current.getString("other"));
        assertEquals(sample(), ChunkTickets.read(pos, current));
        ChunkTickets.preserve(new CompoundTag(), current);
        assertFalse(ChunkTickets.read(pos, current).active());
    }

    @Test void rejectsForgedOwnershipRadiusLifetimeAndDuplicateKeys() {
        CompoundTag state = new CompoundTag();
        ChunkTickets.write(pos, state, sample());
        assertThrows(IllegalArgumentException.class, () -> ChunkTickets.read(new ChunkPos(0, 0), state));
        CompoundTag ticket = state.getCompound("tickets").getList("portals", Tag.TAG_COMPOUND).getCompound(0);
        ticket.putLong("key", BlockPos.ZERO.asLong());
        assertThrows(IllegalArgumentException.class, () -> ChunkTickets.read(pos, state));
        ticket.putLong("key", key.above().asLong());
        assertThrows(IllegalArgumentException.class, () -> ChunkTickets.read(pos, state));
        ticket.putLong("key", key.asLong());
        ticket.putInt("radius", 5);
        assertThrows(IllegalArgumentException.class, () -> ChunkTickets.read(pos, state));
        ticket.putInt("radius", 3);
        ticket.putInt("remaining", 301);
        assertThrows(IllegalArgumentException.class, () -> ChunkTickets.read(pos, state));
        ticket.putInt("remaining", -1);
        assertThrows(IllegalArgumentException.class, () -> ChunkTickets.read(pos, state));
        ticket.putInt("remaining", 200);
        state.getCompound("tickets").putByte("forced", (byte) 2);
        assertThrows(IllegalArgumentException.class, () -> ChunkTickets.read(pos, state));
    }
}
