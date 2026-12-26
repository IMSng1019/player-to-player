package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerStateUploadServiceTest {

    private static final UUID PLAYER_ID =
            UUID.fromString("9207ce8d-2b04-4fd8-a9f7-a437ce1211a0");

    @Test
    void repeatedlyChangingFirstPlayerCannotStarveTheSecondPlayer() {
        FakeConnection connection = new FakeConnection();
        for (int i = 0; i < 12; i++) connection.responses.add(success());
        Queue<Runnable> tasks = new ArrayDeque<>();
        var service = new PlayerStateUploadService(connection, tasks::add, tasks::add);
        UUID second = UUID.randomUUID();
        service.offer(PLAYER_ID, playerAt(1));
        service.offer(second, playerAt(2));
        connection.beforeReply = () -> {
            if (connection.requests < 9) service.offer(PLAYER_ID, playerAt(connection.requests + 2));
        };
        tasks.remove().run();
        assertEquals(second, connection.sent.get(1));
    }

    @Test
    void failedPlayerDoesNotBlockOthersAndItsRetryKeepsTheSequence() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException()));
        connection.responses.add(success());
        connection.responses.add(success());
        Queue<Runnable> tasks = new ArrayDeque<>(), retry = new ArrayDeque<>();
        var service = new PlayerStateUploadService(connection, tasks::add, retry::add);
        UUID second = UUID.randomUUID();
        service.offer(PLAYER_ID, playerAt(1));
        var saved = service.offerConfirmed(second, playerAt(2));
        tasks.remove().run();
        assertTrue(saved.isDone() && !saved.isCompletedExceptionally(), "另一名玩家不能跟着等待超时退避");
        retry.remove().run();
        tasks.remove().run();
        assertEquals(java.util.List.of(PLAYER_ID, second, PLAYER_ID), connection.sent);
        assertEquals(connection.sequences.get(0), connection.sequences.get(2));
    }

    @Test
    void oneSlowPlayerDoesNotBlockAnotherButTransferWaitsForAll() throws Exception {
        FakeConnection connection = new FakeConnection();
        var slow = new CompletableFuture<ControlMessage>();
        var other = new CompletableFuture<ControlMessage>();
        connection.responses.add(slow);
        connection.responses.add(other);
        connection.responses.add(success());
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var service = new PlayerStateUploadService(connection, pool, ignored -> { });
            service.offer(PLAYER_ID, playerAt(1));
            assertTrue(connection.first.await(3, java.util.concurrent.TimeUnit.SECONDS));
            var newer = service.offerConfirmed(PLAYER_ID, playerAt(2));
            var another = service.offerConfirmed(UUID.randomUUID(), playerAt(3));
            assertTrue(connection.second.await(2, java.util.concurrent.TimeUnit.SECONDS),
                    "不同玩家应能分别等待回执");
            var barrier = service.pauseForTransfer();
            other.complete(success().join());
            another.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(barrier.isDone());
            assertFalse(newer.isDone());
            slow.complete(success().join());
            barrier.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(2, connection.requests);
            service.resumeAfterAbort();
            newer.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(3, connection.requests);
        } finally {
            slow.complete(success().join());
            other.complete(success().join());
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void disconnectedWorkerRetainsPlayerWithoutResubmitting() throws Exception {
        FakeConnection connection = new FakeConnection();
        Queue<Runnable> tasks = new ArrayDeque<>();
        var service = new PlayerStateUploadService(connection, tasks::add, tasks::add);
        service.offer(PLAYER_ID, playerAt(3));
        connection.close();
        tasks.remove().run();
        service.offer(PLAYER_ID, playerAt(7));
        assertTrue(tasks.isEmpty());
        assertEquals(0, connection.requests);
        assertEquals(7, PlayerStateNbt.decodeValidated(service.latestEncoded(PLAYER_ID)).getList("Pos", 6).getDouble(0));
    }

    @Test
    void transferPausesQueuedAndNewPlayerWritesUntilAbort() throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(success());
        Queue<Runnable> tasks = new ArrayDeque<>();
        var service = new PlayerStateUploadService(connection, tasks::add, ignored -> { });
        service.offer(PLAYER_ID, playerAt(3));
        service.pauseForTransfer().join();
        tasks.remove().run();
        service.offer(PLAYER_ID, playerAt(7));
        assertEquals(0, connection.requests);
        assertTrue(tasks.isEmpty());
        service.resumeAfterAbort();
        tasks.remove().run();
        assertEquals(1, connection.requests);
        assertEquals(7, PlayerStateNbt.decodeValidated(connection.lastRequest.binary()).getList("Pos", 6).getDouble(0));
    }

    @Test
    void confirmedDuplicateIsSkippedAndChangedStateIsUploaded() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(success());
        connection.responses.add(success());
        PlayerStateUploadService service = new PlayerStateUploadService(
                connection, Runnable::run, ignored -> {
        });

        service.offer(PLAYER_ID, playerAt(1.0));
        service.offer(PLAYER_ID, playerAt(1.0));
        service.offer(PLAYER_ID, playerAt(2.0));

        assertEquals(2, connection.requests);
    }

    @Test
    void failedStateRemainsReplaceableByNewerState() throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(CompletableFuture.failedFuture(
                new java.io.IOException("offline")));
        connection.responses.add(success());
        PlayerStateUploadService service = new PlayerStateUploadService(
                connection, Runnable::run, ignored -> {
        });

        service.offer(PLAYER_ID, playerAt(1.0));
        service.offer(PLAYER_ID, playerAt(9.0));

        CompoundTag uploaded = PlayerStateNbt.decodeValidated(
                connection.lastRequest.binary());
        assertEquals(9.0, uploaded.getList("Pos", 6).getDouble(0), 0.0);
        assertEquals(2, connection.requests);
    }

    @Test
    void finalSnapshotWaitsForWorkerAndDurableAcknowledgement() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(success());
        Queue<Runnable> tasks = new ArrayDeque<>();
        PlayerStateUploadService service = new PlayerStateUploadService(connection, tasks::add, ignored -> { });
        CompletableFuture<Void> durable = service.offerConfirmed(PLAYER_ID, playerAt(9.0));
        assertFalse(durable.isDone(), "分离不能把已入队当作已经写盘确认");
        tasks.remove().run();
        assertTrue(durable.isDone());
        assertFalse(durable.isCompletedExceptionally());
    }

    @Test
    void shutdownFailsUnconfirmedFinalSnapshotAndPreventsQueuedSend() {
        FakeConnection connection = new FakeConnection();
        Queue<Runnable> tasks = new ArrayDeque<>();
        PlayerStateUploadService service = new PlayerStateUploadService(connection, tasks::add, ignored -> { });
        CompletableFuture<Void> durable = service.offerConfirmed(PLAYER_ID, playerAt(9.0));
        service.shutdown();
        tasks.remove().run();
        assertTrue(durable.isCompletedExceptionally());
        assertEquals(0, connection.requests);
    }

    @Test
    void uploadSequenceSurvivesHostInstanceReplacementAndRetry() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(CompletableFuture.failedFuture(new java.io.IOException("timeout")));
        connection.responses.add(success());
        connection.responses.add(success());
        Queue<Runnable> retry = new ArrayDeque<>();
        PlayerStateUploadService oldHost = new PlayerStateUploadService(connection, Runnable::run, retry::add);
        oldHost.offer(PLAYER_ID, playerAt(1));
        long first = imsng.player_to_player.util.JsonUtil.getLong(connection.lastRequest.json(), "uploadSequence", 0);
        assertTrue(first > 0, "每个真实上行都必须携带有效序号");
        retry.remove().run();
        assertEquals(first, imsng.player_to_player.util.JsonUtil.getLong(connection.lastRequest.json(), "uploadSequence", 0));
        oldHost.shutdown();
        PlayerStateUploadService newHost = new PlayerStateUploadService(connection, Runnable::run, ignored -> { });
        newHost.offer(PLAYER_ID, playerAt(2));
        long next = imsng.player_to_player.util.JsonUtil.getLong(connection.lastRequest.json(), "uploadSequence", 0);
        assertTrue(next > first, "同控制连接主副切换后不能从1重新编号");
    }

    @Test
    void finalReturnToConfirmedValueStillSendsBarrierAfterIntermediateTimeout() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(success());
        connection.responses.add(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("旧B仍可能在服务端队列")));
        connection.responses.add(success());
        Queue<Runnable> tasks = new ArrayDeque<>();
        PlayerStateUploadService service = new PlayerStateUploadService(connection, tasks::add, ignored -> { });
        service.offer(PLAYER_ID, playerAt(1));
        tasks.remove().run();
        service.offer(PLAYER_ID, playerAt(2));
        tasks.remove().run();
        long uncertainSequence = imsng.player_to_player.util.JsonUtil.getLong(connection.lastRequest.json(), "uploadSequence", 0);

        CompletableFuture<Void> finalAck = service.offerConfirmed(PLAYER_ID, playerAt(1));
        assertFalse(finalAck.isDone());
        tasks.remove().run();

        assertEquals(3, connection.requests, "最终A虽然等于旧confirmed，但必须用新序号挡住超时B");
        assertTrue(imsng.player_to_player.util.JsonUtil.getLong(connection.lastRequest.json(), "uploadSequence", 0) > uncertainSequence);
        assertTrue(finalAck.isDone());
        assertFalse(finalAck.isCompletedExceptionally());
    }

    @Test
    void ordinaryReturnToConfirmedValueAlsoResendsAfterIntermediateTimeout() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(success());
        connection.responses.add(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("未知写入结果")));
        connection.responses.add(success());
        PlayerStateUploadService service = new PlayerStateUploadService(connection, Runnable::run, ignored -> { });
        service.offer(PLAYER_ID, playerAt(1));
        service.offer(PLAYER_ID, playerAt(2));
        service.offer(PLAYER_ID, playerAt(1));

        assertEquals(3, connection.requests, "实时回到A也不能以旧confirmed去重");
        service.offer(PLAYER_ID, playerAt(1));
        assertEquals(3, connection.requests, "最新A收到ACK后可恢复正常去重");
    }

    private static CompletableFuture<ControlMessage> success() {
        JsonObject json = new JsonObject();
        json.addProperty("written", true);
        return CompletableFuture.completedFuture(
                ControlMessage.of(MessageType.PLAYER_DATA, json));
    }

    private static CompoundTag playerAt(double x) {
        CompoundTag tag = new CompoundTag();
        tag.putString("Dimension", "minecraft:overworld");
        ListTag pos = new ListTag();
        pos.add(DoubleTag.valueOf(x));
        pos.add(DoubleTag.valueOf(80.0));
        pos.add(DoubleTag.valueOf(2.0));
        tag.put("Pos", pos);
        return tag;
    }

    private static final class FakeConnection implements ControlConnection {
        private final Queue<CompletableFuture<ControlMessage>> responses =
                new ArrayDeque<>();
        private int requests;
        private ControlMessage lastRequest;
        private Runnable beforeReply;
        private final java.util.concurrent.CountDownLatch first = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CountDownLatch second = new java.util.concurrent.CountDownLatch(2);
        private final java.util.List<UUID> sent = new java.util.ArrayList<>();
        private final java.util.List<Long> sequences = new java.util.ArrayList<>();

        @Override
        public void send(ControlMessage message) {
        }

        @Override
        public CompletableFuture<ControlMessage> request(ControlMessage message) {
            requests++;
            lastRequest = message;
            sent.add(UUID.fromString(message.json().get("playerUuid").getAsString()));
            sequences.add(message.json().get("uploadSequence").getAsLong());
            first.countDown();
            second.countDown();
            if (beforeReply != null) beforeReply.run();
            return responses.remove();
        }

        @Override
        public SocketAddress remoteAddress() {
            return null;
        }

        @Override
        public UUID peerId() {
            return null;
        }

        @Override
        public void setPeerId(UUID peerId) {
        }

        private boolean open = true;

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }
}

