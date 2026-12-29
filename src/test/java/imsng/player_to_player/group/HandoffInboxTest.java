package imsng.player_to_player.group;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HandoffInboxTest {
    @Test void disconnectMayDropWakeupsAndRunNestedTasksWhileRoleIsAlreadyInFlight() {
        var inbox = new HandoffInbox<>();
        Object connection = new Object();
        inbox.bind(connection);
        var preparation = new GroupHandoffPreparation();
        var transaction = UUID.randomUUID();
        var group = UUID.randomUUID();
        var order = new ArrayList<String>();
        Runnable role = () -> {
            var intent = preparation.reserveConnection(transaction, group);
            assertNotNull(intent, "不能在旧连接仍清理时尝试晋升");
            assertTrue(preparation.beginConnecting(intent));
            order.add("assigned");
        };
        inbox.offer(connection, () -> {
            assertTrue(preparation.prepareSplit(transaction, group, () -> {
                order.add("closing");
                // 收到分离安排时，渲染线程已经关闭旧 TCP 但尚未完成 Minecraft.disconnect。
                // Netty 不能等渲染锁。原版可能丢弃唤醒任务，也可能在嵌套的 runAllTasks 里执行它。
                var delivery = CompletableFuture.supplyAsync(() -> inbox.offer(connection, role));
                assertEquals(HandoffInbox.Offer.QUEUED, delivery.orTimeout(2, TimeUnit.SECONDS).join());
                inbox.drain();
                assertEquals(List.of("closing"), order);
            }));
            order.add("prepared");
        });
        inbox.drain();
        inbox.drain();
        assertEquals(List.of("closing", "prepared", "assigned"), order);
    }

    @Test void aDroppedWakeupDoesNotOwnThePayloadAndASecondWakeCannotReplayIt() {
        var inbox = new HandoffInbox<>();
        Object connection = new Object();
        inbox.bind(connection);
        var count = new AtomicInteger();
        assertEquals(HandoffInbox.Offer.WAKE, inbox.offer(connection, count::incrementAndGet));
        assertEquals(HandoffInbox.Offer.QUEUED, inbox.offer(connection, count::incrementAndGet));
        // 没有执行唤醒任务，下一次正常客户端刻直接排空。
        inbox.drain();
        assertEquals(2, count.get());
        inbox.drain();
        assertEquals(2, count.get());
    }

    @Test void oldConnectionCannotDeliverIntoANewWorldOrClearItsWork() {
        var inbox = new HandoffInbox<>();
        Object old = new String("same server"), next = new String("same server");
        inbox.bind(old);
        var called = new AtomicInteger();
        inbox.offer(old, () -> {
            inbox.bind(next);
            inbox.offer(next, called::incrementAndGet);
        });
        inbox.offer(old, () -> fail("旧世界后续任务必须失效"));
        inbox.drain();
        assertEquals(0, called.get(), "上次排空不能顺带执行新世界任务");
        assertEquals(HandoffInbox.Offer.STALE, inbox.offer(old, () -> fail("迟到任务串服")));
        assertFalse(inbox.disconnected(old, () -> fail("旧连接断开串服")));
        inbox.drain();
        assertEquals(1, called.get());
        inbox.offer(next, () -> fail("清理后不得再执行"));
        inbox.bind(null);
        inbox.drain();
        assertEquals(HandoffInbox.Offer.STALE, inbox.offer(null, () -> fail("不能发到空会话")));
    }

    @Test void boundedBacklogCannotHideOrDuplicateTheTerminalDisconnect() {
        var inbox = new HandoffInbox<>();
        Object conn = new Object();
        inbox.bind(conn);
        for (int i = 0; i < HandoffInbox.LIMIT; i++)
            assertNotEquals(HandoffInbox.Offer.FULL, inbox.offer(conn, () -> fail("断开后不再切换")));
        assertEquals(HandoffInbox.Offer.FULL, inbox.offer(conn, () -> fail("不能挤掉先前任务")));
        var notices = new AtomicInteger();
        assertTrue(inbox.disconnected(conn, notices::incrementAndGet));
        assertFalse(inbox.disconnected(conn, notices::incrementAndGet));
        assertEquals(HandoffInbox.Offer.STALE, inbox.offer(conn, () -> fail("已关闭")));
        inbox.drain();
        inbox.drain();
        assertEquals(1, notices.get());
    }

    @Test void failureOfOneTaskDoesNotLeaveTheNextDeliveryLockedOut() {
        var inbox = new HandoffInbox<>();
        Object conn = new Object();
        inbox.bind(conn);
        var count = new AtomicInteger();
        inbox.offer(conn, () -> { throw new IllegalStateException("fixture"); });
        assertThrows(IllegalStateException.class, inbox::drain);
        assertEquals(HandoffInbox.Offer.WAKE, inbox.offer(conn, count::incrementAndGet));
        inbox.drain();
        assertEquals(1, count.get());
    }
}
