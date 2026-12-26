package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class P2PSessionsRelayTest {
    /** 本机 UDP 黑洞 + 真实 TCP 中转注册。预备期间不得通知上层，中心指令到达才交付。 */
    @Test
    void preparedConnectionIsSharedAndOnlyBrokerMayChooseRelay() throws Exception {
        exerciseRelay(false);
    }

    @Test
    void upgradedSessionCanBindANewRelayConnectionAndContinueItsExistingStream() throws Exception {
        exerciseRelay(true);
    }

    private static void awaitReady(java.util.function.BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(ready.getAsBoolean());
    }

    private static void exerciseRelay(boolean restart) throws Exception {
        var loopback = InetAddress.getLoopbackAddress();
        var relay = new ControlServer(loopback.getHostAddress(), 0);
        var registrations = new LinkedBlockingQueue<UUID>();
        var frames = new LinkedBlockingQueue<ControlMessage>();
        var downstream = new java.util.concurrent.atomic.AtomicReference<imsng.player_to_player.netproto.ControlConnection>();
        relay.on(MessageType.RELAY_FORWARD, (connection, message) -> frames.add(message));
        relay.on(MessageType.RELAY_REGISTER, (c, m) -> {
            UUID self = UUID.fromString(m.json().get("clientId").getAsString());
            c.setPeerId(self);
            downstream.set(c);
            registrations.add(self);
        });
        var broker = new ControlServer(loopback.getHostAddress(), 0);
        var results = new LinkedBlockingQueue<ControlMessage>();
        broker.on(MessageType.HELLO, (c, m) -> {
            c.setPeerId(UUID.randomUUID());
            c.send(m.reply(MessageType.HELLO_ACK, null, null));
        });
        var clients = new LinkedBlockingQueue<imsng.player_to_player.netproto.ControlConnection>();
        broker.on(MessageType.P2P_KEY_REPORT, (c, m) -> clients.add(c));
        broker.on(MessageType.P2P_RESULT, (c, m) -> results.add(m));
        var ctx = NodeContext.get();
        UUID self = UUID.randomUUID(), peer = UUID.randomUUID(), previous = ctx.clientId();
        NatInfo oldNat = ctx.natInfo();
        ctx.setClientId(self);
        ctx.setNatInfo(NatInfo.UNKNOWN);
        var ready = new LinkedBlockingQueue<String>();
        relay.start();
        broker.start();
        var client = new ControlClient(loopback.getHostAddress(), broker.boundPort());
        try (var silent = new DatagramSocket(0, loopback)) {
            var conn = client.connect();
            conn.request(ControlMessage.of(MessageType.HELLO)).get(5, TimeUnit.SECONDS);
            RelayConnector.configure(loopback.getHostAddress(), relay.boundPort());
            P2PSessions.register(client, conn);
            P2PSessions.addListener((id, remote, transport, initiator) -> ready.add(id));
            var server = clients.poll(5, TimeUnit.SECONDS);
            assertNotNull(server);
            String session = UUID.randomUUID().toString();
            JsonObject exchange = new JsonObject();
            exchange.addProperty("peerClientId", peer.toString());
            exchange.addProperty("sessionId", session);
            exchange.addProperty("ip", loopback.getHostAddress());
            exchange.addProperty("port", silent.getLocalPort());
            exchange.addProperty("relayPreparation", true);
            var peerKeys = SessionCrypto.generateKeyPair();
            var publicKey = SessionCrypto.encodePublicKey(peerKeys);
            var missing = exchange.deepCopy();
            missing.addProperty("sessionId", UUID.randomUUID().toString());
            server.send(ControlMessage.of(MessageType.P2P_ENDPOINT_EXCHANGE, missing));
            var denied = results.poll(3, TimeUnit.SECONDS);
            assertNotNull(denied);
            assertEquals(missing.get("sessionId"), denied.json().get("sessionId"));
            assertFalse(denied.json().get("success").getAsBoolean());
            assertFalse(denied.json().has("relayPrepared"));
            exchange.addProperty("peerKeyFingerprint", KeyFingerprint.ofEncoded(publicKey));
            server.send(ControlMessage.of(MessageType.P2P_ENDPOINT_EXCHANGE, exchange));
            assertEquals(self, registrations.poll(3, TimeUnit.SECONDS));
            var offer = results.poll(4, TimeUnit.SECONDS);
            assertNotNull(offer);
            assertTrue(offer.json().get("relayPrepared").getAsBoolean());
            assertTrue(ready.isEmpty());
            assertNull(P2PSessions.get(session));
            String context = UUID.randomUUID().toString();
            exchange.addProperty("relayContext", context);
            if (restart) exchange.addProperty("relayUpgrade", true);
            exchange.addProperty("initiator", false);
            // 旧指示没有附带对端公钥。应明确拒绝，不创建会话，不向上层暴露未保护的业务通道。
            var invalid = exchange.deepCopy();
            invalid.addProperty("sessionId", UUID.randomUUID().toString());
            assertFalse(server.request(ControlMessage.of(MessageType.P2P_USE_RELAY, invalid))
                    .get(3, TimeUnit.SECONDS).json().get("ready").getAsBoolean());
            assertTrue(ready.isEmpty());
            var confirm = server.request(ControlMessage.of(MessageType.P2P_USE_RELAY, exchange, publicKey));
            assertEquals(session, ready.poll(3, TimeUnit.SECONDS));
            var accepted = confirm.get(3, TimeUnit.SECONDS);
            assertTrue(accepted.json().get("ready").getAsBoolean());
            assertEquals(session, accepted.json().get("sessionId").getAsString());
            assertInstanceOf(RelayClient.class, P2PSessions.get(session));
            // 已经走了真正的 TCP 注册及转发编码。中转只收到已封装帧，反向也必须经过会话校验。
            var caller = new RelayFrames(SessionCrypto.establish(peerKeys,
                    SessionCrypto.encodePublicKey(P2PSessions.sessionKeyPair()), context, true));
            byte[] game = new byte[P2PChannel.MAX_PAYLOAD_BYTES];
            new java.util.Random(1701).nextBytes(game);
            var channel = P2PSessions.get(session);
            var incoming = new LinkedBlockingQueue<byte[]>();
            channel.setReceiver(incoming::add);
            channel.send(game);
            var forwarded = frames.poll(3, TimeUnit.SECONDS);
            assertNotNull(forwarded);
            assertTrue(forwarded.binary().length > game.length);
            var packet = caller.open(forwarded.binary());
            assertNotNull(packet);
            assertArrayEquals(game, packet.data());
            assertFalse(packet.request());
            var envelope = forwarded.json().deepCopy();
            envelope.addProperty("fromClientId", peer.toString());
            envelope.addProperty("targetClientId", self.toString());
            var replyBytes = new byte[]{17, 41, 23};
            downstream.get().send(ControlMessage.of(MessageType.RELAY_FORWARD, envelope, new byte[]{0, 3}));
            downstream.get().send(ControlMessage.of(MessageType.RELAY_FORWARD, envelope, caller.seal(replyBytes, false)));
            assertArrayEquals(replyBytes, incoming.poll(3, TimeUnit.SECONDS));
            assertTrue(incoming.isEmpty());
            assertSame(RelayConnector.getOrConnect(), RelayConnector.getOrConnect());
            // 同一 TCP 通道上的后续请求作为屏障，重复决定不得再次触发组宿主。
            exchange.remove(imsng.player_to_player.netproto.Protocol.RID_FIELD);
            server.send(ControlMessage.of(MessageType.P2P_USE_RELAY, exchange, publicKey));
            conn.request(ControlMessage.of(MessageType.HELLO)).get(5, TimeUnit.SECONDS);
            assertTrue(ready.isEmpty());
            assertTrue(registrations.isEmpty(), "共享同一控制连接时不应重复登记");
            if (restart) {
                // 已经在加密中转上传过真实帧，再升级到本机 UDP。这里只切断旧中转的 TCP，
                // 验证原有 RelayClient 和计数器可绑定新的共享连接，不重复交付上层会话。
                var parent = assertInstanceOf(RelayClient.class, channel);
                var upgrade = parent.upgradeFor(peer, false);
                assertNotNull(upgrade);
                String probe = UUID.randomUUID().toString();
                try (var a = new DatagramSocket(0, loopback); var b = new DatagramSocket(0, loopback)) {
                    var x = SessionCrypto.generateKeyPair();
                    var y = SessionCrypto.generateKeyPair();
                    var local = new P2PChannel(a, (java.net.InetSocketAddress) b.getLocalSocketAddress(),
                            SessionCrypto.establish(x, SessionCrypto.encodePublicKey(y), probe, true), probe, null);
                    var other = new P2PChannel(b, (java.net.InetSocketAddress) a.getLocalSocketAddress(),
                            SessionCrypto.establish(y, SessionCrypto.encodePublicKey(x), probe, false), probe, null);
                    try {
                        assertTrue(upgrade.reserve(probe, a));
                        other.onPathReply(token -> { });
                        other.start();
                        local.start();
                        upgrade.attach(a, local);
                        awaitReady(parent::usingDirect);
                        var old = downstream.get();
                        old.close();
                        assertEquals(self, registrations.poll(6, TimeUnit.SECONDS));
                        assertNotSame(old, downstream.get());
                        assertSame(parent, P2PSessions.get(session));
                        assertTrue(parent.usingDirect());
                        local.close();
                        awaitReady(parent::isOpen);
                        // 用原有对端会话读取后续帧，确认 TCP 重连后没有重置已经使用的会话。
                        parent.send(replyBytes);
                        var after = frames.poll(3, TimeUnit.SECONDS);
                        assertNotNull(after);
                        assertArrayEquals(replyBytes, caller.open(after.binary()).data());
                        downstream.get().send(ControlMessage.of(MessageType.RELAY_FORWARD, envelope, caller.seal(game, false)));
                        assertArrayEquals(game, incoming.poll(3, TimeUnit.SECONDS));
                        assertTrue(ready.isEmpty());
                    } finally {
                        local.close();
                        other.close();
                    }
                }
            }
        } finally {
            P2PSessions.closeAll();
            RelayConnector.closeAll();
            client.close();
            broker.stop();
            relay.stop();
            ctx.setClientId(previous);
            ctx.setNatInfo(oldNat);
        }
        assertFalse(RelayConnector.available());
    }
}
