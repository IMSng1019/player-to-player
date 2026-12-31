package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkClaimClientReleaseTest {
    @Test
    void splitBurstIsBoundedAndUnconfirmedReceiptsCannotHoldReleaseBarrier() {
        var releases = new ArrayDeque<CompletableFuture<ControlMessage>>();
        var receipts = new ArrayDeque<CompletableFuture<ControlMessage>>();
        FakeConnection connection = new FakeConnection() {
            @Override public CompletableFuture<ControlMessage> request(ControlMessage message) {
                var reply = new CompletableFuture<ControlMessage>();
                (message.type() == MessageType.CHUNK_RELEASE ? releases : receipts).add(reply);
                return reply;
            }
        };
        var client = new ChunkClaimClient(connection, GROUP_ID, 1);
        var keys = java.util.stream.IntStream.range(0, 1000)
                .mapToObj(i -> new ChunkKey(KEY.dimension(), i, 0)).toList();
        client.adoptInherited(java.util.Set.copyOf(keys));
        var barriers = keys.stream().map(key -> client.releaseWhenConfirmed(key, null)).toList();
        assertTrue(releases.size() <= 64, "单次分离不应把整组释放请求塞进控制连接");
        assertTrue(barriers.stream().noneMatch(CompletableFuture::isDone));
        var ack = releaseAck(true, false).join();
        for (int i = 0; i < keys.size(); i++) {
            releases.remove().complete(ack);
            assertTrue(barriers.get(i).isDone());
            assertTrue(releases.size() <= 64 && receipts.size() <= 16);
        }
        assertTrue(barriers.stream().noneMatch(CompletableFuture::isCompletedExceptionally));
        client.shutdown();
        while (!receipts.isEmpty()) receipts.remove().complete(receiptConfirmationAck(true).join());
        assertTrue(releases.isEmpty());
    }

    @Test
    void retirementCancelsQueuedReleasesAndLateAcknowledgementsCannotRestartThem() {
        var replies = new ArrayList<CompletableFuture<ControlMessage>>();
        FakeConnection connection = new FakeConnection() {
            @Override public CompletableFuture<ControlMessage> request(ControlMessage message) {
                var reply = new CompletableFuture<ControlMessage>();
                replies.add(reply);
                return reply;
            }
        };
        var client = new ChunkClaimClient(connection, GROUP_ID, 1);
        var keys = java.util.stream.IntStream.range(0, 128)
                .mapToObj(i -> new ChunkKey(KEY.dimension(), i, 0)).toList();
        client.adoptInherited(java.util.Set.copyOf(keys));
        var barriers = keys.stream().map(key -> client.releaseWhenConfirmed(key, null)).toList();
        assertTrue(replies.size() <= 64);
        client.forgetAllLocal();
        assertTrue(barriers.stream().allMatch(CompletableFuture::isCompletedExceptionally));
        int before = replies.size();
        List.copyOf(replies).forEach(f -> f.complete(releaseAck(true, false).join()));
        assertEquals(before, replies.size());
    }

    private static final UUID GROUP_ID =
            UUID.fromString("9207ce8d-2b04-4fd8-a9f7-a437ce1211a0");
    private static final ChunkKey KEY =
            new ChunkKey("minecraft:overworld", -7, 0);

    @Test
    void pendingReleaseCannotPutOldSavesIntoAnotherColumnsBatch() throws Exception {
        // 模拟卸载先被中心执行，正回执还在路上，IO 线程此时才从普通存盘队列取数。
        var releaseAck = new CompletableFuture<ControlMessage>();
        var claimsConnection = new FakeConnection();
        claimsConnection.responses.add(claimResponse(true));
        claimsConnection.responses.add(releaseAck);
        var claims = new ChunkClaimClient(claimsConnection, GROUP_ID, 1);
        claims.claimWithRetry(KEY).join();

        var other = new ChunkKey(KEY.dimension(), KEY.x() + 1, KEY.z());
        var sends = new ArrayList<ControlMessage>();
        var realtime = new FakeConnection() {
            @Override public CompletableFuture<ControlMessage> request(ControlMessage message) {
                sends.add(message);
                var reply = new JsonObject();
                reply.addProperty("written", true);
                return CompletableFuture.completedFuture(ControlMessage.of(message.type(), reply));
            }
        };
        var work = new ArrayDeque<Runnable>();
        var uploads = new ChunkUploadService(realtime, GROUP_ID, work::add, work::add, key -> true);
        var unloads = new ChunkPreUnloadService(claims, uploads);
        var old = new CompoundTag();
        old.putInt("stock", 12);
        var last = old.copy();
        last.putInt("stock", 21);
        uploads.enqueue(KEY, old);
        uploads.enqueue(other, old);
        var barrier = unloads.begin(KEY, false, () -> CompletableFuture.completedFuture(last));
        assertTrue(claimsConnection.awaitRequests(2));
        assertEquals(MessageType.CHUNK_RELEASE, claimsConnection.requests.get(1).type());
        assertTrue(claimsConnection.requests.get(1).binary().length > 0);
        work.remove().run();
        assertEquals(1, sends.size());
        assertEquals(MessageType.CHUNK_DATA_UPLOAD, sends.get(0).type(),
                "释放已发出，不能再混入同坐标旧快照导致其他列也被拒绝");
        assertEquals(other.x(), sends.get(0).json().get("x").getAsInt());
        assertFalse(barrier.isDone());
        assertEquals(last, unloads.snapshotForTransfer(KEY));
        assertTrue(uploads.hasUnacknowledged(KEY), "正式释放确认前仍要保留本地依据");

        releaseAck.complete(releaseAck(true, true).join());
        barrier.get(5, TimeUnit.SECONDS);
        assertFalse(uploads.hasUnacknowledged(KEY));
        assertFalse(claims.isClaimed(KEY));
        assertTrue(work.isEmpty());
    }

    @Test
    void claimWithoutServerDataRequiresInitialWriteUntilServerDataIsKnown() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(false));
        ChunkClaimClient client = new ChunkClaimClient(connection, GROUP_ID, 1);

        client.claimWithRetry(KEY).join();

        assertTrue(client.requiresInitialWrite(KEY));
        client.markServerDataKnown(KEY);
        assertFalse(client.requiresInitialWrite(KEY));
    }

    @Test
    void claimWithServerDataDoesNotRequireInitialWrite() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(true));
        ChunkClaimClient client = new ChunkClaimClient(connection, GROUP_ID, 1);

        client.claimWithRetry(KEY).join();

        assertFalse(client.requiresInitialWrite(KEY));
    }

    @Test
    void lateServerDataAcknowledgementDoesNotRecreateForgottenState() {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(false));
        ChunkClaimClient client = new ChunkClaimClient(connection, GROUP_ID, 1);
        client.claimWithRetry(KEY).join();

        client.forgetLocal(KEY);
        client.markServerDataKnown(KEY);

        assertFalse(client.requiresInitialWrite(KEY));
        assertFalse(client.isClaimed(KEY));
    }

    @Test
    void releaseRetriesEveryNonSuccessResponseAndKeepsClaimUntilPositiveAck()
            throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(false));
        connection.responses.add(CompletableFuture.failedFuture(
                new java.io.IOException("offline")));
        connection.responses.add(CompletableFuture.completedFuture(null));
        connection.responses.add(CompletableFuture.completedFuture(
                ControlMessage.of(MessageType.CHUNK_CLAIM_RESPONSE)));
        connection.responses.add(releaseAck(false, false));
        connection.responses.add(releaseAck(true, true));
        AtomicReference<Runnable> retry = new AtomicReference<>();
        ChunkClaimClient client = new ChunkClaimClient(
                connection, GROUP_ID, 1, retry::set);
        client.claimWithRetry(KEY).join();

        CompletableFuture<Void> released = client.releaseWhenConfirmed(KEY, new byte[]{1, 2});
        for (int failedAttempt = 0; failedAttempt < 4; failedAttempt++) {
            assertTrue(connection.awaitRequests(failedAttempt + 2));
            assertTrue(client.isClaimed(KEY), "正 ACK 前不能摘除 claimed");
            Runnable next = awaitRetry(retry);
            retry.set(null);
            next.run();
        }
        assertTrue(connection.awaitRequests(6));
        released.join();

        assertFalse(client.isClaimed(KEY));
        assertFalse(client.requiresInitialWrite(KEY));
        List<String> releaseIds = connection.requests.stream()
                .filter(request -> request.type() == MessageType.CHUNK_RELEASE)
                .map(request -> request.json().get("releaseId").getAsString())
                .toList();
        assertEquals(5, releaseIds.size());
        assertEquals(1, releaseIds.stream().distinct().count(),
                "同一释放操作的所有网络重试必须复用稳定 releaseId");
        UUID.fromString(releaseIds.get(0));
    }

    @Test
    void nonEmptyReleaseRequiresFinalDataWrittenInAdditionToReleased() throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(true));
        connection.responses.add(releaseAck(true, false));
        connection.responses.add(releaseAck(true, true));
        AtomicReference<Runnable> retry = new AtomicReference<>();
        ChunkClaimClient client = new ChunkClaimClient(
                connection, GROUP_ID, 1, retry::set);
        client.claimWithRetry(KEY).join();

        CompletableFuture<Void> released = client.releaseWhenConfirmed(KEY, new byte[]{7});
        assertTrue(connection.awaitRequests(2));
        assertTrue(client.isClaimed(KEY));
        awaitRetry(retry).run();
        assertTrue(connection.awaitRequests(3));
        released.join();
        assertFalse(client.isClaimed(KEY));
    }

    @Test
    void emptyReleaseOnlyRequiresReleasedFlag() throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(true));
        connection.responses.add(releaseAck(true, false));
        ChunkClaimClient client = new ChunkClaimClient(
                connection, GROUP_ID, 1, ignored -> {
                });
        client.claimWithRetry(KEY).join();

        client.releaseWhenConfirmed(KEY, null).join();

        assertFalse(client.isClaimed(KEY));
    }

    @Test
    void receiptConfirmationRetriesInBackgroundWithoutBlockingLocalUnload()
            throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(true));
        connection.responses.add(releaseAck(true, false));
        connection.responses.add(CompletableFuture.failedFuture(
                new java.io.IOException("confirmation lost")));
        connection.responses.add(receiptConfirmationAck(true));
        AtomicReference<Runnable> retry = new AtomicReference<>();
        ChunkClaimClient client = new ChunkClaimClient(
                connection, GROUP_ID, 1, retry::set);
        client.claimWithRetry(KEY).join();

        client.releaseWhenConfirmed(KEY, null).join();

        assertFalse(client.isClaimed(KEY),
                "正释放 ACK 已足够允许本地区块卸载，回执回收不得增加一个 RTT 屏障");
        assertTrue(connection.awaitRequests(3));
        ControlMessage release = connection.requests.get(1);
        ControlMessage firstConfirmation = connection.requests.get(2);
        assertEquals(MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM,
                firstConfirmation.type());
        assertEquals(release.json().get("releaseId").getAsString(),
                firstConfirmation.json().get("releaseId").getAsString());

        Runnable next = awaitRetry(retry);
        retry.set(null);
        next.run();
        assertTrue(connection.awaitRequests(4));
        assertEquals(MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM,
                connection.requests.get(3).type());
    }

    @Test
    void confirmationSchedulerFailureCannotReclosePositiveReleaseBarrier()
            throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(true));
        connection.responses.add(releaseAck(true, false));
        connection.throwOnConfirmationRequest = true;
        ChunkClaimClient client = new ChunkClaimClient(
                connection, GROUP_ID, 1,
                ignored -> {
                    throw new java.util.concurrent.RejectedExecutionException(
                            "scheduler stopped");
                });
        client.claimWithRetry(KEY).join();

        client.releaseWhenConfirmed(KEY, null).get(5, TimeUnit.SECONDS);

        assertFalse(client.isClaimed(KEY));
    }

    @Test
    void definitiveMissingResponseInvalidatesTheOptimisticBaseline() throws Exception {
        FakeConnection connection = new FakeConnection();
        connection.responses.add(claimResponse(true));
        JsonObject missing = new JsonObject();
        missing.addProperty("exists", false);
        connection.responses.add(CompletableFuture.completedFuture(
                ControlMessage.of(MessageType.CHUNK_DATA, missing)));
        ChunkClaimClient client = new ChunkClaimClient(connection, GROUP_ID, 1, ignored -> {});
        client.claimWithRetry(KEY).join();
        assertTrue(client.fetchChunkData(KEY).get(5, TimeUnit.SECONDS).isEmpty());
        assertTrue(client.requiresInitialWrite(KEY));
    }

    private static CompletableFuture<ControlMessage> releaseAck(
            boolean released, boolean finalDataWritten) {
        JsonObject json = new JsonObject();
        json.addProperty("released", released);
        json.addProperty("finalDataWritten", finalDataWritten);
        return CompletableFuture.completedFuture(
                ControlMessage.of(MessageType.CHUNK_RELEASE_ACK, json));
    }

    private static CompletableFuture<ControlMessage> receiptConfirmationAck(
            boolean accepted) {
        JsonObject json = new JsonObject();
        json.addProperty("accepted", accepted);
        return CompletableFuture.completedFuture(ControlMessage.of(
                MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM, json));
    }

    private static Runnable awaitRetry(AtomicReference<Runnable> retry) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (retry.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        Runnable task = retry.get();
        assertNotNull(task, "失败释放必须安排下一次重试");
        return task;
    }

    private static CompletableFuture<ControlMessage> claimResponse(boolean hasServerData) {
        JsonObject json = new JsonObject();
        json.addProperty("granted", true);
        json.addProperty("hasServerData", hasServerData);
        return CompletableFuture.completedFuture(
                ControlMessage.of(MessageType.CHUNK_CLAIM_RESPONSE, json));
    }

    private static class FakeConnection implements ControlConnection {
        private final Queue<CompletableFuture<ControlMessage>> responses =
                new ArrayDeque<>();
        private final List<ControlMessage> requests = new ArrayList<>();
        private boolean throwOnConfirmationRequest;

        @Override
        public void send(ControlMessage message) {
        }

        @Override
        public CompletableFuture<ControlMessage> request(ControlMessage message) {
            // ControlConnection 的真实实现总是在收到网络应答后异步完成。这里也强制异步，
            // 避免已完成 future 在 claimWithRetry 的 computeIfAbsent 内同步回调。
            synchronized (this) {
                requests.add(message);
                notifyAll();
            }
            if (message.type() == MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM
                    && throwOnConfirmationRequest) {
                throw new IllegalStateException("confirmation send rejected");
            }
            if (message.type() == MessageType.CHUNK_RELEASE_RECEIPT_CONFIRM
                    && responses.isEmpty()) {
                return receiptConfirmationAck(true);
            }
            return responses.remove().thenApplyAsync(
                    response -> response,
                    CompletableFuture.delayedExecutor(10, TimeUnit.MILLISECONDS));
        }

        private synchronized boolean awaitRequests(int expected) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (requests.size() < expected) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            return true;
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

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
        }
    }
}
