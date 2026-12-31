package imsng.player_to_player.group;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.registry.SimulationLinks;
import imsng.player_to_player.registry.SplitRegion;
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
        var body = new JsonObject();
        JsonArray candidates = new JsonArray();
        var row = new SimulationLinks.Edge(a, b).contact().toJson();
        row.addProperty("targetGroupId", remote.toString());
        candidates.add(row);
        body.add("contacts", candidates);
        return ControlMessage.of(MessageType.SIMULATION_LINKS, body);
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
