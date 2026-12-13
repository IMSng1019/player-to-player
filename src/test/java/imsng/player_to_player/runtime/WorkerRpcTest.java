package imsng.player_to_player.runtime;

import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** 断连和请求登记必须处于同一生命周期边界，否则无超时RPC可能永远挂起。 */
class WorkerRpcTest {
    @Test
    void parentLossOnlySkipsTheTwoTerminalNotifications() {
        WorkerRpc rpc = new WorkerRpc(message -> new CompletableFuture<>(), (connection, message) -> { });
        var sent = new java.util.ArrayList<String>();
        rpc.attach(new UnansweredConnection() {
            @Override public void send(ControlMessage message) {
                sent.add(message.json().get("op").getAsString());
            }
        });
        // 正常关服必须保留两次通知，否则父进程无法确认停止或回收资源。
        rpc.emit("stopped", null, null);
        rpc.emit("server_stopped", null, null);
        rpc.disconnected();
        // 父进程先结束，随后 GroupRuntime.detach 和 Fabric SERVER_STOPPED 仍会依次触发。
        assertDoesNotThrow(() -> rpc.emit("stopped", null, null));
        assertDoesNotThrow(() -> rpc.emit("server_stopped", null, null));
        assertEquals(java.util.List.of("stopped", "server_stopped"), sent);
        assertThrows(IllegalStateException.class, () -> rpc.emit("ready", null, null));
        assertTrue(rpc.request("exit_bundle", null).isCompletedExceptionally());
    }

    @Test
    void disconnectReleasesLockBeforeCompletingOldRequests() {
        WorkerRpc rpc = new WorkerRpc(message -> new CompletableFuture<>(), (connection, message) -> { });
        rpc.attach(new UnansweredConnection());
        var old = rpc.request("remote_request", null);
        // 模拟区块申请的同步回调。用锁归属检查代替两个线程互相等锁，回归时也不会卡死测试进程。
        var afterDisconnect = old.handle((result, error) -> {
            assertInstanceOf(IOException.class, error);
            assertFalse(Thread.holdsLock(rpc), "区块回调需要获取生命周期锁，不能继续持有 IPC 锁");
            assertNull(rpc.connection());
            rpc.attach(new UnansweredConnection());
            return rpc.request("remote_request", null);
        });

        rpc.disconnected();
        var next = afterDisconnect.join();
        assertFalse(next.isDone(), "旧连接断开不能终结回调中登记的新一代请求");
        rpc.disconnected();
        assertTrue(next.isCompletedExceptionally(), "新连接的请求应由自己的断开通知收束");
    }

    private static class UnansweredConnection implements ControlConnection {
        @Override public boolean isOpen() { return true; }
        @Override public void send(ControlMessage message) { /* Netty关闭后send只丢弃，不抛异常。 */ }
        @Override public CompletableFuture<ControlMessage> request(ControlMessage message) { throw new UnsupportedOperationException(); }
        @Override public SocketAddress remoteAddress() { return null; }
        @Override public UUID peerId() { return null; }
        @Override public void setPeerId(UUID peerId) { }
        @Override public void close() { }
    }

    @Test
    void disconnectDuringOpenCheckCannotLeaveAnUncompletedRequest() throws Exception {
        CountDownLatch checkingOpen = new CountDownLatch(1);
        CountDownLatch releaseOpenCheck = new CountDownLatch(1);
        WorkerRpc rpc = new WorkerRpc(message -> CompletableFuture.completedFuture(WorkerRpc.ok()),
                (connection, message) -> { });
        rpc.attach(new UnansweredConnection() {
            @Override public boolean isOpen() {
                checkingOpen.countDown();
                try { assertTrue(releaseOpenCheck.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { throw new AssertionError(error); }
                // 返回进入检查时观察到的“仍开启”，模拟真正断开与状态读取的竞争窗口。
                return true;
            }
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var issuing = executor.submit(() -> rpc.request("stop", null));
            assertTrue(checkingOpen.await(5, TimeUnit.SECONDS));
            var disconnecting = executor.submit(rpc::disconnected);
            // 正确实现可让断连等待登记锁；旧实现则会先清空pending，再登记一个遗漏请求。
            try { disconnecting.get(100, TimeUnit.MILLISECONDS); }
            catch (TimeoutException expectedWhenSerialized) { }
            releaseOpenCheck.countDown();
            var pending = issuing.get(5, TimeUnit.SECONDS);
            disconnecting.get(5, TimeUnit.SECONDS);
            assertTrue(pending.isCompletedExceptionally(), "断连后全部RPC必须异常完成，不能遗留永久等待");
        } finally {
            releaseOpenCheck.countDown();
            executor.shutdownNow();
        }
    }
}
