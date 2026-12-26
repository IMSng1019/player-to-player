package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** 分离与折返共用排空逻辑。保留已交付区块的写权，追踪尚未明确的网络结果。 */
class ChunkClaimSplitDrainTest {
    private static final UUID GROUP = UUID.randomUUID();
    private static final ChunkKey ISLAND = new ChunkKey("minecraft:overworld", 10, 20);
    private static final ChunkKey OTHER = new ChunkKey("minecraft:overworld", 200, 300);
    private static final CompletableFuture<Void> READY = CompletableFuture.completedFuture(null);

    @Test
    void ownershipOnlyCommitCannotResurrectACancelledUnpublishedClaim() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        PresyncStore.Pending publication = new PresyncStore.Pending();
        publication.prepare();
        try {
            var first = client.loadForHolder(ISLAND, READY);
            connection.reply(0, generate());
            assertTrue(first.join().isEmpty(), "无快照键仍可读取，不必等待其他区块发布");
            client.retirePendingLoad(ISLAND, first);
            assertEquals(1, connection.requests.size(), "先发释放会让稍后的继承清单复活过期占用");
            client.adoptInherited(Set.of(ISLAND));
            publication.publish(Set.of());
            assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(1).type());
            connection.reply(1, releaseAck());
            assertTrue(client.trackedKeysSnapshot().isEmpty());
        } finally {
            PresyncStore.clear();
        }
    }

    @Test
    void onlyPublishedIdleTerrainCanBeReclaimedAndReturnWaitsForItsAck() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        PresyncStore.Pending publication = new PresyncStore.Pending();
        publication.stage(ISLAND, terrain(ISLAND));
        publication.prepare();
        try {
            client.adoptInherited(Set.of(ISLAND, OTHER));
            publication.publish(Set.of(ISLAND));
            for (int i = 0; i < 200; i++) client.reclaimUnusedInherited(key -> true);
            assertTrue(connection.requests.isEmpty(), "刚交接时先等玩家重连与票据恢复");
            client.reclaimUnusedInherited(OTHER::equals);
            assertTrue(connection.requests.isEmpty(), "保留缺少耐久快照的占用和仍有 holder 的键");
            client.reclaimUnusedInherited(key -> true);
            assertEquals(1, connection.requests.size());
            assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(0).type());
            var next = client.loadForHolder(ISLAND, READY);
            assertEquals(1, connection.requests.size());
            connection.reply(0, releaseAck());
            assertEquals(MessageType.CHUNK_CLAIM_REQUEST, connection.requests.get(1).type());
            connection.reply(1, generate());
            assertTrue(client.isCurrentHolderLoad(ISLAND, next));
            assertTrue(client.deliverToHolder(ISLAND, next));
            assertFalse(client.isCurrentHolderLoad(ISLAND, next));
            assertNull(PresyncStore.take(ISLAND));
            assertTrue(client.trackedKeysSnapshot().contains(OTHER));
        } finally {
            PresyncStore.clear();
        }
    }

    @Test
    void inheritedSweepPreservesAttachedStateScheduledTicksAndBoundsRequests() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        try {
            var attached = terrain(ISLAND);
            attached.getCompound(ChunkState.KEY).putBoolean("forced", true);
            PresyncStore.put(ISLAND, attached);
            assertFalse(PresyncStore.canReleaseTerrain(ISLAND));
            var scheduled = terrain(OTHER);
            var ticks = new ListTag();
            ticks.add(new CompoundTag());
            scheduled.put("block_ticks", ticks);
            PresyncStore.put(OTHER, scheduled);
            assertFalse(PresyncStore.canReleaseTerrain(OTHER));
            var lots = new java.util.LinkedHashSet<ChunkKey>();
            for (int i = 0; i < 64; i++) {
                var key = new ChunkKey(ISLAND.dimension(), i, -1);
                PresyncStore.put(key, terrain(key));
                lots.add(key);
            }
            client.adoptInherited(lots);
            for (int i = 0; i < 201; i++) client.reclaimUnusedInherited(key -> true);
            assertEquals(4, connection.requests.size(), "每 tick 限制回收数");
            for (int i = 0; i < 32; i++) client.reclaimUnusedInherited(key -> true);
            assertEquals(16, connection.requests.size(), "释放尚未确认时不能无限提交新请求");
        } finally {
            PresyncStore.clear();
        }
    }

    @Test
    void vanillaSavedProtoCanBeReleasedOnlyWhenItsQueuesAreEmpty() {
        var proto = terrain(ISLAND);
        proto.putInt("DataVersion", 3700);
        proto.putString("Status", "minecraft:structure_starts");
        proto.put("structures", new CompoundTag());
        proto.put("CarvingMasks", new CompoundTag());
        proto.put("entities", new ListTag());
        ListTag queues = new ListTag();
        for (int i = 0; i < 24; i++) queues.add(new ListTag());
        proto.put("PostProcessing", queues);
        assertTrue(PresyncStore.isIdleTerrain(ISLAND, proto));
        proto.putString("Status", "minecraft:biomes");
        assertTrue(PresyncStore.isIdleTerrain(ISLAND, proto));
        assertFalse(PresyncStore.isIdleTerrain(OTHER, proto));
        proto.putString("Status", "mod:worldgen");
        assertFalse(PresyncStore.isIdleTerrain(ISLAND, proto));
        proto.putString("Status", "minecraft:carvers");
        proto.putInt("DataVersion", 3701);
        assertFalse(PresyncStore.isIdleTerrain(ISLAND, proto));
        proto.putInt("DataVersion", 3700);
        ListTag entities = new ListTag();
        entities.add(new CompoundTag());
        proto.put("entities", entities);
        assertFalse(PresyncStore.isIdleTerrain(ISLAND, proto), "未唤醒的世界生成实体必须保留");
        proto.put("entities", new ListTag());
        ((ListTag) queues.get(10)).add(net.minecraft.nbt.ShortTag.valueOf((short) 1));
        assertFalse(PresyncStore.isIdleTerrain(ISLAND, proto));
    }

    @Test
    void centerProofOnlyAppliesToRequestedUnreadKeysOfTheCurrentHandoff() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        client.adoptInherited(Set.of(ISLAND));
        var first = client.reviewInherited();
        client.adoptInherited(Set.of(OTHER));
        client.acceptInheritedReview(first, Set.of(ISLAND));
        for (int i = 0; i < 201; i++) client.reclaimUnusedInherited(key -> true);
        assertTrue(connection.requests.isEmpty(), "旧代回应不能跨越下一次合并");
        var review = client.reviewInherited();
        client.acceptInheritedReview(review, Set.of(ISLAND.neighbors4().get(0)));
        client.reclaimUnusedInherited(key -> true);
        assertTrue(connection.requests.isEmpty(), "不能采信不在本批询问范围内的证明");
        client.acceptInheritedReview(review, Set.of(ISLAND));
        assertNull(client.reviewInherited(), "明确答复后不应不断询问");
        client.reclaimUnusedInherited(key -> !ISLAND.equals(key));
        assertTrue(connection.requests.isEmpty(), "即使中心已确认，也不能优先释放本地仍需要的占用");
        client.reclaimUnusedInherited(key -> true);
        assertEquals(1, connection.requests.size());
        assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(0).type());
        assertEquals(ISLAND.x(), connection.requests.get(0).json().get("x").getAsInt());
        connection.reply(0, releaseAck());
        assertEquals(Set.of(OTHER), client.trackedKeysSnapshot());
    }

    @Test
    void reviewIsBoundedAndCannotTouchMaterializedOrUnconfirmedKeys() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        Set<ChunkKey> keys = new java.util.LinkedHashSet<>();
        for (int i = 0; i < 132; i++) keys.add(new ChunkKey(ISLAND.dimension(), i, -3));
        client.adoptInherited(keys);
        var review = client.reviewInherited();
        assertEquals(IdleTicketClient.REVIEW_LIMIT, review.keys().size());
        var active = review.keys().iterator().next();
        var load = client.loadForHolder(active, READY);
        connection.reply(0, generate());
        assertTrue(client.deliverToHolder(active, load));
        client.acceptInheritedReview(review, Set.of(active));
        var remaining = client.reviewInherited();
        assertEquals(4, remaining.keys().size());
        client.acceptInheritedReview(remaining, Set.of());
        assertNull(client.reviewInherited());
        for (int i = 0; i < 220; i++) client.reclaimUnusedInherited(key -> true);
        assertEquals(1, connection.requests.size(), "已交付或没有本轮证明时不得回收");
    }

    private static CompoundTag terrain(ChunkKey key) {
        CompoundTag tag = new CompoundTag();
        tag.putInt("xPos", key.x());
        tag.putInt("zPos", key.z());
        tag.putString("Status", "minecraft:full");
        tag.put(ChunkState.KEY, ChunkState.columns(null, null));
        for (String field : List.of("block_entities", "sections", "block_ticks", "fluid_ticks", "PostProcessing")) {
            tag.put(field, new ListTag());
        }
        return tag;
    }

    @Test
    void returnWaitsForLateGrantAndReliableReleaseBeforeReclaiming() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        var old = client.loadForHolder(ISLAND, READY);
        client.retirePendingLoad(ISLAND);
        assertTrue(old.isCompletedExceptionally());
        var fresh = client.loadForHolder(ISLAND, READY);
        assertEquals(1, connection.requests.size(), "折返时尚不清楚第一代是否被授予");

        connection.reply(0, granted());
        assertEquals(2, connection.requests.size());
        assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(1).type());
        assertEquals(0, connection.requests.get(1).binary().length);
        assertFalse(fresh.isDone());
        connection.reply(1, releaseAck());
        assertEquals(MessageType.CHUNK_CLAIM_REQUEST, connection.requests.get(2).type());
        connection.reply(2, generate());
        client.retirePendingLoad(ISLAND, old);
        assertTrue(fresh.join().isEmpty());
        assertTrue(client.deliverToHolder(ISLAND, fresh));
        assertFalse(client.deliverToHolder(ISLAND, fresh), "同一代不能交付两次");
        client.retirePendingLoad(ISLAND);
        assertTrue(client.isClaimed(ISLAND), "已交付区块必须由原版卸载链完成最终写回");
        assertEquals(new ChunkClaimClient.LoadStatistics(2, 0, 0, 1, 1, 1), client.loadStatistics());
    }

    @Test
    void cancellationDuringPreviousReleaseCannotReviveAfterReadyOrTouchTheOldClaim() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        var first = client.loadForHolder(ISLAND, READY);
        connection.reply(0, generate());
        assertTrue(client.deliverToHolder(ISLAND, first));
        var released = client.releaseWhenConfirmed(ISLAND, new byte[]{7});
        var waiting = client.loadForHolder(ISLAND, released);
        client.retirePendingLoad(ISLAND);
        assertTrue(waiting.isCompletedExceptionally());
        assertTrue(client.isClaimed(ISLAND));
        assertArrayEquals(new byte[]{7}, connection.requests.get(1).binary());
        connection.reply(1, releaseAck());
        assertEquals(3, connection.requests.size());
        assertEquals(MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM, connection.requests.get(2).type());
        assertTrue(client.trackedKeysSnapshot().isEmpty());
    }

    @Test
    void cancellationBeforeCommitCannotReleaseAnUnpublishedSnapshot() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        PresyncStore.Pending publication = new PresyncStore.Pending();
        publication.stage(ISLAND, new CompoundTag());
        publication.prepare();
        try {
            var first = client.loadForHolder(ISLAND, READY);
            connection.reply(0, granted());
            client.retirePendingLoad(ISLAND, first);
            assertTrue(first.isCompletedExceptionally());
            assertEquals(1, connection.requests.size(), "等待发布时既不能拿走暂存数据也不能提前释放");
            client.adoptInherited(Set.of(ISLAND));
            publication.publish(Set.of(ISLAND));
            assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(1).type());
            connection.reply(1, releaseAck());
            assertTrue(client.trackedKeysSnapshot().isEmpty());
            assertNull(PresyncStore.take(ISLAND));
        } finally {
            PresyncStore.clear();
        }
    }

    @Test
    void timeoutAndMalformedReplyDoNotProveAClaimWasDenied() {
        Connection connection = new Connection();
        List<Runnable> timers = new ArrayList<>();
        ChunkClaimClient client = client(connection, timers);
        client.loadForHolder(ISLAND, READY);
        connection.responses.get(0).completeExceptionally(new IllegalStateException("timeout"));
        client.retirePendingLoad(ISLAND);
        var returning = client.loadForHolder(ISLAND, READY);
        timers.get(0).run();
        connection.reply(1, ControlMessage.of(MessageType.CHUNK_CLAIM_RESPONSE, new JsonObject()));
        assertEquals(2, connection.requests.size(), "缺少 granted 字段不能越过围栏");
        timers.get(1).run();
        connection.reply(2, denied());
        assertEquals(4, connection.requests.size(), "权威拒绝到达后立即为新 holder 发起申请");
        connection.reply(3, generate());
        assertTrue(client.deliverToHolder(ISLAND, returning));
    }

    @Test
    void revokedFetchAndDataWaitingForUpgradeCannotBeInstalled() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        var first = client.loadForHolder(ISLAND, READY);
        connection.reply(0, granted());
        assertEquals(MessageType.CHUNK_DATA_REQUEST, connection.requests.get(1).type());
        client.retirePendingLoad(ISLAND);
        assertTrue(first.isCompletedExceptionally());
        assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(2).type());
        connection.reply(2, releaseAck());
        var next = client.loadForHolder(ISLAND, READY);
        connection.reply(4, generate());
        assertTrue(next.isDone(), "已取回权威结果，但还未执行主线程交接");
        client.retirePendingLoad(ISLAND, next);
        assertFalse(client.deliverToHolder(ISLAND, next));
        assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(5).type());
        connection.reply(5, releaseAck());
        assertTrue(client.trackedKeysSnapshot().isEmpty());
    }

    @Test
    void renewedLandingCanRecheckAnExistingConflictWithoutReissuingAnEntireClaim() {
        var connection = new Connection();
        var timers = new ArrayList<Runnable>();
        ChunkClaimClient client = client(connection, timers);
        var signals = new ArrayList<MergeContact>();
        var host = UUID.randomUUID();
        var adjacent = ISLAND.neighbors4().get(1);
        MergeTriggers.setConsumer((group, contact) -> {
            assertEquals(host, group);
            signals.add(contact);
        });
        try {
            var load = client.loadForHolder(ISLAND, READY);
            connection.reply(0, blocked(host, adjacent, false));
            long later = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            client.renewLandingContact(ISLAND, later);
            assertTrue(signals.isEmpty(), "预约拒绝不允许触发合并");
            client.wakeBlockedClaims(host);
            long before = System.nanoTime();
            connection.reply(1, blocked(host, adjacent, true));
            later = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            client.renewLandingContact(ISLAND, before);
            client.renewLandingContact(OTHER, later);
            assertEquals(1, signals.size());
            client.renewLandingContact(ISLAND, later);
            client.renewLandingContact(ISLAND, later + 500_000_000L);
            assertEquals(List.of(new MergeContact(ISLAND, adjacent), new MergeContact(ISLAND, adjacent)), signals);
            assertEquals(2, connection.requests.size(), "再次提示合并不会重复申请区块");
            assertEquals(2, timers.size(), "不新增独立定时器，只有落点需求续期才能提示");
            client.wakeBlockedClaims(host);
            client.renewLandingContact(ISLAND, later + 3_000_000_000L);
            assertEquals(2, signals.size(), "在途认领不能借用上一代拒绝");
            connection.reply(2, blocked(host, adjacent, true));
            client.retirePendingLoad(ISLAND);
            client.renewLandingContact(ISLAND, later + 6_000_000_000L);
            timers.forEach(Runnable::run);
            assertEquals(3, signals.size(), "落点取消后不能复活合并提示");
            assertTrue(load.isCompletedExceptionally());
        } finally {
            MergeTriggers.setConsumer(null);
        }
    }

    @Test
    void onlyCurrentAdjacentConflictCanTriggerAndSurviveMergeReview() {
        Connection connection = new Connection();
        List<Runnable> timers = new ArrayList<>();
        ChunkClaimClient client = client(connection, timers);
        List<MergeContact> contacts = new ArrayList<>();
        UUID blocker = UUID.randomUUID();
        ChunkKey adjacent = ISLAND.neighbors4().get(0);
        MergeTriggers.setConsumer((group, contact) -> contacts.add(contact));
        try {
            var load = client.loadForHolder(ISLAND, READY);
            connection.reply(0, blocked(blocker, adjacent, false));
            assertTrue(client.blockedBy(blocker, 1).isEmpty(), "预约拒绝仅提供定向唤醒");
            client.wakeBlockedClaims(blocker);
            connection.reply(1, blocked(GROUP, ISLAND, true));
            client.wakeBlockedClaims(null);
            connection.reply(2, blocked(blocker, OTHER, true));
            client.wakeBlockedClaims(null);
            connection.reply(3, blocked(blocker, new ChunkKey("minecraft:the_end", 10, 20), true));
            assertTrue(contacts.isEmpty());
            client.wakeBlockedClaims(null);
            connection.reply(4, blocked(blocker, adjacent, true));
            assertEquals(List.of(new MergeContact(ISLAND, adjacent)), contacts);
            assertEquals(Map.of(ISLAND, adjacent), client.blockedBy(blocker, 1));
            assertTrue(client.blockedBy(blocker, 0).isEmpty());
            client.wakeBlockedClaims(blocker);
            assertTrue(client.blockedBy(blocker, 1).isEmpty(), "已在重试时不能复用上一代拒绝");
            connection.reply(5, blocked(blocker, ISLAND, true));
            client.retirePendingLoad(ISLAND);
            assertTrue(load.isCompletedExceptionally());
            assertTrue(client.blockedBy(blocker, 1).isEmpty());
            assertTrue(client.trackedKeysSnapshot().isEmpty());
            timers.forEach(Runnable::run);
            assertEquals(6, connection.requests.size(), "已过期的定时器不得复活请求");
            assertEquals(new ChunkClaimClient.LoadStatistics(6, 2, 4, 1, 0, 0), client.loadStatistics());
        } finally {
            MergeTriggers.setConsumer(null);
        }
    }

    @Test
    void exitingAndSplittingCancelWaitersThatHaveNotSentAnyRequest() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        var ready = new CompletableFuture<Void>();
        var first = client.loadForHolder(ISLAND, ready);
        var second = client.loadForHolder(OTHER, ready);
        client.beginSplitDrain(ISLAND::equals);
        assertTrue(first.isCompletedExceptionally());
        assertFalse(second.isDone());
        assertTrue(client.isSplitDrained());
        client.stopPendingLoads();
        ready.complete(null);
        assertTrue(second.isCompletedExceptionally());
        assertTrue(connection.requests.isEmpty());
    }

    @Test
    void loadedClaimsRemainOwnedUntilTheirNormalFinalReleaseAck() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        client.claimWithRetry(ISLAND);
        connection.reply(0, granted());
        client.beginSplitDrain(ISLAND::equals);

        assertTrue(client.isClaimed(ISLAND), "分离准备不能提前忘记正在运行区块的写权限");
        assertFalse(client.isSplitDrained());
        assertTrue(client.claimWithRetry(ISLAND).isCompletedExceptionally());
        client.claimWithRetry(OTHER);
        assertEquals(2, connection.requests.size(), "另一片区域仍可正常申请");
        var released = client.releaseWhenConfirmed(ISLAND, new byte[]{1, 2});
        assertFalse(client.isSplitDrained());
        connection.reply(2, releaseAck());
        assertTrue(released.isDone());
        assertTrue(client.isSplitDrained());
        client.cancelSplitDrain();
        assertFalse(client.claimWithRetry(ISLAND).isDone(), "撤销围栏后新的holder可重新申请");
    }

    @Test
    void lateGrantIsReleasedWithoutMaterializingAndBlocksCommitUntilAck() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        var load = client.claimWithRetry(ISLAND);
        client.beginSplitDrain(ISLAND::equals);
        assertTrue(load.isCompletedExceptionally());
        assertFalse(client.isSplitDrained(), "在途claim可能已授予，不能直接宣布排空");

        connection.reply(0, granted());

        assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(1).type());
        assertEquals(0, connection.requests.get(1).binary().length, "尚未交给原版的claim不应伪造区块数据");
        assertTrue(client.isClaimed(ISLAND));
        assertFalse(client.isSplitDrained());
        connection.reply(1, releaseAck());
        assertTrue(client.isSplitDrained());
        assertFalse(client.isClaimed(ISLAND));
    }

    @Test
    void networkTimeoutBeforeDrainRetainsTombstoneUntilAuthoritativeResult() {
        Connection connection = new Connection();
        List<Runnable> timers = new ArrayList<>();
        ChunkClaimClient client = client(connection, timers);
        var load = client.claimWithRetry(ISLAND);
        connection.responses.get(0).completeExceptionally(new IllegalStateException("timeout"));
        client.beginSplitDrain(ISLAND::equals);
        assertTrue(load.isCompletedExceptionally());
        assertFalse(client.isSplitDrained(), "超时并不表示服务端没有授予");
        timers.get(0).run();
        assertEquals(2, connection.requests.size());
        connection.reply(1, denied());
        assertTrue(client.isSplitDrained());
    }

    @Test
    void deniedRetryIsCancelledWithoutASecondClaimOrMerge() {
        Connection connection = new Connection();
        List<Runnable> timers = new ArrayList<>();
        ChunkClaimClient client = client(connection, timers);
        var load = client.claimWithRetry(ISLAND);
        connection.reply(0, denied());
        client.beginSplitDrain(ISLAND::equals);
        timers.get(0).run();
        assertTrue(load.isCompletedExceptionally());
        assertTrue(client.isSplitDrained());
        assertEquals(1, connection.requests.size());
    }

    @Test
    void cancellingFenceDoesNotReuseAnUnconfirmedLateGrant() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        client.claimWithRetry(ISLAND);
        client.beginSplitDrain(ISLAND::equals);
        client.cancelSplitDrain();
        connection.reply(0, granted());
        assertTrue(client.claimWithRetry(ISLAND).isCompletedExceptionally(),
                "撤销分离不等于旧release已完成，不能让新holder复用将被释放的占用");
        assertEquals(2, connection.requests.size());
        connection.reply(1, releaseAck());
        assertFalse(client.claimWithRetry(ISLAND).isDone());
    }

    @Test
    void pendingFetchIsCancelledAndItsUnmaterializedClaimIsReliablyReleased() {
        Connection connection = new Connection();
        ChunkClaimClient client = client(connection, new ArrayList<>());
        client.claimWithRetry(ISLAND);
        connection.reply(0, granted());
        var fetch = client.fetchChunkData(ISLAND);
        assertTrue(client.trackedKeysSnapshot().contains(ISLAND));

        client.beginSplitDrain(ISLAND::equals);

        assertTrue(fetch.isCompletedExceptionally());
        assertEquals(MessageType.CHUNK_RELEASE, connection.requests.get(2).type());
        assertFalse(client.isSplitDrained());
        connection.reply(2, releaseAck());
        assertTrue(client.isSplitDrained());
    }

    private static ChunkClaimClient client(Connection connection, List<Runnable> timers) {
        return new ChunkClaimClient(connection, GROUP, 1, timers::add);
    }

    private static ControlMessage granted() {
        JsonObject json = new JsonObject();
        json.addProperty("granted", true);
        json.addProperty("hasServerData", true);
        return ControlMessage.of(MessageType.CHUNK_CLAIM_RESPONSE, json);
    }

    private static ControlMessage denied() {
        JsonObject json = new JsonObject();
        json.addProperty("granted", false);
        return ControlMessage.of(MessageType.CHUNK_CLAIM_RESPONSE, json);
    }

    private static ControlMessage generate() {
        ControlMessage message = granted();
        message.json().addProperty("hasServerData", false);
        return message;
    }

    private static ControlMessage blocked(UUID owner, ChunkKey blocker, boolean mergeable) {
        ControlMessage message = denied();
        message.json().addProperty("blockingGroup", owner.toString());
        message.json().addProperty("blockingChunk", blocker.asString());
        message.json().addProperty("mergeable", mergeable);
        return message;
    }

    private static ControlMessage releaseAck() {
        JsonObject json = new JsonObject();
        json.addProperty("released", true);
        json.addProperty("finalDataWritten", true);
        return ControlMessage.of(MessageType.CHUNK_RELEASE_ACK, json);
    }

    private static final class Connection implements ControlConnection {
        final List<ControlMessage> requests = new ArrayList<>();
        final List<CompletableFuture<ControlMessage>> responses = new ArrayList<>();
        @Override public CompletableFuture<ControlMessage> request(ControlMessage message) {
            requests.add(message);
            var response = new CompletableFuture<ControlMessage>();
            responses.add(response);
            return response;
        }
        void reply(int index, ControlMessage message) { responses.get(index).complete(message); }
        @Override public void send(ControlMessage message) { }
        @Override public SocketAddress remoteAddress() { return null; }
        @Override public UUID peerId() { return GROUP; }
        @Override public void setPeerId(UUID peerId) { }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
    }
}
