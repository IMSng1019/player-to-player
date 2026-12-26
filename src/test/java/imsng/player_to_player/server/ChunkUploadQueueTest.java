package imsng.player_to_player.server;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;

class ChunkUploadQueueTest {
    @Test
    void lateOldRequestCannotRunAfterItsReplacementOnABusyPool() {
        var tasks = new ArrayDeque<Runnable>();
        Executor io = tasks::add;
        var events = new ArrayList<Integer>();
        Object first = new Object(), other = new Object();
        var queue = new ChunkUploadQueue(io);
        assertTrue(queue.submit(first, () -> events.add(1)));
        assertTrue(queue.submit(first, () -> events.add(2)));
        assertTrue(queue.submit(other, () -> events.add(3)));
        assertEquals(2, tasks.size(), "同一连接至多一个任务就绪，不同连接可并行");
        while (!tasks.isEmpty()) tasks.removeLast().run();
        assertEquals(List.of(3, 1, 2), events);
    }

    @Test
    void fullConnectionRecoversEvenIfOneTaskThrows() {
        var tasks = new ArrayDeque<Runnable>();
        var queue = new ChunkUploadQueue(tasks::add);
        Object peer = new Object();
        assertTrue(queue.submit(peer, () -> { throw new IllegalStateException(); }));
        for (int i = 1; i < 4; i++) assertTrue(queue.submit(peer, () -> { }));
        assertFalse(queue.submit(peer, () -> fail("超额任务不得执行")));
        assertThrows(IllegalStateException.class, tasks.remove()::run);
        while (!tasks.isEmpty()) tasks.remove().run();
        assertTrue(queue.submit(peer, () -> { }));
        assertEquals(1, tasks.size());
    }
}
