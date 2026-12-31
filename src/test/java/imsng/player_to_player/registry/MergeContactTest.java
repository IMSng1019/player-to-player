package imsng.player_to_player.registry;

import com.google.gson.JsonObject;
import imsng.player_to_player.server.GroupTable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 真实阻塞、临时预约和同名组替换均须使用实际的五格申请路径验证。 */
class MergeContactTest {
    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final ChunkRegistry registry = new ChunkRegistry(null, null);
    private final ChunkKey key = new ChunkKey("minecraft:overworld", -1, 4);
    private final MergeContact direct = new MergeContact(key, key);

    @Test
    void rejectionHasToBeAnOwnerConflictAndNotASplitReservation() {
        UUID split = UUID.randomUUID();
        assertTrue(registry.tryClaim(key, b).granted());
        assertTrue(RegistryHandlers.claimResponse(registry.tryClaim(key, a)).get("mergeable").getAsBoolean());
        assertEquals(direct, registry.currentContact(a, b, List.of(direct)));
        assertTrue(registry.reserveSplit(split, b, List.of(new SplitRegion(key.dimension(), -1, -1, 4, 4))));
        assertNull(registry.currentContact(a, b, List.of(direct)));
        JsonObject reserved = RegistryHandlers.claimResponse(registry.tryClaim(key, a));
        assertEquals(b.toString(), reserved.get("blockingGroup").getAsString());
        assertFalse(reserved.get("mergeable").getAsBoolean());
        assertTrue(registry.cancelSplit(split, b));
        assertNull(registry.currentContact(a, b, List.of(direct)));
        assertFalse(registry.tryClaim(key, a, () -> false).mergeable());
    }

    @Test
    void flightRetryKeepsContactUntilActualReleaseEvenIfOwnerReturns() {
        assertTrue(registry.tryClaim(key, b).granted());
        assertTrue(registry.tryClaim(key, a).mergeable());
        assertTrue(registry.tryClaim(key, b).granted());
        assertEquals(direct, registry.currentContact(a, b, List.of(direct)), "补发 ACK 不能取消有效的预连接");
        assertTrue(registry.release(key, b));
        assertTrue(registry.tryClaim(key, b).granted());
        assertNull(registry.currentContact(a, b, List.of(direct)), "折返后上一代冲突证据不能重用");
    }

    @Test
    void sameIdRecreatedGroupNeedsANewDenial() {
        GroupTable groups = new GroupTable();
        groups.createGroup(a);
        assertTrue(registry.tryClaim(key, b).granted());
        assertTrue(registry.tryClaim(key, a, groups.primaryAuthority(a)).mergeable());
        assertEquals(direct, registry.currentContact(a, b, List.of(direct)));
        groups.createGroup(a);
        assertNull(registry.currentContact(a, b, List.of(direct)));
        assertTrue(registry.tryClaim(key, a, groups.primaryAuthority(a)).mergeable());
        assertEquals(direct, registry.currentContact(a, b, List.of(direct)));
    }

    @Test
    void plainClaimConflictCannotBeRelabelledAsADependency() {
        assertTrue(registry.tryClaim(key, b).granted());
        assertTrue(registry.tryClaim(key, a).mergeable());
        var json = direct.toJson();
        json.addProperty("dependencyFrom", "minecraft:the_nether;12;-50");
        assertNull(registry.currentContact(a, b, List.of(MergeContact.fromRequest(json))),
                "普通拒绝记录不能给没有源区块的依赖复核背书");
        json.addProperty("dependencyFrom", "overworld;1;2");
        assertThrows(IllegalArgumentException.class, () -> MergeContact.fromRequest(json));
    }

    @Test
    void contactRequiresCorrectNeighborAndDimension() {
        ChunkKey east = key.neighbors4().get(0);
        ChunkKey west = key.neighbors4().get(1);
        assertTrue(registry.tryClaim(east, b).granted());
        assertTrue(registry.tryClaim(west, b).granted());
        assertTrue(registry.tryClaim(key, a).mergeable());
        assertNull(registry.currentContact(a, b, List.of(new MergeContact(key, west))));
        assertNotNull(registry.currentContact(a, b, List.of(new MergeContact(key, east))));
        assertThrows(IllegalArgumentException.class, () -> MergeContact.fromRequest(
                new MergeContact(key, new ChunkKey("minecraft:the_end", key.x(), key.z())).toJson()));
        assertThrows(IllegalArgumentException.class, () -> MergeContact.fromRequest(
                new MergeContact(key, new ChunkKey(key.dimension(), 0, 5)).toJson()));
    }
}
