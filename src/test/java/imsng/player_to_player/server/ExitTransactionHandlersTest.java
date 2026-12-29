package imsng.player_to_player.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.group.ExitPayloadProtocol;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageHandler;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExitTransactionHandlersTest {

    @TempDir
    Path temporary;

    private static final UUID SHUTDOWN_ID =
            UUID.fromString("c768829c-9160-43c7-a4fd-ecc2290936f4");
    private static final UUID CLIENT_ID =
            UUID.fromString("9207ce8d-2b04-4fd8-a9f7-a437ce1211a0");
    private static final ChunkKey CHUNK =
            new ChunkKey("minecraft:overworld", -7, 0);
    private static final ChunkKey CLEAN =
            new ChunkKey("minecraft:overworld", -6, 0);

    @Test
    void abandonedExitsReturnFragmentBudgetImmediately() throws Exception {
        var ledger = new ExitTransactionLedger(new InMemoryPersistence());
        var handlers = new ExitTransactionHandlers(ledger, (peer, requested) -> requested, ignored -> { },
                (player, data) -> true, new NoopChunkSink(), ignored -> { }, Runnable::run);
        var registry = new FakeRegistry();
        handlers.register(registry);
        var connection = new FakeConnection(CLIENT_ID);
        for (int i = 0; i < 6; i++) {
            UUID shutdown = UUID.randomUUID();
            var manifest = new ExitManifest(shutdown, CLIENT_ID, CLIENT_ID, Set.of(CLIENT_ID), Set.of(CHUNK));
            assertTrue(ledger.begin(CLIENT_ID, manifest).accepted());
            // 每次只发一片就丢失旧进程。正常重进已明确放弃旧事务，不应继续占用重组预算。
            registry.handle(connection, firstExitFragment(shutdown, (i & 1) == 0));
            assertTrue(connection.last().json().get("accepted").getAsBoolean(), "第 " + (i + 1) + " 次退出");
            assertFalse(connection.last().json().get("written").getAsBoolean());
            assertEquals(1, handlers.abandonPendingForRejoin(CLIENT_ID));
        }
    }

    @Test
    void lateFragmentsCannotReopenATerminalExit() throws Exception {
        var ledger = new ExitTransactionLedger(new InMemoryPersistence());
        var handlers = new ExitTransactionHandlers(ledger, (peer, requested) -> requested, ignored -> { },
                (player, data) -> true, new NoopChunkSink(), ignored -> { }, Runnable::run);
        var registry = new FakeRegistry();
        handlers.register(registry);
        var connection = new FakeConnection(CLIENT_ID);
        assertTrue(ledger.begin(CLIENT_ID, manifest()).accepted());
        assertEquals(1, handlers.abandonPendingForRejoin(CLIENT_ID));
        for (boolean player : List.of(true, false)) {
            registry.handle(connection, firstExitFragment(SHUTDOWN_ID, player));
            assertFalse(connection.last().json().get("accepted").getAsBoolean());
            assertFalse(connection.last().json().get("written").getAsBoolean());
        }
    }

    @Test
    void cancellingOneExitKeepsAnotherClientsFragmentsAvailableForReconnect() throws Exception {
        var ledger = new ExitTransactionLedger(new InMemoryPersistence());
        var saved = new AtomicReference<byte[]>();
        var handlers = new ExitTransactionHandlers(ledger, (peer, requested) -> requested, ignored -> { },
                (player, data) -> { saved.set(data); return true; }, new NoopChunkSink(), ignored -> { }, Runnable::run);
        var registry = new FakeRegistry();
        handlers.register(registry);
        UUID other = UUID.randomUUID();
        UUID transaction = UUID.randomUUID();
        assertTrue(ledger.begin(CLIENT_ID, manifest()).accepted());
        assertTrue(ledger.begin(other, new ExitManifest(transaction, other, other, Set.of(other), Set.of())).accepted());
        registry.handle(new FakeConnection(CLIENT_ID), firstExitFragment(SHUTDOWN_ID, false));

        // 另一组恰好跨过单片上限。第一片和尾片通过两条同身份连接送达，中间清理前一组。
        byte[] bytes = new byte[ExitPayloadProtocol.FRAGMENT_BYTES + 1];
        bytes[0] = 12;
        bytes[bytes.length - 1] = 34;
        var header = new JsonObject();
        header.addProperty("shutdownId", transaction.toString());
        header.addProperty("playerUuid", other.toString());
        header.addProperty("fragmentCount", 2);
        header.addProperty("totalBytes", bytes.length);
        header.addProperty("sha256", Sha256.hex(bytes));
        header.addProperty("fragmentIndex", 0);
        var original = new FakeConnection(other);
        registry.handle(original, ControlMessage.of(MessageType.EXIT_PLAYER_DATA, header,
                ExitPayloadProtocol.fragment(bytes, 0)));
        assertTrue(original.last().json().get("accepted").getAsBoolean());
        assertFalse(original.last().json().get("written").getAsBoolean());
        assertEquals(1, handlers.abandonPendingForRejoin(CLIENT_ID));

        var replacement = new FakeConnection(other);
        header.addProperty("fragmentIndex", 1);
        registry.handle(replacement, ControlMessage.of(MessageType.EXIT_PLAYER_DATA, header,
                ExitPayloadProtocol.fragment(bytes, 1)));
        assertTrue(replacement.last().json().get("written").getAsBoolean());
        var commit = commitJson(Set.of());
        commit.addProperty("shutdownId", transaction.toString());
        registry.handle(replacement, ControlMessage.of(MessageType.EXIT_COMMIT, commit));
        assertTrue(replacement.last().json().get("committed").getAsBoolean());
        assertArrayEquals(bytes, saved.get());
        header.addProperty("fragmentIndex", 0);
        registry.handle(replacement, ControlMessage.of(MessageType.EXIT_PLAYER_DATA, header,
                ExitPayloadProtocol.fragment(bytes, 0)));
        assertFalse(replacement.last().json().get("accepted").getAsBoolean());
    }

    private static ControlMessage firstExitFragment(UUID shutdown, boolean player) {
        var json = new JsonObject();
        json.addProperty("shutdownId", shutdown.toString());
        if (player) {
            json.addProperty("playerUuid", CLIENT_ID.toString());
        } else {
            json.addProperty("dimension", CHUNK.dimension());
            json.addProperty("x", CHUNK.x());
            json.addProperty("z", CHUNK.z());
        }
        int total = 64 << 20;
        json.addProperty("totalBytes", total);
        json.addProperty("fragmentIndex", 0);
        json.addProperty("fragmentCount", ExitPayloadProtocol.fragmentCount(total));
        json.addProperty("sha256", "0".repeat(64));
        return ControlMessage.of(player ? MessageType.EXIT_PLAYER_DATA : MessageType.EXIT_CHUNK_DATA,
                json, new byte[ExitPayloadProtocol.FRAGMENT_BYTES]);
    }

    @Test
    void overflowedPositionCannotCompleteAnotherColumnsExitUpload() throws Exception {
        var ledger = new ExitTransactionLedger(new InMemoryPersistence());
        var handlers = new ExitTransactionHandlers(ledger, (peer, requested) -> requested, ignored -> { },
                (player, data) -> true, new NoopChunkSink(), ignored -> { }, Runnable::run);
        var registry = new FakeRegistry();
        handlers.register(registry);
        var connection = new FakeConnection(CLIENT_ID);
        registry.handle(connection, ControlMessage.of(MessageType.EXIT_BEGIN, manifest().toJson()));
        assertTrue(connection.last().json().get("accepted").getAsBoolean());
        var chunk = idJson();
        chunk.addProperty("dimension", CHUNK.dimension());
        chunk.addProperty("x", CHUNK.x());
        chunk.addProperty("z", (1L << 32) + CHUNK.z());
        registry.handle(connection, ControlMessage.of(MessageType.EXIT_CHUNK_DATA, chunk, new byte[]{1, 2}));
        assertFalse(connection.last().json().get("accepted").getAsBoolean());
        assertFalse(connection.last().json().get("written").getAsBoolean());
        sendChunk(registry, connection, new byte[]{3, 4});
    }

    @Test
    void exitStatusDistinguishesAbandonedTransactionsOnlyForTheirOwner() throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(new InMemoryPersistence());
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger, (peer, requested) -> requested, ignored -> { }, (player, data) -> true,
                new NoopChunkSink(), ignored -> { }, Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection owner = new FakeConnection(CLIENT_ID);
        ControlMessage query = ControlMessage.of(MessageType.EXIT_STATUS, manifest().toJson());
        assertTrue(ledger.begin(CLIENT_ID, manifest()).accepted());
        registry.handle(owner, query);
        assertTrue(owner.last().json().has("abandoned"));
        assertFalse(owner.last().json().get("abandoned").getAsBoolean());
        assertTrue(ledger.abandon(CLIENT_ID, SHUTDOWN_ID));
        registry.handle(owner, query);
        assertTrue(owner.last().json().get("committed").getAsBoolean());
        assertTrue(owner.last().json().get("abandoned").getAsBoolean());
        registry.handle(owner, ControlMessage.of(MessageType.EXIT_BEGIN, manifest().toJson()));
        assertTrue(owner.last().json().get("abandoned").getAsBoolean());
        registry.handle(owner, ControlMessage.of(MessageType.EXIT_COMMIT, commitJson(Set.of(CHUNK))));
        assertTrue(owner.last().json().get("abandoned").getAsBoolean());

        FakeConnection stranger = new FakeConnection(UUID.randomUUID());
        registry.handle(stranger, query);
        assertFalse(stranger.last().json().get("accepted").getAsBoolean());
        assertFalse(stranger.last().json().has("abandoned"));
    }

    @Test
    void expiredRecoveryIsTerminalButTemporaryFailureStillAllowsRetry() throws Exception {
        var claims = new imsng.player_to_player.registry.ChunkRegistry(
                new imsng.player_to_player.registry.JsonRegistryStore(temporary), null);
        AtomicInteger attempts = new AtomicInteger();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                new ExitTransactionLedger(new InMemoryPersistence()), (peer, requested) -> {
                    if (attempts.incrementAndGet() == 1) throw new IllegalStateException("短暂排空");
                    claims.freezeOrRecoverForExit(peer, requested.chunks(), requested.playerIds(), true);
                    return requested;
                }, ignored -> { }, (player, data) -> true, new NoopChunkSink(), ignored -> { }, Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);
        registry.handle(connection, ControlMessage.of(MessageType.EXIT_BEGIN, manifest().toJson()));
        assertFalse(connection.last().json().get("accepted").getAsBoolean());
        assertFalse(connection.last().json().has("code"));
        registry.handle(connection, ControlMessage.of(MessageType.EXIT_BEGIN, manifest().toJson()));
        assertFalse(connection.last().json().get("accepted").getAsBoolean());
        assertEquals("exit_recovery_expired", connection.last().json().get("code").getAsString());
    }

    @Test
    void malformedExitIdStillGetsNegativeReplyWhenLoggingAndThrottled() throws Exception {
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                new ExitTransactionLedger(new InMemoryPersistence()), (peer, requested) -> requested,
                ignored -> { }, (player, data) -> true, new NoopChunkSink(), ignored -> { }, Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);
        // 第一次拒绝触发日志，第二次走限频路径，两次都必须按原关联号回复。
        for (long sequence = 1; sequence <= 2; sequence++) {
            JsonObject query = new JsonObject();
            query.addProperty("shutdownId", "bad-id\nforged-log-line");
            query.addProperty(imsng.player_to_player.netproto.Protocol.RID_FIELD, sequence);
            registry.handle(connection, ControlMessage.of(MessageType.EXIT_STATUS, query));
            assertEquals(sequence, connection.last().rid());
            assertFalse(connection.last().json().get("accepted").getAsBoolean());
        }
    }

    @Test
    void commitAcceptsDeclaredWrittenSubsetWithoutReceivingCleanChunks()
            throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(
                new InMemoryPersistence());
        AtomicInteger applies = new AtomicInteger();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                new ExitTransactionHandlers.PayloadStore() {
                    @Override
                    public boolean stagePlayer(ExitManifest manifest, UUID playerId,
                                               byte[] gzipNbt) {
                        return true;
                    }

                    @Override
                    public boolean stageChunk(ExitManifest manifest, ChunkKey key,
                                              byte[] gzipNbt,
                                              boolean preserveExisting) {
                        return !preserveExisting;
                    }

                    @Override
                    public void apply(
                            ExitManifest manifest,
                            ExitTransactionLedger.ChunkDisposition disposition) {
                        applies.incrementAndGet();
                    }

                    @Override
                    public void discard(ExitManifest manifest) {
                    }
                },
                () -> {
                },
                ignored -> {
                },
                Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);
        ExitManifest manifest = new ExitManifest(
                SHUTDOWN_ID, CLIENT_ID, CLIENT_ID,
                Set.of(CLIENT_ID), Set.of(CHUNK, CLEAN));

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest.toJson()));
        sendPlayer(registry, connection, new byte[]{1});
        sendChunk(registry, connection, new byte[]{2});
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_COMMIT, commitJson(Set.of(CHUNK))));

        assertTrue(connection.last().json().get("committed").getAsBoolean());
        assertFalse(connection.last().json().get("abandoned").getAsBoolean());
        assertEquals(1, applies.get());
    }

    @Test
    void durableCommitRepliesBeforePayloadApplyAndCleanup() throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(
                new InMemoryPersistence());
        DurableChunkJournal journal = new DurableChunkJournal(
                temporary.resolve("world-wal"));
        java.util.ArrayDeque<Runnable> tasks = new java.util.ArrayDeque<>();
        AtomicInteger applies = new AtomicInteger();
        AtomicInteger cleanups = new AtomicInteger();
        ExitTransactionHandlers.PayloadStore payloads =
                new ExitTransactionHandlers.PayloadStore() {
                    @Override
                    public boolean stagePlayer(ExitManifest manifest, UUID playerId,
                                               byte[] gzipNbt) {
                        return true;
                    }

                    @Override
                    public boolean stageChunk(ExitManifest manifest, ChunkKey key,
                                              byte[] gzipNbt,
                                              boolean preserveExisting) {
                        return !preserveExisting;
                    }

                    @Override
                    public ExitCommitPayload prepareCommit(
                            ExitManifest manifest,
                            ExitTransactionLedger.ChunkDisposition disposition) {
                        return new ExitCommitPayload(
                                manifest, Map.of(CLIENT_ID, new byte[]{1}),
                                List.of(imsng.player_to_player.group.ChunkDelta.of(
                                        CHUNK, 1, new byte[]{2})));
                    }

                    @Override
                    public void apply(
                            ExitManifest manifest,
                            ExitTransactionLedger.ChunkDisposition disposition) {
                        applies.incrementAndGet();
                    }

                    @Override
                    public void discard(ExitManifest manifest) {
                    }
                };
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                payloads,
                () -> {
                },
                ignored -> cleanups.incrementAndGet(),
                tasks::add,
                (connection, action) -> action.getAsBoolean(),
                journal);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));
        tasks.removeFirst().run();
        sendPlayerQueued(registry, connection, tasks, new byte[]{1});
        sendChunkQueued(registry, connection, tasks, new byte[]{2});
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_COMMIT, commitJson(Set.of(CHUNK))));

        tasks.removeFirst().run();
        assertTrue(connection.last().json().get("committed").getAsBoolean());
        assertTrue(journal.exitCommit(SHUTDOWN_ID).isPresent());
        assertEquals(0, applies.get());
        assertEquals(0, cleanups.get());
        assertEquals(1, tasks.size(), "正式物化必须在 ACK 后另行排队");

        tasks.removeFirst().run();
        assertEquals(1, applies.get());
        assertEquals(1, cleanups.get());
        journal.close();
    }

    @Test
    void cleanupForSameTransactionIsSerializedBeforeRejoinContinues()
            throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(
                new InMemoryPersistence());
        ledger.begin(CLIENT_ID, manifest());
        ledger.markPlayerReceived(CLIENT_ID, SHUTDOWN_ID, CLIENT_ID);
        ledger.markChunkReceived(CLIENT_ID, SHUTDOWN_ID, CHUNK);
        assertTrue(ledger.commit(CLIENT_ID, SHUTDOWN_ID, Set.of(CHUNK)));

        AtomicInteger applies = new AtomicInteger();
        AtomicInteger cleanups = new AtomicInteger();
        CountDownLatch firstApplyEntered = new CountDownLatch(1);
        CountDownLatch secondApplyEntered = new CountDownLatch(1);
        CountDownLatch allowFirstApply = new CountDownLatch(1);
        ExitTransactionHandlers.PayloadStore payloads =
                new ExitTransactionHandlers.PayloadStore() {
                    @Override
                    public boolean stagePlayer(ExitManifest manifest, UUID playerId,
                                               byte[] gzipNbt) {
                        return true;
                    }

                    @Override
                    public boolean stageChunk(ExitManifest manifest, ChunkKey key,
                                              byte[] gzipNbt,
                                              boolean preserveExisting) {
                        return true;
                    }

                    @Override
                    public void apply(
                            ExitManifest manifest,
                            ExitTransactionLedger.ChunkDisposition disposition) {
                        int invocation = applies.incrementAndGet();
                        if (invocation == 1) {
                            firstApplyEntered.countDown();
                            try {
                                allowFirstApply.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                        } else {
                            secondApplyEntered.countDown();
                        }
                    }

                    @Override
                    public void discard(ExitManifest manifest) {
                    }
                };
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                payloads,
                () -> {
                },
                ignored -> cleanups.incrementAndGet(),
                Runnable::run);

        CompletableFuture<Void> background = CompletableFuture.runAsync(
                handlers::recoverDurableState);
        assertTrue(firstApplyEntered.await(5, TimeUnit.SECONDS));
        CompletableFuture<Integer> rejoin = CompletableFuture.supplyAsync(
                () -> handlers.abandonPendingForRejoinNow(CLIENT_ID));

        boolean duplicateApplyStarted = secondApplyEntered.await(
                500, TimeUnit.MILLISECONDS);
        boolean rejoinPassedCleanup = rejoin.isDone();
        allowFirstApply.countDown();
        background.get(5, TimeUnit.SECONDS);
        assertEquals(0, rejoin.get(5, TimeUnit.SECONDS));

        assertFalse(duplicateApplyStarted,
                "同一退出事务不得并发重复应用正式数据");
        assertFalse(rejoinPassedCleanup,
                "角色重连必须等待旧退出清理完成");
        assertEquals(1, applies.get());
        assertEquals(1, cleanups.get());
    }

    @Test
    void finalPayloadsDoNotTouchOfficialSinksBeforeCommit() throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(
                new InMemoryPersistence());
        List<String> officialWrites = new ArrayList<>();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                (player, data) -> {
                    officialWrites.add("player");
                    return true;
                },
                new ExitTransactionHandlers.ChunkSink() {
                    @Override
                    public boolean write(UUID groupId, ChunkKey key, byte[] data,
                                         boolean preserveExisting) {
                        officialWrites.add("chunk");
                        return true;
                    }

                    @Override
                    public void flush() {
                        officialWrites.add("flush");
                    }
                },
                ignored -> officialWrites.add("cleanup"),
                Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));
        sendPlayer(registry, connection, new byte[]{1, 2, 3});
        sendChunk(registry, connection, new byte[]{4, 5});

        assertTrue(officialWrites.isEmpty());
    }

    @Test
    void abandoningPartialFinalUploadKeepsOfficialDataUntouched() throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(
                new InMemoryPersistence());
        List<String> officialWrites = new ArrayList<>();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                (player, data) -> {
                    officialWrites.add("player");
                    return true;
                },
                new NoopChunkSink(),
                ignored -> officialWrites.add("cleanup"),
                Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));
        sendPlayer(registry, connection, new byte[]{1, 2, 3});
        assertEquals(1, handlers.abandonPendingForRejoin(CLIENT_ID));

        assertEquals(List.of("cleanup"), officialWrites);
    }

    @Test
    void lateFinalPayloadAfterCommitDoesNotStageAgain() throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(
                new InMemoryPersistence());
        RecordingPayloadStore payloads = new RecordingPayloadStore();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                payloads,
                () -> {
                },
                ignored -> {
                },
                Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));
        sendPlayer(registry, connection, new byte[]{1});
        sendChunk(registry, connection, new byte[]{2});
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_COMMIT, commitJson(Set.of(CHUNK))));
        int stagesBeforeLateFrame = payloads.playerStages;

        JsonObject late = idJson();
        late.addProperty("playerUuid", CLIENT_ID.toString());
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_PLAYER_DATA, late, new byte[]{3}));

        assertFalse(connection.last().json().get("written").getAsBoolean());
        assertEquals(stagesBeforeLateFrame, payloads.playerStages);
    }

    @Test
    void cleanupMetadataRetryDoesNotReapplyCommittedPayloads() throws Exception {
        CleanupMarkerFailingPersistence persistence =
                new CleanupMarkerFailingPersistence();
        ExitTransactionLedger ledger = new ExitTransactionLedger(persistence);
        RecordingPayloadStore payloads = new RecordingPayloadStore();
        AtomicInteger cleanups = new AtomicInteger();
        AtomicInteger finalized = new AtomicInteger();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                payloads,
                () -> {
                },
                new ExitTransactionHandlers.CommitCleanup() {
                    @Override
                    public void cleanup(ExitManifest value) { cleanups.incrementAndGet(); }
                    @Override
                    public void completed(ExitManifest value) {
                        assertTrue(ledger.isCleanupComplete(value.clientId(), value.shutdownId()),
                                "只有cleanupComplete已耐久落盘，才允许回收防重放接管记录");
                        finalized.incrementAndGet();
                    }
                },
                Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));
        sendPlayer(registry, connection, new byte[]{1});
        sendChunk(registry, connection, new byte[]{2});

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_COMMIT, commitJson(Set.of(CHUNK))));
        assertFalse(connection.last().json().get("committed").getAsBoolean());
        assertEquals(0, finalized.get(), "完成标记落盘失败时必须无限期保留接管阶段");
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_COMMIT, commitJson(Set.of(CHUNK))));

        assertTrue(connection.last().json().get("committed").getAsBoolean());
        assertEquals(1, payloads.applies);
        assertEquals(2, cleanups.get());
        assertEquals(1, finalized.get());
    }

    @Test
    void handoffAcknowledgementsWaitOutsideSessionLockAndBeforeBeginReply() throws Exception {
        ExitTransactionLedger ledger = new ExitTransactionLedger(new InMemoryPersistence());
        java.util.concurrent.atomic.AtomicBoolean locked = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicInteger waits = new AtomicInteger();
        FakeConnection connection = new FakeConnection(CLIENT_ID);
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(ledger,
                (peer, requested) -> requested,
                new ExitTransactionHandlers.PendingProtection() {
                    @Override
                    public void protect(ExitManifest value) { assertTrue(locked.get()); }
                    @Override
                    public void awaitHandoff(ExitManifest value) {
                        assertFalse(locked.get(), "不能持HELLO条带锁等待其他成员的网络ACK");
                        assertTrue(ledger.isProtected(CLIENT_ID));
                        assertEquals(waits.get(), connection.sent.size(), "成员确认之前不能回BEGIN许可");
                        if (waits.incrementAndGet() == 1) throw new IllegalStateException("ACK not ready");
                    }
                }, new RecordingPayloadStore(), () -> { }, ignored -> { }, Runnable::run,
                (active, action) -> {
                    locked.set(true);
                    try { return action.getAsBoolean(); }
                    finally { locked.set(false); }
                });
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        registry.handle(connection, ControlMessage.of(MessageType.EXIT_BEGIN, manifest().toJson()));
        assertFalse(connection.last().json().get("accepted").getAsBoolean());
        assertTrue(ledger.isProtected(CLIENT_ID), "ACK未确认时保留耐久退出，重试不能放开旧所有权");
        registry.handle(connection, ControlMessage.of(MessageType.EXIT_BEGIN, manifest().toJson()));
        assertTrue(connection.last().json().get("accepted").getAsBoolean());
        assertEquals(2, waits.get());
    }

    @Test
    void completeTransactionWritesFlushesCommitsAndCleansUpInOrder() throws Exception {
        InMemoryPersistence persistence = new InMemoryPersistence();
        ExitTransactionLedger ledger = new ExitTransactionLedger(persistence);
        FakeRegistry registry = new FakeRegistry();
        List<String> events = new ArrayList<>();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, manifest) -> peer.equals(CLIENT_ID) ? manifest : null,
                manifest -> events.add("protect"),
                (playerId, data) -> {
                    events.add("player");
                    return data.length == 3;
                },
                new ExitTransactionHandlers.ChunkSink() {
                    @Override
                    public boolean write(UUID groupId, ChunkKey key, byte[] data,
                                         boolean preserveExisting) {
                        events.add("chunk");
                        return key.equals(CHUNK) && data.length == 2 && !preserveExisting;
                    }

                    @Override
                    public void flush() {
                        events.add("flush");
                    }
                },
                manifest -> events.add("cleanup"),
                Runnable::run);
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);
        ExitManifest manifest = manifest();

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest.toJson()));
        assertTrue(connection.last().json().get("accepted").getAsBoolean());
        assertFalse(connection.last().json().get("committed").getAsBoolean());
        assertEquals(manifest, ExitManifest.fromJson(
                connection.last().json().getAsJsonObject("manifest")));

        registry.handle(connection, ControlMessage.of(MessageType.EXIT_COMMIT,
                commitJson(Set.of(CHUNK))));
        assertFalse(connection.last().json().get("committed").getAsBoolean());

        JsonObject player = idJson();
        player.addProperty("playerUuid", CLIENT_ID.toString());
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_PLAYER_DATA, player, new byte[]{1, 2, 3}));
        assertTrue(connection.last().json().get("written").getAsBoolean());

        JsonObject chunk = idJson();
        chunk.addProperty("dimension", CHUNK.dimension());
        chunk.addProperty("x", CHUNK.x());
        chunk.addProperty("z", CHUNK.z());
        chunk.addProperty("preserveExisting", false);
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_CHUNK_DATA, chunk, new byte[]{4, 5}));
        assertTrue(connection.last().json().get("written").getAsBoolean());

        registry.handle(connection, ControlMessage.of(MessageType.EXIT_COMMIT,
                commitJson(Set.of(CHUNK))));
        assertTrue(connection.last().json().get("committed").getAsBoolean());
        assertEquals(List.of("protect", "player", "chunk", "flush", "cleanup"),
                events);
        assertFalse(ledger.isProtected(CLIENT_ID));
    }

    @Test
    void committedRecoveryCleansUpOnceAndDuplicateBeginDoesNotTouchNewState()
            throws Exception {
        InMemoryPersistence persistence = new InMemoryPersistence();
        RecordingPayloadStore payloads = new RecordingPayloadStore();
        ExitTransactionLedger first = new ExitTransactionLedger(persistence);
        first.begin(CLIENT_ID, manifest());
        assertTrue(payloads.stagePlayer(manifest(), CLIENT_ID, new byte[]{1}));
        assertTrue(payloads.stageChunk(manifest(), CHUNK, new byte[]{2}, false));
        first.markPlayerReceived(CLIENT_ID, SHUTDOWN_ID, CLIENT_ID);
        first.markChunkReceived(CLIENT_ID, SHUTDOWN_ID, CHUNK);
        first.commit(CLIENT_ID, SHUTDOWN_ID, Set.of(CHUNK));

        List<ExitManifest> cleaned = new ArrayList<>();
        ExitTransactionHandlers recovered = new ExitTransactionHandlers(
                new ExitTransactionLedger(persistence),
                (peer, manifest) -> null,
                manifest -> {
                },
                payloads,
                () -> {
                },
                cleaned::add,
                Runnable::run);
        recovered.recoverDurableState();
        assertEquals(List.of(manifest()), cleaned);
        assertEquals(1, payloads.applies);
        cleaned.clear();
        FakeRegistry registry = new FakeRegistry();
        recovered.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));

        assertTrue(connection.last().json().get("accepted").getAsBoolean());
        assertTrue(connection.last().json().get("committed").getAsBoolean());
        assertTrue(cleaned.isEmpty());
    }

    @Test
    void pendingRecoveryReappliesProtectionBeforeAcceptingReconnect() {
        InMemoryPersistence persistence = new InMemoryPersistence();
        ExitTransactionLedger first = new ExitTransactionLedger(persistence);
        first.begin(CLIENT_ID, manifest());

        List<ExitManifest> protectedManifests = new ArrayList<>();
        ExitTransactionHandlers recovered = new ExitTransactionHandlers(
                new ExitTransactionLedger(persistence),
                (peer, requested) -> null,
                protectedManifests::add,
                (player, data) -> true,
                new NoopChunkSink(),
                ignored -> {
                },
                Runnable::run);

        recovered.recoverDurableState();

        assertEquals(List.of(manifest()), protectedManifests);
    }

    @Test
    void rejectedPreserveDoesNotCountChunkAsReceived() throws Exception {
        InMemoryPersistence persistence = new InMemoryPersistence();
        ExitTransactionLedger ledger = new ExitTransactionLedger(persistence);
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> requested,
                ignored -> {
                },
                (player, data) -> true,
                new ExitTransactionHandlers.ChunkSink() {
                    @Override
                    public boolean validate(UUID groupId, ChunkKey key, byte[] data,
                                            boolean preserveExisting) {
                        return !preserveExisting;
                    }

                    @Override
                    public boolean write(UUID groupId, ChunkKey key, byte[] data,
                                         boolean preserveExisting) {
                        return !preserveExisting;
                    }

                    @Override
                    public void flush() {
                    }
                },
                ignored -> {
                },
                Runnable::run);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));
        JsonObject player = idJson();
        player.addProperty("playerUuid", CLIENT_ID.toString());
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_PLAYER_DATA, player, new byte[]{1}));

        JsonObject chunk = idJson();
        chunk.addProperty("dimension", CHUNK.dimension());
        chunk.addProperty("x", CHUNK.x());
        chunk.addProperty("z", CHUNK.z());
        chunk.addProperty("preserveExisting", true);
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_CHUNK_DATA, chunk));
        assertFalse(connection.last().json().get("written").getAsBoolean());

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_COMMIT, commitJson(Set.of(CHUNK))));
        assertFalse(connection.last().json().get("committed").getAsBoolean());
    }

    @Test
    void queuedBeginIsAwaitedBeforeNoWaitRejoinRecovery() throws Exception {
        InMemoryPersistence persistence = new InMemoryPersistence();
        ExitTransactionLedger ledger = new ExitTransactionLedger(persistence);
        java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        CountDownLatch authorizerEntered = new CountDownLatch(1);
        CountDownLatch allowAuthorizer = new CountDownLatch(1);
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> {
                    authorizerEntered.countDown();
                    try {
                        allowAuthorizer.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    return requested;
                },
                ignored -> {
                },
                (player, data) -> true,
                new NoopChunkSink(),
                ignored -> {
                },
                executor);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection connection = new FakeConnection(CLIENT_ID);

        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_BEGIN, manifest().toJson()));
        assertTrue(authorizerEntered.await(5, TimeUnit.SECONDS));
        CompletableFuture<Boolean> protectedAfterBegin = CompletableFuture.supplyAsync(
                () -> handlers.isProtectedAfterBegins(CLIENT_ID));
        assertFalse(protectedAfterBegin.isDone());

        allowAuthorizer.countDown();
        assertTrue(protectedAfterBegin.get(5, TimeUnit.SECONDS));
        assertEquals(1, handlers.abandonPendingForRejoinNow(CLIENT_ID));
        assertFalse(handlers.isProtectedNow(CLIENT_ID));
        executor.shutdownNow();
    }

    @Test
    void normalRejoinAbandonsPendingTransactionAfterFlushingLastRealtimeData() {
        InMemoryPersistence persistence = new InMemoryPersistence();
        ExitTransactionLedger ledger = new ExitTransactionLedger(persistence);
        ledger.begin(CLIENT_ID, manifest());
        List<String> events = new ArrayList<>();
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                ledger,
                (peer, requested) -> null,
                ignored -> {
                },
                (player, data) -> true,
                new ExitTransactionHandlers.ChunkSink() {
                    @Override
                    public boolean write(UUID groupId, ChunkKey key, byte[] data,
                                         boolean preserveExisting) {
                        return true;
                    }

                    @Override
                    public void flush() {
                        events.add("flush");
                    }
                },
                ignored -> events.add("cleanup"),
                Runnable::run);

        assertEquals(1, handlers.abandonPendingForRejoin(CLIENT_ID));

        assertEquals(List.of("flush", "cleanup"), events);
        assertTrue(ledger.isAbandoned(CLIENT_ID, SHUTDOWN_ID));
        assertFalse(ledger.isProtected(CLIENT_ID));
    }

    private static ExitManifest manifest() {
        return new ExitManifest(SHUTDOWN_ID, CLIENT_ID, CLIENT_ID,
                Set.of(CLIENT_ID), Set.of(CHUNK));
    }

    /**
     * BEGIN 的"发布屏障 + 入队任务"必须是一个原子步。
     * <p>
     * 反例（曾实测的死锁形态）：同一 clientId 的两条连接并发到达时，先发布屏障 B1 的线程
     * 晚于第二个线程入队（T2 先入队），而任务体要 join 前序屏障 —— T2 等的是只能由排在它
     * 后面的 T1 完成的 B1，屏障执行器线程数不足即永久死锁。
     * <p>
     * 本用例用一个"只阻塞第一次 execute"的执行器把该竞态窗口放大成确定性时序：若第二个
     * BEGIN 能在第一个尚未入队时越过发布点，则说明两者仍可分离（缺陷回归）。
     */
    @Test
    void beginPublishesBarrierAndEnqueuesAtomicallyUnderConcurrentConnections()
            throws Exception {
        List<Runnable> tasks = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch enqueueStarted = new CountDownLatch(1);
        CountDownLatch allowEnqueue = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        java.util.concurrent.Executor barrierExecutor = task -> {
            if (calls.incrementAndGet() == 1) {
                enqueueStarted.countDown();
                awaitQuietly(allowEnqueue);
            }
            tasks.add(task);
        };
        ExitTransactionHandlers handlers = new ExitTransactionHandlers(
                new ExitTransactionLedger(new InMemoryPersistence()),
                (peer, requested) -> requested,
                ignored -> {
                },
                new ExitTransactionHandlers.PayloadStore() {
                    @Override
                    public boolean stagePlayer(ExitManifest manifest, UUID playerId,
                                               byte[] gzipNbt) {
                        return true;
                    }

                    @Override
                    public boolean stageChunk(ExitManifest manifest, ChunkKey key,
                                              byte[] gzipNbt, boolean preserveExisting) {
                        return true;
                    }

                    @Override
                    public void apply(
                            ExitManifest manifest,
                            ExitTransactionLedger.ChunkDisposition disposition) {
                    }

                    @Override
                    public void discard(ExitManifest manifest) {
                    }
                },
                () -> {
                },
                ignored -> {
                },
                Runnable::run,
                barrierExecutor,
                (connection, action) -> action.getAsBoolean(),
                null);
        FakeRegistry registry = new FakeRegistry();
        handlers.register(registry);
        FakeConnection first = new FakeConnection(CLIENT_ID);
        FakeConnection second = new FakeConnection(CLIENT_ID);
        ControlMessage begin = ControlMessage.of(MessageType.EXIT_BEGIN, manifest().toJson());

        Thread firstThread = new Thread(() -> handleQuietly(registry, first, begin));
        firstThread.start();
        assertTrue(enqueueStarted.await(5, TimeUnit.SECONDS), "第一个 BEGIN 应已走到入队点");

        Thread secondThread = new Thread(() -> handleQuietly(registry, second, begin));
        secondThread.start();
        Thread.sleep(300); // 给第二个 BEGIN 充分机会越过发布点
        assertEquals(0, tasks.size(),
                "第二个 BEGIN 不得在第一个尚未入队时完成入队："
                        + "屏障发布与任务入队必须原子（否则屏障链会反序，执行器线程不足即死锁）");

        allowEnqueue.countDown();
        firstThread.join(5_000);
        secondThread.join(5_000);
        assertEquals(2, tasks.size(), "两次 BEGIN 都应完成入队");
        assertEquals(1, handlers.pendingBeginBarrierCount(),
                "同一 clientId 只保留最新屏障（先到的被替换），故在册数恒为 1");
        var disconnected = new AtomicInteger();
        handlers.afterPendingBegins(CLIENT_ID, disconnected::incrementAndGet);
        assertEquals(0, disconnected.get(), "断连回调不能堵住同一事件循环上的接管应答");
        tasks.get(0).run();
        assertEquals(0, disconnected.get());
        tasks.get(1).run();
        assertEquals(1, disconnected.get());
        assertTrue(handlers.isProtectedNow(CLIENT_ID));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void handleQuietly(FakeRegistry registry, ControlConnection connection,
                                      ControlMessage message) {
        try {
            registry.handle(connection, message);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonObject idJson() {
        JsonObject json = new JsonObject();
        json.addProperty("shutdownId", SHUTDOWN_ID.toString());
        return json;
    }

    private static JsonObject commitJson(Set<ChunkKey> writtenChunks) {
        JsonObject json = idJson();
        JsonArray written = new JsonArray();
        writtenChunks.stream().map(ChunkKey::asString).sorted().forEach(written::add);
        json.add("writtenChunks", written);
        return json;
    }

    private static void sendPlayer(FakeRegistry registry,
                                   FakeConnection connection, byte[] data)
            throws Exception {
        JsonObject player = idJson();
        player.addProperty("playerUuid", CLIENT_ID.toString());
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_PLAYER_DATA, player, data));
        assertTrue(connection.last().json().get("written").getAsBoolean());
    }

    private static void sendChunk(FakeRegistry registry,
                                  FakeConnection connection, byte[] data)
            throws Exception {
        JsonObject chunk = idJson();
        chunk.addProperty("dimension", CHUNK.dimension());
        chunk.addProperty("x", CHUNK.x());
        chunk.addProperty("z", CHUNK.z());
        chunk.addProperty("preserveExisting", false);
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_CHUNK_DATA, chunk, data));
        assertTrue(connection.last().json().get("written").getAsBoolean());
    }

    private static void sendPlayerQueued(FakeRegistry registry,
                                         FakeConnection connection,
                                         java.util.ArrayDeque<Runnable> tasks,
                                         byte[] data) throws Exception {
        JsonObject player = idJson();
        player.addProperty("playerUuid", CLIENT_ID.toString());
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_PLAYER_DATA, player, data));
        tasks.removeFirst().run();
        assertTrue(connection.last().json().get("written").getAsBoolean());
    }

    private static void sendChunkQueued(FakeRegistry registry,
                                        FakeConnection connection,
                                        java.util.ArrayDeque<Runnable> tasks,
                                        byte[] data) throws Exception {
        JsonObject chunk = idJson();
        chunk.addProperty("dimension", CHUNK.dimension());
        chunk.addProperty("x", CHUNK.x());
        chunk.addProperty("z", CHUNK.z());
        chunk.addProperty("preserveExisting", false);
        registry.handle(connection, ControlMessage.of(
                MessageType.EXIT_CHUNK_DATA, chunk, data));
        tasks.removeFirst().run();
        assertTrue(connection.last().json().get("written").getAsBoolean());
    }

    private static final class NoopChunkSink
            implements ExitTransactionHandlers.ChunkSink {
        @Override
        public boolean write(UUID groupId, ChunkKey key, byte[] data,
                             boolean preserveExisting) {
            return true;
        }

        @Override
        public void flush() {
        }
    }

    private static final class FakeRegistry implements HandlerRegistry {
        private final Map<MessageType, MessageHandler> handlers = new HashMap<>();

        @Override
        public void on(MessageType type, MessageHandler handler) {
            handlers.put(type, handler);
        }

        private void handle(ControlConnection connection, ControlMessage message)
                throws Exception {
            handlers.get(message.type()).handle(connection, message);
        }
    }

    private static final class FakeConnection implements ControlConnection {
        private final UUID peerId;
        private final List<ControlMessage> sent = new ArrayList<>();

        private FakeConnection(UUID peerId) {
            this.peerId = peerId;
        }

        private ControlMessage last() {
            return sent.get(sent.size() - 1);
        }

        @Override
        public void send(ControlMessage message) {
            sent.add(message);
        }

        @Override
        public CompletableFuture<ControlMessage> request(ControlMessage message) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SocketAddress remoteAddress() {
            return null;
        }

        @Override
        public UUID peerId() {
            return peerId;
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

    private static final class InMemoryPersistence
            implements ExitTransactionPersistence {
        private final Map<UUID, ExitTransactionRecord> records = new HashMap<>();

        @Override
        public Map<UUID, ExitTransactionRecord> load() {
            return new HashMap<>(records);
        }

        @Override
        public void save(ExitTransactionRecord record) {
            records.put(record.manifest().shutdownId(), record);
        }
    }

    private static final class CleanupMarkerFailingPersistence
            implements ExitTransactionPersistence {
        private final Map<UUID, ExitTransactionRecord> records = new HashMap<>();
        private boolean failed;

        @Override
        public Map<UUID, ExitTransactionRecord> load() {
            return new HashMap<>(records);
        }

        @Override
        public void save(ExitTransactionRecord record) {
            if (record.cleanupComplete() && !failed) {
                failed = true;
                throw new IllegalStateException("cleanup marker disk failure");
            }
            records.put(record.manifest().shutdownId(), record);
        }
    }

    private static final class RecordingPayloadStore
            implements ExitTransactionHandlers.PayloadStore {
        private final Set<UUID> players = new java.util.HashSet<>();
        private final Set<ChunkKey> chunks = new java.util.HashSet<>();
        private int playerStages;
        private int applies;

        @Override
        public boolean stagePlayer(ExitManifest manifest, UUID playerId,
                                   byte[] gzipNbt) {
            players.add(playerId);
            playerStages++;
            return true;
        }

        @Override
        public boolean stageChunk(ExitManifest manifest, ChunkKey key,
                                  byte[] gzipNbt, boolean preserveExisting) {
            chunks.add(key);
            return true;
        }

        @Override
        public void apply(
                ExitManifest manifest,
                ExitTransactionLedger.ChunkDisposition disposition) {
            Set<ChunkKey> requiredChunks = disposition.explicit()
                    ? disposition.writtenChunks() : manifest.chunks();
            if (!players.containsAll(manifest.playerIds())
                    || !chunks.containsAll(requiredChunks)) {
                throw new IllegalStateException("测试暂存数据不完整");
            }
            applies++;
        }

        @Override
        public void discard(ExitManifest manifest) {
        }
    }
}
