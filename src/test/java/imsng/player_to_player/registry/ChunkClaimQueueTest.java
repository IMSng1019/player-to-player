package imsng.player_to_player.registry;

import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkClaimQueueTest {
    private static final ChunkKey HERE = new ChunkKey("minecraft:overworld", 7, -5);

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
