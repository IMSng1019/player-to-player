package imsng.player_to_player.netproto;

import com.google.gson.JsonObject;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** 只走回环或内存通道。检查异步编码、双向在途请求和连接换代的交界处。 */
class ControlConcurrencyTest {
    private static final String LOOPBACK = InetAddress.getLoopbackAddress().getHostAddress();

    @Test
    void queuedRequestsKeepIndependentIdsAndHeadersUntilEncoding() {
        var connection = new NettyControlConnection(Map.of(), List.of(), false, Protocol.RID_BASE_DIALER);
        var channel = new EmbeddedChannel(connection);
        try {
            // 让写入全部排队后再读取，确定性地模拟事件循环忙于处理前一批网络帧。
            var data = new JsonObject();
            var header = new JsonObject();
            header.add("chunk", data);
            var template = ControlMessage.of(MessageType.CHUNK_CLAIM_REQUEST, header);
            var requests = new ArrayList<CompletableFuture<ControlMessage>>();
            for (int i = 0; i < 256; i++) {
                data.addProperty("x", i);
                requests.add(connection.request(template));
            }
            var sent = new ArrayList<ControlMessage>();
            for (int i = 0; i < requests.size(); i++) sent.add(channel.readOutbound());
            assertEquals(requests.size(), sent.stream().map(ControlMessage::rid).distinct().count());
            assertFalse(template.hasRid(), "连接内部的请求号不应改写上游消息");
            // 倒序应答，防止按队列位置而非请求号误配。
            for (int i = sent.size() - 1; i >= 0; i--) {
                var frame = sent.get(i);
                assertEquals(i, frame.json().getAsJsonObject("chunk").get("x").getAsInt());
                var ack = frame.reply(MessageType.CHUNK_CLAIM_RESPONSE, null, null);
                channel.writeInbound(ack);
                assertSame(ack, requests.get(i).getNow(null));
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void repliesFromSharedResultDoNotOverwriteEarlierRequestIds() {
        var result = new JsonObject();
        result.addProperty("accepted", true);
        var replies = new ArrayList<ControlMessage>();
        for (int i = 1; i <= 256; i++) {
            var incoming = ControlMessage.of(MessageType.HELLO);
            incoming.json().addProperty(Protocol.RID_FIELD, i);
            replies.add(incoming.reply(MessageType.HELLO_ACK, result, null));
        }
        for (int i = 0; i < replies.size(); i++) assertEquals(i + 1, replies.get(i).rid());
        assertFalse(result.has(Protocol.RID_FIELD));
    }

    @Test
    void concurrentRequestsOnBothEndsOfOneSocketHaveDistinctReplies() throws Exception {
        var server = new ControlServer(LOOPBACK, 0);
        var accepted = new CompletableFuture<ControlConnection>();
        server.on(MessageType.HELLO, (conn, msg) -> {
            conn.setPeerId(UUID.randomUUID());
            accepted.complete(conn);
            conn.send(msg.reply(MessageType.HELLO_ACK, null, null));
        });
        server.start();
        var client = new ControlClient(LOOPBACK, server.boundPort());
        var writers = Executors.newFixedThreadPool(8);
        try {
            var outgoing = client.connect();
            assertEquals(MessageType.HELLO_ACK, outgoing.request(ControlMessage.of(MessageType.HELLO))
                    .get(5, TimeUnit.SECONDS).type());
            var incoming = accepted.get(5, TimeUnit.SECONDS);
            // 同一只读模板同时用于两个方向，只有关联号不同。不得把对端的请求认作本端的应答。
            var ping = ControlMessage.of(MessageType.PING);
            var start = new CountDownLatch(1);
            var batches = new ArrayList<java.util.concurrent.Future<List<CompletableFuture<ControlMessage>>>>();
            for (int i = 0; i < 8; i++) {
                var link = (i & 1) == 0 ? incoming : outgoing;
                batches.add(writers.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    var batch = new ArrayList<CompletableFuture<ControlMessage>>();
                    for (int j = 0; j < 256; j++) batch.add(link.request(ping));
                    return batch;
                }));
            }
            start.countDown();
            var replies = new ArrayList<CompletableFuture<ControlMessage>>();
            for (var batch : batches) replies.addAll(batch.get(10, TimeUnit.SECONDS));
            CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
            var ids = new HashSet<Long>();
            for (var reply : replies) {
                assertEquals(MessageType.PONG, reply.join().type());
                assertTrue(ids.add(reply.join().rid()));
            }
            assertEquals(2048, ids.size());
            assertFalse(ping.hasRid());
        } finally {
            writers.shutdownNow();
            client.close();
            server.stop();
        }
    }

    @Test
    void reconnectDoesNotOrphanEventLoopsFromEarlierConnections() throws Exception {
        var server = new ControlServer(LOOPBACK, 0);
        server.on(MessageType.HELLO, (conn, msg) -> conn.close());
        server.start();
        var client = new ControlClient(LOOPBACK, server.boundPort());
        // 直接记录实际执行断连回调的线程，不能按线程名统计，其他测试也会使用同名线程。
        var closed = new LinkedBlockingQueue<Thread>();
        client.onDisconnect(ignored -> closed.add(Thread.currentThread()));
        var retired = new ArrayList<Thread>();
        try {
            for (int i = 0; i < 8; i++) {
                var link = client.connect();
                link.send(ControlMessage.of(MessageType.HELLO));
                Thread worker = closed.poll(5, TimeUnit.SECONDS);
                assertNotNull(worker);
                retired.add(worker);
                assertNull(client.connection());
                assertTrue(client.ownsConnection(link), "断开后仍需辨认失败的准备任务");
            }
            var live = client.connect();
            for (var worker : retired) {
                worker.join(5_000);
                assertFalse(worker.isAlive(), "旧连接的网络线程未退出");
            }
            assertEquals(MessageType.PONG, live.request(ControlMessage.of(MessageType.PING))
                    .get(5, TimeUnit.SECONDS).type());
        } finally {
            client.close();
            server.stop();
        }
    }

    @Test
    void stopWaitsForAlreadyClosedConnectionsToFinishDisconnectCallbacks() throws Exception {
        var server = new ControlServer(LOOPBACK, 0);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CompletableFuture<Boolean>();
        server.onDisconnect(ignored -> {
            entered.countDown();
            try {
                finished.complete(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                finished.completeExceptionally(interrupted);
            }
        });
        server.start();
        var client = new ControlClient(LOOPBACK, server.boundPort());
        try {
            var conn = client.connect();
            assertEquals(MessageType.PONG, conn.request(ControlMessage.of(MessageType.PING))
                    .get(5, TimeUnit.SECONDS).type());
            client.close();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            // 当前 socket 已从 ChannelGroup 摘除，断连处理仍在执行。停服不能越过清理去落最终存档。
            var stopping = CompletableFuture.supplyAsync(() -> {
                server.stop();
                return finished.getNow(false);
            });
            try {
                assertThrows(TimeoutException.class, () -> stopping.get(250, TimeUnit.MILLISECONDS));
            } finally {
                release.countDown();
            }
            assertTrue(stopping.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            client.close();
            server.stop();
        }
    }
}
