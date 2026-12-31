package imsng.player_to_player.registry;

import com.google.gson.JsonArray;
import imsng.player_to_player.server.GroupTable;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SimulationLinksTest {
    private final UUID a = UUID.randomUUID(), b = UUID.randomUUID();
    private final ChunkRegistry registry = new ChunkRegistry(null, null);
    private final ChunkKey source = new ChunkKey("minecraft:overworld", -102, 6);
    private final ChunkKey target = new ChunkKey("test:moon/deep", 34, -102);
    private final SimulationLinks.Edge edge = new SimulationLinks.Edge(source, target);
    private final SimulationLinks report = new SimulationLinks(List.of(edge), false);
    private final SplitRegion region = new SplitRegion(target.dimension(), 32, 36, -104, -100);

    @Test void linkDoesNotLoadTerrainOrCreateWriteAccess() {
        assertTrue(registry.tryClaim(source, a).granted());
        assertTrue(registry.observeDependencies(a, report, () -> true).isEmpty());
        assertNull(registry.ownerOf(target));
        assertTrue(registry.tryClaim(target, b).granted());
        assertTrue(registry.observeDependencies(b, report, () -> true).isEmpty());
        assertNull(contact());
        var candidates = registry.observeDependencies(a, report, () -> true);
        assertEquals(edge.contact(), candidates.get(b));
        assertEquals(edge.contact(), contact());
        assertNull(registry.currentContact(a, b, List.of(new MergeContact(target, target))));
        assertNull(registry.currentContact(a, b, List.of(new MergeContact(target, target, target.neighbors4().get(0)))));
        assertFalse(registry.uploadAuthority(a).test(target));
        registry.observeDependencies(a, SimulationLinks.EMPTY, () -> true);
        assertNull(contact());
    }

    @Test void replacedGroupsAndReacquiredCoordinatesMustBeObservedAgain() {
        var groups = new GroupTable();
        groups.createGroup(a);
        registry.tryClaim(source, a);
        registry.tryClaim(target, b);
        registry.observeDependencies(a, report, groups.primaryAuthority(a));
        assertNotNull(contact());
        groups.createGroup(a);
        assertNull(contact());
        for (var key : List.of(source, target)) {
            registry.observeDependencies(a, report, groups.primaryAuthority(a));
            assertNotNull(contact());
            var owner = registry.ownerOf(key);
            assertTrue(registry.release(key, owner));
            assertTrue(registry.tryClaim(key, owner).granted());
            assertNull(contact(), "同名组的下一次占用不得继承旧合并证据");
        }
        assertThrows(IllegalStateException.class, () -> registry.observeDependencies(a, report, () -> false));
        registry.observeDependencies(a, report, groups.primaryAuthority(a));
        assertTrue(registry.reserveSplit(UUID.randomUUID(), b, List.of(region)));
        assertNull(contact());
    }

    @Test void observationsExpireAndCannotBeRevivedByAnotherReport() {
        var claims = new HashMap<ChunkKey, ChunkRegistry.ClaimInfo>();
        claims.put(source, new ChunkRegistry.ClaimInfo(a, 1));
        claims.put(target, new ChunkRegistry.ClaimInfo(b, 1));
        var data = new DependencyEvidence();
        data.update(a, report, () -> true, claims, 1);
        assertTrue(data.verifies(a, b, edge.contact(), claims, DependencyEvidence.TTL_NANOS));
        data.update(b, SimulationLinks.EMPTY, () -> true, claims, DependencyEvidence.TTL_NANOS + 1);
        assertFalse(data.verifies(a, b, edge.contact(), claims, DependencyEvidence.TTL_NANOS + 1));
    }

    @Test void splitCannotCutLiveLinksOrUseReloadToHideTheBoundary() {
        registry.tryClaim(source, a);
        registry.tryClaim(target, a);
        assertTrue(registry.observeDependencies(a, report, () -> true).isEmpty());
        UUID tx = UUID.randomUUID();
        assertFalse(registry.reserveSplit(tx, a, List.of(region)));
        var other = new SplitRegion(source.dimension(), -105, -100, 4, 7);
        assertFalse(registry.reserveSplit(tx, a, List.of(region, other), true));
        assertTrue(registry.reserveSplit(tx, a, List.of(region, other)), "整条网络可以一同迁移");
        registry.cancelSplit(tx, a);
        registry.observeDependencies(a, new SimulationLinks(List.of(), true), () -> true);
        assertFalse(registry.reserveSplit(tx, a, List.of(other)), "超额时必须等待完整观察");
        registry.observeDependencies(a, SimulationLinks.EMPTY, () -> true);
        assertTrue(registry.reserveSplit(tx, a, List.of(region)));
    }

    @Test void newLinkDuringDrainLatchesCancellationUntilANewReservation() {
        registry.tryClaim(source, a);
        registry.tryClaim(target, a);
        UUID tx = UUID.randomUUID();
        assertTrue(registry.reserveSplit(tx, a, List.of(region)));
        registry.observeDependencies(a, report, () -> true);
        assertTrue(registry.release(target, a));
        registry.observeDependencies(a, SimulationLinks.EMPTY, () -> true);
        var committed = new AtomicBoolean();
        assertFalse(registry.finishSplit(tx, a, () -> committed.set(true)));
        assertFalse(committed.get());
        assertTrue(registry.cancelSplit(tx, a));
        var retry = UUID.randomUUID();
        assertTrue(registry.reserveSplit(retry, a, List.of(region)));
        assertTrue(registry.finishSplit(retry, a, () -> committed.set(true)));
        assertTrue(committed.get());
    }

    private static SimulationLinks membership(ChunkKey key, String name) {
        return new SimulationLinks(List.of(), false, List.of(new SimulationLinks.Endpoint(key, name)));
    }

    @Test void matchingRequiresTwoOwnersAndExactChannelIncludingOnRecheck() {
        registry.tryClaim(source, a);
        registry.tryClaim(target, b);
        String first = "a".repeat(64), second = "b".repeat(64);
        var reportA = membership(source, first);
        var reportB = membership(target, first);
        assertTrue(registry.observeDependencies(a, reportA, () -> true).isEmpty());
        assertTrue(registry.observeDependencies(a, reportB, () -> true).isEmpty(), "不能代报别人的端点");
        assertTrue(registry.observeDependencies(b, reportB, () -> true).isEmpty());
        assertTrue(registry.observeDependencies(a, membership(source, second), () -> true).isEmpty());
        var active = new AtomicBoolean(true);
        var candidate = registry.observeDependencies(a, reportA, active::get).get(b);
        assertEquals(new MergeContact(target, target, source, first), candidate);
        assertEquals(candidate, MergeContact.fromRequest(candidate.toJson()));
        assertEquals(candidate, registry.currentContact(a, b, List.of(candidate)));
        assertEquals(candidate.reverseNetwork(), registry.currentContact(b, a, List.of(candidate.reverseNetwork())));
        assertNull(registry.currentContact(a, b, List.of(edge.contact())), "共享网络不能冒充直接访问");
        assertFalse(registry.uploadAuthority(a).test(target));
        assertTrue(registry.release(target, b));
        registry.tryClaim(target, b);
        assertNull(registry.currentContact(a, b, List.of(candidate)));
        assertTrue(registry.observeDependencies(a, reportA, active::get).isEmpty());
        assertEquals(candidate.reverseNetwork(), registry.observeDependencies(b, reportB, () -> true).get(a));
        active.set(false);
        assertNull(registry.currentContact(a, b, List.of(candidate)));
        assertTrue(registry.observeDependencies(b, reportB, () -> true).isEmpty());
    }

    @Test void wirelessPartitionsAreCheckedAfterTheOriginalRepresentativeLeaves() {
        var third = new ChunkKey("test:third", 1, 3);
        for (var key : List.of(source, target, third)) registry.tryClaim(key, a);
        var members = List.of(source, target, third).stream()
                .map(key -> new SimulationLinks.Endpoint(key, "d".repeat(64))).toList();
        var wireless = new SimulationLinks(List.of(), false, members);
        assertEquals(2, wireless.connections().size());
        registry.observeDependencies(a, wireless, () -> true);
        assertTrue(registry.release(source, a));
        assertFalse(registry.reserveSplit(UUID.randomUUID(), a, List.of(region)));
        registry.observeDependencies(a, membership(third, "d".repeat(64)), () -> true);
        var split = UUID.randomUUID();
        assertTrue(registry.reserveSplit(split, a, List.of(region)));
        registry.observeDependencies(a, wireless, () -> true);
        registry.release(target, a);
        registry.observeDependencies(a, SimulationLinks.EMPTY, () -> true);
        assertFalse(registry.finishSplit(split, a, () -> fail("排空中重接，不能提交")));
        assertTrue(registry.cancelSplit(split, a));
    }

    @Test void namedReportsCannotMasqueradeAsOrdinaryLinksOrBeSilentlyDropped() {
        var json = report.encode();
        var rows = new JsonArray();
        var member = new JsonArray();
        member.add(source.asString());
        member.add("a".repeat(64));
        rows.add(member);
        json.add("networks", rows);
        assertEquals(json, SimulationLinks.decode(json).encode(), "网络成员必须随完整快照往返");
        rows.add(member);
        assertThrows(IllegalArgumentException.class, () -> SimulationLinks.decode(json));
        rows.remove(1);
        member.remove(1);
        member.add("raw-network-name");
        assertThrows(IllegalArgumentException.class, () -> SimulationLinks.decode(json));
        var fake = new MergeContact(target, target).toJson();
        fake.addProperty("network", "a".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> MergeContact.fromRequest(fake));
    }

    @Test void invalidWireFormsFailBeforeProcessingAnyObservation() {
        assertEquals(report, SimulationLinks.decode(report.encode()));
        assertEquals(edge.contact(), MergeContact.fromRequest(edge.contact().toJson()));
        for (String bad : List.of("overworld;12;-3", "test:moon;+12;-3", "test:moon;4294967296;1",
                "test:moon;1;x", "test:moon;0.0;0", "test::moon;1;0", source.asString())) {
            var json = report.encode();
            var row = json.getAsJsonArray("links").get(0).getAsJsonArray();
            row.remove(1);
            row.add(bad);
            assertThrows(IllegalArgumentException.class, () -> SimulationLinks.decode(json));
        }
        var many = report.encode();
        JsonArray rows = many.getAsJsonArray("links");
        rows.add(rows.get(0));
        assertThrows(IllegalArgumentException.class, () -> SimulationLinks.decode(many));
        while (rows.size() <= SimulationLinks.LIMIT) rows.add(rows.get(0));
        assertThrows(IllegalArgumentException.class, () -> SimulationLinks.decode(many));
    }

    private MergeContact contact() {
        return registry.currentContact(a, b, List.of(edge.contact()));
    }
}
