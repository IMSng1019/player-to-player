package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.registry.SimulationLinks;
import imsng.player_to_player.registry.SplitRegion;
import imsng.player_to_player.registry.SimulationLinks.Endpoint;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class MachineLinksTest {
    private final ChunkKey a = new ChunkKey("minecraft:overworld", -200, 0);
    private final ChunkKey b = new ChunkKey("minecraft:the_nether", -20, 1);
    private final ChunkKey c = new ChunkKey("minecraft:overworld", 30, 50);
    private final ChunkKey d = new ChunkKey("minecraft:overworld", 120, 90);
    private final Set<ChunkKey> claimed = new HashSet<>(List.of(a, b, c, d));
    private final List<ControlMessage> reports = new ArrayList<>();
    private final List<MergeContact> proposed = new ArrayList<>();
    private final UUID self = UUID.randomUUID(), remote = UUID.randomUUID();
    private CompletableFuture<ControlMessage> response = new CompletableFuture<>();
    private final MachineLinks links = new MachineLinks(self, claimed::contains, message -> {
        reports.add(message);
        return response;
    }, (owner, contact) -> {
        assertEquals(remote, owner);
        proposed.add(contact);
    });

    private static SplitRegion range(ChunkKey key) {
        return new SplitRegion(key.dimension(), key.x()-2, key.x()+2, key.z()-2, key.z()+2);
    }

    private ControlMessage answer() {
        return answer(new SimulationLinks.Edge(a, b).contact());
    }

    private ControlMessage answer(MergeContact contact) {
        var body = new JsonObject();
        JsonArray candidates = new JsonArray();
        var row = contact.toJson();
        row.addProperty("targetGroupId", remote.toString());
        candidates.add(row);
        body.add("contacts", candidates);
        return ControlMessage.of(MessageType.SIMULATION_LINKS, body);
    }

    @Test void radioNetworksChainAcrossDimensionsAndDetachOnRetune() {
        String red = "a".repeat(64), blue = "b".repeat(64);
        var left = new Endpoint(a, red);
        var middle = new Endpoint(b, red);
        var bridge = new Endpoint(b, blue);
        var right = new Endpoint(c, blue);
        links.synchronizeNetworks(Set.of(left, middle, bridge, right), false);
        int[] parents = {0, 1, 2};
        SplitMonitor.unionDependencies(parents, List.of(range(a), range(c), range(d)), links.local());
        assertEquals(parents[0], parents[1]);
        assertNotEquals(parents[1], parents[2]);
        for (int i = 0; i <= MachineLinks.HOLD_TICKS; i++) links.tick();
        assertTrue(links.preventsSplit(List.of(range(a)), false), "休眠机器不会因没有 tick 而消失");
        links.synchronizeNetworks(Set.of(left, bridge, right), false);
        assertFalse(links.preventsSplit(List.of(range(a)), false));
        assertTrue(links.preventsSplit(List.of(range(c)), false));
        links.forget(b);
        assertFalse(links.preventsSplit(List.of(range(c)), false));
        links.synchronizeNetworks(Set.of(), true);
        assertTrue(links.local().saturated());
        links.synchronizeNetworks(Set.of(), false);
        assertEquals(SimulationLinks.EMPTY, links.local());
    }

    @Test void compatibleReportsMustReferToTheSameLiveLocalMembership() {
        String red = "c".repeat(64);
        var left = new Endpoint(a, red);
        var check = new MergeContact(b, b, a, red);
        claimed.remove(b);
        assertFalse(links.confirm(check));
        links.synchronizeNetworks(Set.of(left, new Endpoint(b, red)), false);
        assertTrue(links.confirm(check));
        assertFalse(links.confirm(check.reverseNetwork()));
        links.tick();
        assertEquals(List.of(left), SimulationLinks.decode(reports.get(0).json()).networks());
        links.synchronizeNetworks(Set.of(), false);
        links.synchronizeNetworks(Set.of(left), false);
        response.complete(answer(check));
        assertTrue(proposed.isEmpty(), "撤销前的回包不能触发重建后的网络");
        response = new CompletableFuture<>();
        for (int i = 0; i < 20; i++) links.tick();
        response.complete(answer(check));
        assertEquals(List.of(check), proposed);
        assertTrue(links.contacts(remote).isEmpty(), "同网依赖要按中心发来的双向挑战单独确认");
        claimed.add(b);
        assertFalse(links.confirm(check));
        links.close();
        assertTrue(links.local().networks().isEmpty());
    }

    @Test void unboundEndpointsDoNotKeepTheHeartbeatAlive() {
        var ack = new JsonObject();
        ack.add("contacts", new JsonArray());
        response.complete(ControlMessage.of(MessageType.SIMULATION_LINKS, ack));
        links.synchronizeNetworks(Set.of(new Endpoint(a, "c".repeat(64))), false);
        links.tick();
        links.synchronizeNetworks(Set.of(), false);
        for (int i = 0; i < 200; i++) links.tick();
        assertEquals(2, reports.size());
        assertEquals(SimulationLinks.EMPTY, SimulationLinks.decode(reports.get(1).json()));
    }

    @Test void explicitObservationExpiresSeparatelyAndCannotConfirmAnUnrelatedDigest() {
        var member = new Endpoint(a, "c".repeat(64));
        claimed.remove(b);
        links.synchronizeNetworks(Set.of(member), false);
        links.observe(member);
        links.synchronizeNetworks(Set.of(), false);
        assertEquals(List.of(member), links.local().networks());
        links.tick();
        var forged = new MergeContact(b, b, a, "d".repeat(64));
        assertFalse(links.confirm(forged));
        response.complete(answer(forged));
        assertTrue(proposed.isEmpty());
        for (int i = 0; i < MachineLinks.HOLD_TICKS; i++) links.tick();
        assertTrue(links.local().networks().isEmpty());
    }

    @Test void transitiveBridgeUnitesPlayersButLeavesIndependentRegionsAlone() {
        links.observe(a, b);
        links.observe(c, b);
        links.observe(b, a);
        int[] parents = {0, 1, 2};
        SplitMonitor.unionDependencies(parents, List.of(range(a), range(c), range(d)), links.local());
        assertEquals(parents[0], parents[1]);
        assertNotEquals(parents[1], parents[2]);
        assertTrue(links.preventsSplit(List.of(range(a)), false));
        assertFalse(links.preventsSplit(List.of(range(d)), false));
        assertTrue(links.preventsSplit(List.of(range(a), range(c), range(b)), true));
        for (int i = 0; i < MachineLinks.HOLD_TICKS; i++) links.tick();
        assertFalse(links.preventsSplit(List.of(range(a)), false));
        assertTrue(links.local().edges().isEmpty());
    }

    @Test void overflowHoldsTheWholeGroupInsteadOfUsingAPartialGraph() {
        for (int i = 0; i <= SimulationLinks.LIMIT; i++) links.observe(a, new ChunkKey(b.dimension(), i, 1));
        assertTrue(links.local().saturated());
        assertTrue(links.preventsSplit(List.of(range(d)), false));
        links.tick();
        assertEquals(SimulationLinks.LIMIT, SimulationLinks.decode(reports.get(0).json()).edges().size());
        for (int i = 0; i < MachineLinks.HOLD_TICKS; i++) links.tick();
        assertFalse(links.local().saturated());
    }

    @Test void foreignEndpointsNeedPositiveEvidenceAndRecheckNeverLoadsThem() {
        claimed.remove(b);
        links.observe(b, c);
        links.tick();
        assertTrue(reports.isEmpty(), "不接受本组并未持有的源机器");
        links.observe(a, b);
        links.tick();
        assertEquals(1, reports.size());
        assertTrue(links.contacts(remote).isEmpty());
        response.complete(answer());
        assertEquals(List.of(new SimulationLinks.Edge(a, b).contact()), proposed);
        assertEquals(proposed, links.contacts(remote));
        assertFalse(claimed.contains(b));
        claimed.add(b);
        assertTrue(links.contacts(remote).isEmpty());
        assertTrue(links.preventsSplit(List.of(range(a)), false));
        links.forget(a);
        assertFalse(links.preventsSplit(List.of(range(a)), false));
    }

    @Test void lateRepliesCannotBindToAnotherClaimOrSurviveRetirement() {
        claimed.remove(b);
        links.observe(a, b);
        links.tick();
        links.forget(a);
        links.observe(a, b);
        response.complete(answer());
        assertTrue(proposed.isEmpty());
        response = new CompletableFuture<>();
        for (int i = 0; i < 50; i++) links.tick();
        assertEquals(2, reports.size(), "同一组最多一个依赖请求等待应答");
        links.close();
        response.complete(answer());
        assertTrue(proposed.isEmpty());
        assertTrue(links.contacts(remote).isEmpty());
        assertTrue(links.local().edges().isEmpty());
    }

    @Test void oneOffLoadChecksCannotStartRemoteMerges() {
        for (int i = 0; i < 9; i++) links.sample(a, b);
        links.tick();
        assertTrue(links.local().edges().isEmpty(), "同刻重复查询只是一轮探测");
        assertTrue(reports.isEmpty());
        links.sample(a, b);
        assertTrue(links.preventsSplit(List.of(range(a)), false));
        links.tick();
        assertEquals(1, reports.size());
        links.forget(b);
        links.sample(a, b);
        assertTrue(links.local().edges().isEmpty());
    }

    @Test void repeatedObservationsRefreshLifetimeWithoutOnePacketPerTick() {
        response.complete(answer()); // 两端都在本组，即使收到迟到异组应答也不能发合并。
        for (int i = 0; i < 240; i++) {
            links.observe(a, b);
            links.tick();
        }
        assertTrue(links.preventsSplit(List.of(range(a)), false));
        assertTrue(proposed.isEmpty());
        assertTrue(reports.size() <= 13);
        // 撤销报告没有远端，真实中心对空清单返回空确认。
        var empty = new JsonObject();
        empty.add("contacts", new JsonArray());
        response = CompletableFuture.completedFuture(ControlMessage.of(MessageType.SIMULATION_LINKS, empty));
        for (int i = 0; i < MachineLinks.HOLD_TICKS + 20; i++) links.tick();
        assertTrue(SimulationLinks.decode(reports.get(reports.size()-1).json()).edges().isEmpty());
        int total = reports.size();
        for (int i = 0; i < 100; i++) links.tick();
        assertEquals(total, reports.size());
    }
}
