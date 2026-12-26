package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkReleaseQueueTest {
    private final ArrayDeque<Runnable> io = new ArrayDeque<>();
    private final List<List<ChunkReleaseQueue.Item>> batches = new ArrayList<>();
    private final List<ChunkReleaseQueue.Item> rejected = new ArrayList<>();
    private final Connection first = new Connection();
    private final ChunkReleaseQueue queue = new ChunkReleaseQueue(io::add,
            (connection, items) -> batches.add(items), (connection, item) -> rejected.add(item));

    private static ChunkReleaseQueue.Item request(int x, UUID id, int size) {
        byte[] data = new byte[size];
        return new ChunkReleaseQueue.Item(Connection.PLAYER,
                ControlMessage.of(MessageType.CHUNK_RELEASE, null, data),
                new ChunkWriteback.Release(id, new ChunkKey("minecraft:overworld", x, 0), data, () -> true));
    }

    @Test
    void separatesRetriesAndReusedCoordinatesWithoutDroppingAnyRequest() {
        var a = request(1, UUID.randomUUID(), 0);
        var b = request(2, UUID.randomUUID(), 16);
        var c = request(1, UUID.randomUUID(), 10);
        var conflict = request(4, c.release().id(), 2);
        for (var item : List.of(a, b, a, c, conflict)) queue.submit(first, item);
        assertEquals(1, io.size());
        while (!io.isEmpty()) io.remove().run();
        assertEquals(List.of(List.of(a, b), List.of(a), List.of(c), List.of(conflict)), batches);
        assertTrue(rejected.isEmpty());
    }

    @Test
    void limitsBacklogAndBatchSizeAndIsolatesNewConnectionForSamePeer() {
        for (int i = 0; i < 129; i++) queue.submit(first, request(i, UUID.randomUUID(), 0));
        queue.submit(new Connection(), request(0, UUID.randomUUID(), 0));
        assertEquals(2, io.size());
        assertEquals(1, rejected.size());
        assertEquals(128, rejected.get(0).release().key().x());
        while (!io.isEmpty()) io.remove().run();
        assertEquals(129, batches.stream().mapToInt(List::size).sum());
        assertEquals(List.of(1, 32, 32, 32, 32), batches.stream().map(List::size).sorted().toList());
    }

    @Test
    void oversizedSingleFrameRunsAloneAndByteBacklogDoesNotGrowUnbounded() {
        var big = request(1, UUID.randomUUID(), 5 * 1024 * 1024);
        for (int i = 0; i < 7; i++) queue.submit(first, big);
        queue.submit(first, request(2, UUID.randomUUID(), 1));
        assertEquals(List.of(big), rejected);
        while (!io.isEmpty()) io.remove().run();
        assertEquals(7, batches.size());
        assertTrue(batches.stream().allMatch(items -> items.size() == 1));
    }

    @Test
    void rejectedSchedulingReturnsEveryItemAndAllowsNextDrain() {
        var queue = new ChunkReleaseQueue(task -> {
            if (rejected.isEmpty()) throw new RejectedExecutionException();
            io.add(task);
        }, (conn, batch) -> batches.add(batch), (conn, item) -> rejected.add(item));
        var a = request(1, UUID.randomUUID(), 1);
        var b = request(2, UUID.randomUUID(), 1);
        queue.submit(first, a);
        queue.submit(first, b);
        assertEquals(List.of(a), rejected);
        io.remove().run();
        assertEquals(List.of(List.of(b)), batches);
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
