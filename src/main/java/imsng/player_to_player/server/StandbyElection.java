package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.config.GlobalConfig;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 每个在线组最多一条预备复制链路。只有主端上报能续约，副端只能领取已经批准给
 * 当前成员身份的会话号。上报间隔内成员离组再返回，即使 UUID 一样旧会话也失效。
 * 该许可仅用于只读预取，绝不下发区块写权。
 */
final class StandbyElection {
    private record Grant(UUID id, UUID member, PlayerUploadOrder source, PlayerUploadOrder target, long updated) { }
    private final Map<UUID, Grant> grants = new HashMap<>();
    private final GlobalConfig config;
    private final GroupTable groups;
    private final ComputeTable computes;

    StandbyElection(GlobalConfig config, GroupTable groups, ComputeTable computes) {
        this.config = config;
        this.groups = groups;
        this.computes = computes;
    }

    JsonObject plan(UUID reporter, RuntimeLoad load) {
        if (!config.automaticPrimaryRecovery || load == null || load.groupId() == null) return null;
        UUID group = load.groupId();
        // 锁序固定为组表 -> 本表。组变更之后不能继续下发前任主端的会话号。
        return groups.withMutationLock(() -> {
            if (!group.equals(groups.groupOf(reporter))) return null;
            synchronized (grants) {
                long now = System.nanoTime();
                Grant prior = grants.get(group);
                if (prior != null && (now - prior.updated() > TimeUnit.SECONDS.toNanos(20)
                        || groups.playerUploads(group, group) != prior.source()
                        || groups.playerUploads(group, prior.member()) != prior.target()
                        || !eligible(group, prior.member()))) {
                    grants.remove(group);
                    prior = null;
                }
                if (group.equals(reporter)) {
                    var members = groups.membersOf(group);
                    var candidates = members.stream().filter(id -> !group.equals(id) && eligible(group, id)).toList();
                    UUID elected = computes.selectRecovery(group, candidates, config.minFreeMemoryBytes,
                            config.primaryScoreMarginPercent, prior == null ? null : prior.member());
                    if (!load.replication() || elected == null) {
                        grants.remove(group);
                        return null;
                    }
                    UUID lease = prior != null && elected.equals(prior.member()) ? prior.id() : UUID.randomUUID();
                    prior = new Grant(lease, elected, groups.playerUploads(group, group),
                            groups.playerUploads(group, elected), now);
                    grants.put(group, prior);
                }
                if (prior == null || (!reporter.equals(group) && !reporter.equals(prior.member()))) return null;
                JsonObject json = new JsonObject();
                json.addProperty("source", group.toString());
                json.addProperty("backup", prior.member().toString());
                json.addProperty("lease", prior.id().toString());
                return json;
            }
        });
    }

    /** 只读监控也要复核许可、申请双方任期和负载样本是否仍然有效。 */
    RuntimeLoad.ReplicaPoint progress(UUID group) {
        return groups.withMutationLock(() -> {
            synchronized (grants) {
                var grant = grants.get(group);
                if (grant == null || System.nanoTime() - grant.updated() > TimeUnit.SECONDS.toNanos(20)
                        || groups.playerUploads(group, group) != grant.source()
                        || groups.playerUploads(group, grant.member()) != grant.target()
                        || !eligible(group, grant.member())) return null;
                var load = computes.loadOf(grant.member());
                var report = load == null ? null : load.replicaPoint();
                return report != null && grant.id().equals(report.lease()) ? report : null;
            }
        });
    }

    private boolean eligible(UUID group, UUID id) {
        RuntimeLoad load = computes.loadOf(id);
        var score = computes.get(id);
        return load != null && group.equals(load.groupId()) && load.recoveryReady() && load.replication()
                && !load.frozen() && score != null && score.meetsMemoryRequirement(config.minFreeMemoryBytes);
    }

    void forget(UUID id) {
        synchronized (grants) {
            grants.remove(id);
            grants.values().removeIf(grant -> id.equals(grant.member()));
        }
    }
}
