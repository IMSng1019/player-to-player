package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;

class ChunkClaimQueueTest {
    private static final ChunkKey HERE = new ChunkKey("minecraft:overworld", 7, -5);
    private final Connection first = new Connection();
    private final Connection second = new Connection();
    private final ArrayDeque<Runnable> io = new ArrayDeque<>();
    private final List<Integer> granted = new ArrayList<>();
    private final List<Integer> stale = new ArrayList<>();
    private final List<Integer> sizes = new ArrayList<>();
    private final ChunkClaimQueue<Integer> queue = new ChunkClaimQueue<>(io::add, (conn, batch) -> {
        sizes.add(batch.size());
        for (var attempt : batch) {
            if (attempt.dequeue()) granted.add(attempt.value());
            else stale.add(attempt.value());
            assertFalse(attempt.dequeue(), "旧请求清理不能摘掉下一次申请");
        }
    }, (conn, rid) -> stale.add(rid));

    private void drain() {
        while (!io.isEmpty()) io.removeFirst().run();
    }

    @Test
    void repeatedFlightClaimsKeepOnlyOneQueuedBatchPerConnection() {
        // 两条同 UUID 的连接各自重复申请 32 个位置。所有重试都应得到独立的旧请求回执。
        for (int i = 0; i < 4096; i++) {
            var key = new ChunkKey(HERE.dimension(), (i % 64) / 2, 0);
            queue.submit(i % 2 == 0 ? first : second, key, (i & 64) != 0, i);
        }
        assertEquals(2, io.size(), "暂停消费期间，每个连接应只提交一个批处理任务");
        drain();
        assertEquals(List.of(32, 32), sizes);
        assertEquals(4032, stale.size());
        assertEquals(64, granted.size());
        assertTrue(granted.stream().allMatch(rid -> rid >= 4032));
    }

    @Test
    void rejectedSubmissionDoesNotStrandTheNextRequest() {
        var retry = new ChunkClaimQueue<Integer>(task -> {
            if (stale.isEmpty()) throw new RejectedExecutionException();
            io.add(task);
        }, (conn, batch) -> granted.add(batch.get(0).value()), (conn, id) -> stale.add(id));
        retry.submit(first, HERE, true, 1);
        retry.submit(first, HERE, null, 2);
        drain();
        assertEquals(List.of(1), stale);
        assertEquals(List.of(2), granted);
    }

    @Test
    void retryDuringSessionLockWaitSupersedesSelectedAttemptAndReceivesOwnBatch() {
        var running = new ArrayList<ChunkClaimQueue.Attempt<Integer>>();
        var retry = new ChunkClaimQueue<Integer>(io::add, (conn, batch) -> {
            running.addAll(batch);
            if (running.size() == 1) {
                // 模拟已取批却尚未拿到会话写锁，连续两次新帧到达。
                retryDuringWait.run();
                assertFalse(batch.get(0).dequeue());
            } else {
                assertTrue(batch.get(0).dequeue());
                assertFalse(running.get(0).dequeue());
            }
        }, (conn, rid) -> stale.add(rid));
        retryDuringWait = () -> {
            retry.submit(first, HERE, false, 2);
            retry.submit(first, HERE, true, 3);
        };
        retry.submit(first, HERE, null, 1);
        drain();
        assertEquals(List.of(2), stale);
        assertEquals(2, running.size());
        assertEquals(3, running.get(1).value());
        retry.submit(first, HERE, false, 4);
        drain();
        assertEquals(4, running.get(2).value());
    }

    private Runnable retryDuringWait;

    @Test
    void forwardRequestsSkipBacklogWhileNormalRequestsAlwaysMakeProgress() {
        for (int i = 0; i < 44; i++) {
            queue.submit(first, new ChunkKey(HERE.dimension(), i, 0), i >= 32, i);
        }
        drain();
        assertEquals(List.of(32, 12), sizes);
        assertEquals(List.of(32, 33, 34, 0, 35, 36, 37, 1, 38, 39, 40, 2, 41, 42, 43, 3),
                granted.subList(0, 16), "第一项前向需求由第 33 个位置提前到第 1 个，普通需求最多让三次");
        assertEquals(44, granted.size());
        for (int i = 16; i < 44; i++) assertEquals(i - 12, granted.get(i).intValue());
    }

    @Test
    void nextBatchYieldsToOtherConnectionAndNeutralSlotsKeepOrder() {
        for (int i = 0; i < 65; i++) {
            queue.submit(first, new ChunkKey(HERE.dimension(), i, 0), null, i);
        }
        queue.submit(second, HERE, false, 100);
        queue.submit(second, new ChunkKey("minecraft:the_nether", 7, -5), null, 101);
        queue.submit(second, new ChunkKey(HERE.dimension(), 8, -5), true, 102);
        drain();
        assertEquals(List.of(32, 3, 32, 1), sizes);
        assertEquals(List.of(31, 102, 101, 100, 32), granted.subList(31, 36));
    }

    @Test
    void samePlayerDifferentConnectionOrDimensionDoesNotSupersedeActiveClaim() {
        queue.submit(first, HERE, null, 1);
        queue.submit(second, HERE, null, 2);
        queue.submit(first, new ChunkKey("minecraft:the_nether", 7, -5), null, 3);
        drain();
        assertEquals(List.of(1, 3, 2), granted);
        assertTrue(stale.isEmpty());
    }

    private static final class Connection implements ControlConnection {
        private static final UUID PLAYER = UUID.randomUUID();
        @Override public void send(ControlMessage message) { throw new UnsupportedOperationException(); }
        @Override public CompletableFuture<ControlMessage> request(ControlMessage message) {
            throw new UnsupportedOperationException();
        }
        @Override public SocketAddress remoteAddress() { return null; }
        @Override public UUID peerId() { return PLAYER; }
        @Override public void setPeerId(UUID peerId) { }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
    }
}
