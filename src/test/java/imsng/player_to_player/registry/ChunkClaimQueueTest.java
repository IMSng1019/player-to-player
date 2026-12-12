package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkClaimQueueTest {
    private static final ChunkKey HERE = new ChunkKey("minecraft:overworld", 7, -5);

    @Test
    void forwardRequestsSkipBacklogWhileNormalRequestsAlwaysMakeProgress() {
        var queue = new ChunkClaimQueue();
        var connection = new Connection();
        List<Runnable> io = new ArrayList<>();
        List<Integer> selected = new ArrayList<>();
        // 手动释放线程池任务，保证所有请求都已排队。前 32 项为普通需求，后 12 项为前向需求。
        for (int i = 0; i < 44; i++) {
            int sequence = i;
            queue.execute(connection, i >= 32, io::add, () -> selected.add(sequence));
        }
        assertEquals(44, io.size());
        io.forEach(Runnable::run);
        assertEquals(List.of(32, 33, 34, 0, 35, 36, 37, 1, 38, 39, 40, 2, 41, 42, 43, 3),
                selected.subList(0, 16), "第一项前向需求由第 33 个位置提前到第 1 个，普通需求最多让三次");
        assertEquals(44, selected.size());
        for (int i = 16; i < 44; i++) assertEquals(i - 12, selected.get(i).intValue());
    }

    @Test
    void samePeerOtherConnectionAndLoginKeepTheirOwnIoSlots() {
        var queue = new ChunkClaimQueue();
        var first = new Connection();
        var second = new Connection();
        List<Runnable> io = new ArrayList<>();
        List<String> selected = new ArrayList<>();
        Runnable login = () -> selected.add("login");
        queue.execute(first, false, io::add, () -> selected.add("first"));
        queue.execute(second, false, io::add, () -> selected.add("second"));
        queue.execute(second, null, io::add, login);
        queue.execute(second, true, io::add, () -> selected.add("ahead"));
        assertSame(login, io.get(2), "无预测时直接交给原执行器，不能包队列或交换次序");
        io.forEach(Runnable::run);
        assertEquals(List.of("first", "ahead", "login", "second"), selected);
    }

    @Test
    void rejectedOrReplacedTasksCannotClaimAnotherTasksSlot() {
        var queue = new ChunkClaimQueue();
        var connection = new Connection();
        List<Runnable> io = new ArrayList<>();
        List<String> selected = new ArrayList<>();
        var old = queue.enqueue(connection, HERE);
        queue.execute(connection, false, io::add, () -> {
            if (old.dequeue()) selected.add("old");
        });
        assertThrows(RejectedExecutionException.class,
                () -> queue.execute(connection, true, ignored -> { throw new RejectedExecutionException(); },
                        () -> selected.add("rejected")));
        var retry = queue.enqueue(connection, HERE);
        queue.execute(connection, true, io::add, () -> {
            if (retry.dequeue()) selected.add("retry");
        });
        io.forEach(Runnable::run);
        assertEquals(List.of("retry"), selected);
    }

    @Test
    void timedOutTaskCannotReclaimAfterItsRetryAndReleaseWereProcessed() {
        var queue = new ChunkClaimQueue();
        var connection = new Connection();
        var old = queue.enqueue(connection, HERE);
        var retry = queue.enqueue(connection, HERE);
        assertTrue(retry.dequeue());
        assertFalse(old.dequeue(), "重试已处理后，先到后执行的旧申请必须失效");
        var returning = queue.enqueue(connection, HERE);
        assertFalse(retry.dequeue(), "上一代 finally 不得摘掉折返申请");
        assertTrue(returning.dequeue());
    }

    @Test
    void samePlayerDifferentConnectionOrDimensionDoesNotSupersedeActiveClaim() {
        var queue = new ChunkClaimQueue();
        var connection = new Connection();
        var old = queue.enqueue(connection, HERE);
        var reconnect = queue.enqueue(new Connection(), HERE);
        var portal = queue.enqueue(connection, new ChunkKey("minecraft:the_nether", 7, -5));
        assertTrue(old.dequeue());
        assertTrue(reconnect.dequeue());
        assertTrue(portal.dequeue());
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
