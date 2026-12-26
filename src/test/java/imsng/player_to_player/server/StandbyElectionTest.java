package imsng.player_to_player.server;

import imsng.player_to_player.compute.ComputeScore;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.config.GlobalConfig;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class StandbyElectionTest {
    private final GroupTable groups = new GroupTable();
    private final ComputeTable computes = new ComputeTable();
    private final GlobalConfig config = new GlobalConfig();
    private final StandbyElection election = new StandbyElection(config, groups, computes);
    private final UUID host = UUID.randomUUID(), fast = UUID.randomUUID(), slow = UUID.randomUUID();

    private RuntimeLoad update(UUID member, UUID group, int score) {
        RuntimeLoad stats = new RuntimeLoad(-1, 0, 25, 1, 0, true,
                group, !member.equals(group), false, 0, 0, true);
        computes.update(member, new ComputeScore("cpu", score, 0, "unknown", 2L << 30, 8L << 30), stats);
        return stats;
    }

    @Test
    void progressIsVisibleOnlyForTheCurrentElectedPeerAndLease() {
        groups.createGroup(host);
        groups.addSecondary(host, fast);
        var candidate = update(fast, host, 1500);
        var assigned = election.plan(host, update(host, host, 1800));
        var lease = UUID.fromString(assigned.get("lease").getAsString());
        var run = UUID.randomUUID();
        var point = new RuntimeLoad.ReplicaPoint(lease, run, 218, true);
        var sample = candidate.withPoint(point);
        assertEquals(sample, RuntimeLoad.parse(sample.toJson()));
        computes.update(fast, computes.get(fast), sample);
        assertEquals(point, election.progress(host));
        var old = candidate.withPoint(new RuntimeLoad.ReplicaPoint(UUID.randomUUID(), run, 600, true));
        computes.update(fast, computes.get(fast), old);
        assertNull(election.progress(host));
        computes.update(fast, computes.get(fast), sample);
        groups.removeClient(fast);
        groups.addSecondary(host, fast);
        assertNull(election.progress(host), "同名重进后不能保留旧许可的进度");
        var malformed = sample.toJson();
        malformed.getAsJsonObject("replicaPoint").addProperty("sequence", -9);
        assertNull(RuntimeLoad.parse(malformed).replicaPoint());
        assertEquals(candidate.rttMillis(), RuntimeLoad.parse(malformed).rttMillis());
    }

    @Test
    void onlyOneMemberAndItsPrimaryObtainTheSameLiveRoute() {
        groups.createGroup(host);
        groups.addSecondary(host, fast);
        groups.addSecondary(host, slow);
        var a = update(fast, host, 1500);
        var b = update(slow, host, 1000);
        assertNull(election.plan(fast, a));
        var plan = election.plan(host, update(host, host, 2000));
        assertEquals(fast.toString(), plan.get("backup").getAsString());
        assertEquals(plan, election.plan(fast, a));
        assertNull(election.plan(slow, b));
        assertNull(election.plan(UUID.randomUUID(), a));
        // 更换组归属，即使进入原本同名组也必须重新得到中心许可。
        groups.removeClient(fast);
        groups.addSecondary(host, fast);
        assertNull(election.plan(fast, a));
        assertNotEquals(plan, election.plan(host, update(host, host, 2000)));
        election.forget(fast);
        assertNull(election.plan(fast, a));
        config.automaticPrimaryRecovery = false;
        assertNull(election.plan(host, update(host, host, 2000)));
    }

    @Test
    void prewarmedMemberGetsTheSingleReplicaWhenRawScoresAreClose() {
        groups.createGroup(host);
        groups.addSecondary(host, fast);
        groups.addSecondary(host, slow);
        var cold = new RuntimeLoad(-1, 0, 25, 1, 0, false, host, true, false, 0, 0, true);
        computes.update(fast, new ComputeScore("cpu", 1100, 0, "unknown", 2L << 30, 8L << 30), cold);
        update(slow, host, 1000);
        var plan = election.plan(host, update(host, host, 2000));
        assertEquals(slow.toString(), plan.get("backup").getAsString());
        // 明显更强的机器可以抢占，不能因为另一端预热就放弃显著的算力差距。
        computes.update(fast, new ComputeScore("cpu", 1200, 0, "unknown", 2L << 30, 8L << 30), cold);
        assertEquals(fast.toString(), election.plan(host, update(host, host, 2000)).get("backup").getAsString());
    }

    @Test
    void ineligibleOrStaleCandidateIsNeverSelectedByRelaxingMemory() {
        groups.createGroup(host);
        groups.addSecondary(host, fast);
        update(fast, host, 1000);
        config.minFreeMemoryBytes = 4L << 30;
        assertNull(election.plan(host, update(host, host, 1500)));
        config.minFreeMemoryBytes = 1;
        assertNotNull(election.plan(host, update(host, host, 1500)));
        update(fast, UUID.randomUUID(), 1000);
        assertNull(election.plan(host, update(host, host, 1500)));
        assertNull(election.plan(fast, update(fast, host, 1000)));
    }
}
