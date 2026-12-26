package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.p2p.SessionCrypto;
import imsng.player_to_player.p2p.KeyFingerprint;
import imsng.player_to_player.compute.ComputeTable;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.env.EnvironmentSnapshotManager;
import imsng.player_to_player.netproto.ControlClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.ControlServer;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.p2p.NatInfo;
import imsng.player_to_player.p2p.NatType;
import imsng.player_to_player.registry.PlayerTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 真实双连接，验证中转预备不能单方面替换已经选中的直连。 */
class P2PBrokerRelayTest {
    private final String host = InetAddress.getLoopbackAddress().getHostAddress();
    private final ControlServer center = new ControlServer(host, 0);

    private void start(GlobalConfig config, Path temp) {
        center.on(MessageType.HELLO, new HelloHandler(config, new ComputeTable(),
                new EnvironmentSnapshotManager(temp.resolve("world"), temp.resolve("cache"), List.of(), 10),
                "test", new PlayerTable(), null));
        center.onDisconnect(c -> { if (c.peerId() != null) HelloHandler.unregister(c.peerId(), c); });
        P2PBrokerHandlers.register(center, config);
        center.start();
    }

    @Test
    void centerCanDisableIpv6EvenWhenBothClientsAdvertiseIt(@TempDir Path temp) throws Exception {
        var config = new GlobalConfig();
        config.p2pIpv6 = false;
        start(config, temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            first.enableSessionEndpoint(true);
            second.enableSessionEndpoint(true);
            var id = first.connect(second);
            var a = first.prepare(id);
            var b = second.prepare(id);
            assertFalse(a.json().has("ipv6"));
            assertFalse(b.json().has("ipv6"));
            first.answer(a, 31001, "2001:db8::1");
            second.answer(b, 32001, "2001:db8::2");
            first.checkEndpoint(id, 32001);
            second.checkEndpoint(id, 31001);
            first.success(id);
            second.success(id);
        } finally {
            center.stop();
        }
    }

    @Test
    void onlyNegotiatedPublicIpv6ReachesThePeerAndWorksWithoutIpv4(@TempDir Path temp) throws Exception {
        start(new GlobalConfig(), temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            first.enableSessionEndpoint(true);
            second.enableSessionEndpoint(true);
            String id = first.connect(second);
            var a = first.prepare(id);
            var b = second.prepare(id);
            assertTrue(a.json().has("ipv6") && b.json().has("ipv6"));
            first.answer(a, 0, "2001:db8::a");
            second.answer(b, 32001, "2001:db8::b");
            var toFirst = first.received.poll(3, TimeUnit.SECONDS);
            var toSecond = second.received.poll(3, TimeUnit.SECONDS);
            assertNotNull(toFirst);
            assertNotNull(toSecond);
            assertEquals(32001, toFirst.json().get("port").getAsInt());
            assertEquals(0, toSecond.json().get("port").getAsInt());
            assertFalse(toSecond.json().has("passive"), "可向对方 IPv6 主动发包");
            assertEquals(InetAddress.getByName("2001:db8::a"), InetAddress.getByName(toSecond.json().get("ip6").getAsString()));
            assertEquals(32124, toFirst.json().get("port6").getAsInt());
            first.success(id);
            second.success(id);

            for (String invalid : List.of("fe80::1%7", "::1", "fd00::1", "ff02::1", "::ffff:127.0.0.1", "example.invalid")) {
                id = first.connect(second);
                first.answer(first.prepare(id), 31002, invalid);
                second.answer(second.prepare(id), 32002);
                first.checkEndpoint(id, 32002);
                second.checkEndpoint(id, 31002);
                first.success(id);
                second.success(id);
            }
            // 一方重报能力为旧版，会话端点仍可用，但绝不能下发未协商的 IPv6 信息。
            second.enableSessionEndpoint();
            id = first.connect(second);
            a = first.prepare(id);
            assertFalse(a.json().has("ipv6"));
            first.answer(a, 31003, "2001:db8::a");
            second.answer(second.prepare(id), 32003);
            first.checkEndpoint(id, 32003);
            second.checkEndpoint(id, 31003);
            first.success(id);
            second.success(id);
        } finally {
            center.stop();
        }
    }

    @Test
    void missingReplyExpiresOnceAndDisabledRelayRejectsTheWaitingDialer(@TempDir Path temp) throws Exception {
        var config = new GlobalConfig();
        config.serverActsAsRelay = false;
        start(config, temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            first.enableSessionEndpoint();
            second.enableSessionEndpoint();
            var id = first.connect(second);
            first.answer(first.prepare(id), 31001);
            var delayed = second.prepare(id);
            first.checkEndpoint(id, 0);
            second.checkEndpoint(id, 31001);
            // 迟到端点不能发起第二次交换。中转已关闭，发起方必须获得明确失败。
            second.answer(delayed, 32001);
            second.failure(id);
            var rejection = first.received.poll(2, TimeUnit.SECONDS);
            assertNotNull(rejection, "禁止中转时也要结束撮合等待");
            assertEquals(MessageType.P2P_USE_RELAY, rejection.type());
            assertTrue(rejection.json().get("rejected").getAsBoolean());
            assertEquals(id, rejection.json().get("sessionId").getAsString());
            assertTrue(second.received.isEmpty());
        } finally {
            center.stop();
        }
    }

    @Test
    void concurrentExchangesArePairedBySessionAndKeepTheLegacyEndpoint(@TempDir Path temp) throws Exception {
        start(new GlobalConfig(), temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            first.enableSessionEndpoint();
            second.enableSessionEndpoint();
            var a = first.connect(second);
            var b = first.connect(second);
            var a1 = first.prepare(a);
            var a2 = second.prepare(a);
            var b1 = first.prepare(b);
            var b2 = second.prepare(b);
            // 按交叉顺序上报，同一对玩家的两条通道不能交换到另一会话的端口。
            first.answer(a1, 31001);
            first.answer(b1, 31002);
            second.answer(b2, 32002);
            first.checkEndpoint(b, 32002);
            second.checkEndpoint(b, 31002);
            second.answer(a2, 32001);
            first.checkEndpoint(a, 32001);
            second.checkEndpoint(a, 31001);
            first.success(a);
            first.success(b);
            second.success(a);
            second.success(b);

            // 只有一个有效映射时，已知地址那一端等待入站，另一端仍应发起 UDP 探测。
            var c = first.connect(second);
            first.answer(first.prepare(c), 31003);
            second.answer(second.prepare(c), 0);
            first.checkEndpoint(c, 0);
            second.checkEndpoint(c, 31003);
            first.success(c);
            second.success(c);

            // 对端重报旧能力后必须直发旧格式，临时端口不能写回 HELLO 的全局 NAT 表。
            second.reportKey(false);
            var legacy = second.connect(first);
            var old = second.received.poll(3, TimeUnit.SECONDS);
            assertNotNull(old);
            assertFalse(old.hasRid());
            assertFalse(old.json().has("sessionEndpoint"));
            assertEquals(30000, old.json().get("port").getAsInt());
            first.exchange(legacy);
            first.success(legacy);
            second.success(legacy);
        } finally {
            center.stop();
        }
    }

    @Test
    void lateNatAndConfirmedHostRegistrationAreUsedInTheSameSession(@TempDir Path temp) throws Exception {
        var config = new GlobalConfig();
        config.serverActsAsRelay = true;
        config.relayPort = 25581;
        start(config, temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            // HELLO 先于 NAT 检测。发起方补报后立刻请求连接，接待方必须拿到新端点。
            var key = new JsonObject();
            key.addProperty("relayBarrier", true);
            key.add("nat", new NatInfo(NatType.PORT_RESTRICTED_CONE, host, 12345, 12345).toJson());
            first.sendKey(key);
            second.sendKey(key);
            // 控制通道的有序往返，保证接待方的能力协商已结束。
            second.confirm(UUID.randomUUID().toString());
            String id = first.connect(second);
            first.exchange(id);
            var exchange = second.received.poll(5, TimeUnit.SECONDS);
            assertNotNull(exchange);
            assertEquals(12345, exchange.json().get("port").getAsInt());
            first.failure(id);
            var use = second.received.poll(5, TimeUnit.SECONDS);
            assertNotNull(use);
            assertEquals(MessageType.P2P_USE_RELAY, use.type());
            assertTrue(use.hasRid());
            assertTrue(first.received.isEmpty(), "接待方未登记时不得通知请求方发送游戏数据");
            JsonObject reply = new JsonObject();
            reply.addProperty("sessionId", id);
            reply.addProperty("ready", true);
            second.connection.send(use.reply(MessageType.P2P_USE_RELAY, reply, null));
            assertEquals(id, first.receive(MessageType.P2P_USE_RELAY));
        } finally {
            center.stop();
        }
    }

    @Test
    void backupRequiresBothSuccessfulRequestsAndCenterRelayPermission(@TempDir Path temp) throws Exception {
        var config = new GlobalConfig();
        start(config, temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            checkDirectBackup(first, second, true, true, true);
            checkDirectBackup(first, second, true, false, false);
            checkDirectBackup(first, second, false, true, false);
            config.p2pDirectFallback = false;
            checkDirectBackup(first, second, true, true, false);
            config.p2pDirectFallback = true;
            config.serverActsAsRelay = false;
            checkDirectBackup(first, second, true, true, false);
        } finally {
            center.stop();
        }
    }

    private void checkDirectBackup(Peer first, Peer second, boolean a, boolean b, boolean expected) throws Exception {
        String id = first.connect(second);
        first.exchange(id);
        second.exchange(id);
        var from = first.result(id, true);
        var to = second.result(id, true);
        if (a) from.json().addProperty("directFallback", true);
        if (b) to.json().addProperty("directFallback", true);
        var left = first.connection.request(from);
        var right = second.connection.request(to);
        for (var response : List.of(left.get(5, TimeUnit.SECONDS), right.get(5, TimeUnit.SECONDS))) {
            assertTrue(response.json().get("direct").getAsBoolean());
            assertEquals(expected, response.json().has("directFallback"));
            if (expected) assertTrue(response.json().get("directFallback").getAsBoolean());
        }
    }

    @Test
    void bothMustOfferAndLateDirectCannotOverrideRelay(@TempDir Path temp) throws Exception {
        var config = new GlobalConfig();
        config.serverActsAsRelay = true;
        config.relayPort = 25581;
        start(config, temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            String id = first.connect(second);
            assertTrue(first.exchange(id));
            assertTrue(second.exchange(id));
            first.offer(id);
            first.offer(id);
            // 一方重复预备不构成双端预备。另一方直连成功时仍能选择 UDP。
            second.success(id);
            assertTrue(first.confirm(id));

            id = second.connect(first);
            assertTrue(first.exchange(id));
            assertTrue(second.exchange(id));
            first.offer(id);
            second.offer(id);
            assertEquals(id, second.receive(MessageType.P2P_USE_RELAY));
            assertEquals(id, first.receive(MessageType.P2P_USE_RELAY));
            assertFalse(first.confirm(id));
            assertFalse(second.confirm(id));

            // 旧端不支持预备，在原有 P2P_RESULT 失败时仍会给两端下发中转。
            second.reportKey(false);
            id = second.connect(first);
            assertFalse(first.exchange(id));
            assertFalse(second.exchange(id));
            second.failure(id);
            assertEquals(id, first.receive(MessageType.P2P_USE_RELAY));
            assertEquals(id, second.receive(MessageType.P2P_USE_RELAY));

            config.serverActsAsRelay = false;
            second.reportKey(true);
            id = second.connect(first);
            assertFalse(first.exchange(id));
            assertFalse(second.exchange(id));
            first.success(id);
            second.success(id);
        } finally {
            center.stop();
        }
    }

    @Test
    void onlyNegotiatedAlternatePortsReachPeersAndLanIsPrivateByDefault(@TempDir Path temp) throws Exception {
        start(new GlobalConfig(), temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            for (boolean both : List.of(true, false)) {
                first.enableCandidates(true);
                second.enableCandidates(both);
                String session = first.connect(second);
                for (var peer : List.of(first, second)) {
                    var request = peer.prepare(session);
                    assertEquals(both, request.json().has("extraMapping"));
                    assertFalse(request.json().has("lan"));
                    var json = new JsonObject();
                    json.addProperty("sessionId", session);
                    json.addProperty("lanIp", "192.168.12.23");
                    json.addProperty("lanPort", 31001);
                    json.addProperty("extraPort", peer == first ? 31002 : 31001);
                    json.add("nat", new NatInfo(NatType.SYMMETRIC, host, 31001, 31001).toJson());
                    peer.connection.send(request.reply(MessageType.P2P_ENDPOINT_EXCHANGE, json, null));
                }
                for (var peer : List.of(first, second)) {
                    var answer = peer.received.poll(3, TimeUnit.SECONDS);
                    assertNotNull(answer);
                    assertEquals(both && peer == second, answer.json().has("extraPort"));
                    assertFalse(answer.json().has("lanIp") || answer.json().has("lanPort"));
                    peer.success(session);
                }
            }
        } finally {
            center.stop();
        }
    }

    /** 初次失败后，中转建立必须先完成。重试使用独立编号，两端确认不能创建第二个业务会话。 */
    @Test
    void relayUpgradeNeedsBothReadyAndASeparateCoordinatedPunch(@TempDir Path temp) throws Exception {
        start(new GlobalConfig(), temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            first.enableSessionEndpoint(true, true);
            second.enableSessionEndpoint(true, true);
            String parent = first.connect(second);
            first.answer(first.prepare(parent), 31001);
            second.answer(second.prepare(parent), 32001);
            first.checkEndpoint(parent, 32001);
            second.checkEndpoint(parent, 31001);
            first.failure(parent);
            second.acceptRelay(parent);
            first.acceptRelay(parent);
            var left = first.received.poll(7, TimeUnit.SECONDS);
            assertNotNull(left, "中转就绪后应收到新一轮端点准备请求");
            var child = left.json().get("sessionId").getAsString();
            assertNotEquals(parent, child);
            var right = second.prepare(child);
            for (var request : List.of(left, right)) {
                assertEquals(parent, request.json().get("upgradeOf").getAsString());
                assertTrue(request.json().get("ipv6").getAsBoolean());
            }
            first.answer(left, 31002);
            second.answer(right, 32002);
            for (var peer : List.of(first, second)) {
                var exchange = peer.received.poll(3, TimeUnit.SECONDS);
                assertNotNull(exchange);
                assertEquals(parent, exchange.json().get("upgradeOf").getAsString());
                assertEquals(child, exchange.json().get("sessionId").getAsString());
                assertEquals(peer == first ? 32002 : 31002, exchange.json().get("port").getAsInt());
                assertFalse(exchange.json().has("relayPreparation"), "升级不得再次建立中转");
            }
            assertFalse(first.confirm(parent), "旧轮次迟到的成功不能计入重试");
            first.success(child);
            assertTrue(second.confirm(child));
            assertTrue(first.received.isEmpty() && second.received.isEmpty());

            // 一端不支持时不改变原有的中转下发顺序或发起方回执语义。
            second.enableSessionEndpoint(true);
            String mixed = first.connect(second);
            first.answer(first.prepare(mixed), 31003);
            second.answer(second.prepare(mixed), 32003);
            first.checkEndpoint(mixed, 32003);
            second.checkEndpoint(mixed, 31003);
            first.failure(mixed);
            second.acceptRelay(mixed);
            var legacy = first.received.poll(3, TimeUnit.SECONDS);
            assertNotNull(legacy);
            assertFalse(legacy.hasRid());
            assertFalse(legacy.json().has("relayUpgrade"));
        } finally {
            center.stop();
        }
    }

    @Test
    void expiredKeyReportRejectsInsteadOfStartingAnUnverifiedConnection(@TempDir Path temp) throws Exception {
        start(new GlobalConfig(), temp);
        try (Peer requester = new Peer(); Peer silent = new Peer(false)) {
            String id = requester.connect(silent);
            var refusal = requester.received.poll(7, TimeUnit.SECONDS);
            assertNotNull(refusal);
            assertEquals(MessageType.P2P_USE_RELAY, refusal.type());
            assertEquals(id, refusal.json().get("sessionId").getAsString());
            assertTrue(refusal.json().get("rejected").getAsBoolean());
            assertTrue(silent.received.isEmpty());
        } finally {
            center.stop();
        }
    }

    @Test
    void onlyPublicKeysFromThisExchangeMayEnableRelay(@TempDir Path temp) throws Exception {
        start(new GlobalConfig(), temp);
        try (Peer first = new Peer(); Peer second = new Peer()) {
            String id = first.connect(second);
            first.exchange(id);
            second.exchange(id);
            first.failure(id);
            var dial = first.received.poll(3, TimeUnit.SECONDS);
            var host = second.received.poll(3, TimeUnit.SECONDS);
            assertNotNull(dial);
            assertNotNull(host);
            assertArrayEquals(second.publicKey, dial.binary());
            assertArrayEquals(first.publicKey, host.binary());
            assertEquals(KeyFingerprint.ofEncoded(first.publicKey), host.json().get("peerKeyFingerprint").getAsString());
            assertEquals(KeyFingerprint.ofEncoded(second.publicKey), dial.json().get("peerKeyFingerprint").getAsString());
            assertEquals(host.json().get("relayContext"), dial.json().get("relayContext"));
            assertNotEquals(id, UUID.fromString(host.json().get("relayContext").getAsString()).toString());
            assertTrue(dial.json().get("initiator").getAsBoolean());
            assertFalse(host.json().get("initiator").getAsBoolean());

            // 只有指纹的旧报告不能成为中转密文通道。未就绪时只通知拒绝，不能发出裸流量指示。
            JsonObject legacy = new JsonObject();
            legacy.addProperty("fingerprint", KeyFingerprint.ofEncoded(second.publicKey));
            second.connection.send(ControlMessage.of(MessageType.P2P_KEY_REPORT, legacy));
            second.connection.request(ControlMessage.of(MessageType.PING)).get(3, TimeUnit.SECONDS);
            String missing = first.connect(second);
            first.exchange(missing);
            second.exchange(missing);
            first.failure(missing);
            var refusal = first.received.poll(3, TimeUnit.SECONDS);
            assertNotNull(refusal);
            assertTrue(refusal.json().get("rejected").getAsBoolean());
            assertEquals(0, refusal.binary().length);
            assertTrue(second.received.isEmpty());
        } finally {
            center.stop();
        }
    }

    private final class Peer implements AutoCloseable {
        final byte[] publicKey = SessionCrypto.encodePublicKey(SessionCrypto.generateKeyPair());

        void sendKey(JsonObject capabilities) {
            JsonObject key = capabilities.deepCopy();
            key.addProperty("fingerprint", KeyFingerprint.ofEncoded(publicKey));
            connection.send(ControlMessage.of(MessageType.P2P_KEY_REPORT, key, publicKey));
        }

        final UUID id = UUID.randomUUID();
        final ControlClient client = new ControlClient(host, center.boundPort());
        final LinkedBlockingQueue<ControlMessage> received = new LinkedBlockingQueue<>();
        final ControlConnection connection;

        Peer() throws Exception { this(true); }

        Peer(boolean report) throws Exception {
            client.on(MessageType.P2P_KEY_REQUEST, (c, m) -> { });
            client.on(MessageType.P2P_ENDPOINT_EXCHANGE, (c, m) -> received.add(m));
            client.on(MessageType.P2P_USE_RELAY, (c, m) -> received.add(m));
            connection = client.connect();
            JsonObject hello = new JsonObject();
            hello.addProperty("version", Protocol.VERSION);
            hello.addProperty("playerName", "Tester");
            hello.addProperty("clientId", id.toString());
            assertTrue(connection.request(ControlMessage.of(MessageType.HELLO, hello))
                    .get(5, TimeUnit.SECONDS).json().get("accepted").getAsBoolean());
            if (report) reportKey(true);
        }

        void reportKey(boolean accelerated) {
            JsonObject key = new JsonObject();
            if (accelerated) key.addProperty("relayPreparation", true);
            sendKey(key);
        }

        void enableSessionEndpoint() throws Exception {
            enableSessionEndpoint(false);
        }

        void enableCandidates(boolean extra) throws Exception {
            var key = new JsonObject();
            key.addProperty("sessionEndpoint", true);
            key.addProperty("lan", true);
            key.addProperty("extraMapping", extra);
            sendKey(key);
            connection.request(ControlMessage.of(MessageType.PING)).get(3, TimeUnit.SECONDS);
        }

        void enableSessionEndpoint(boolean ipv6) throws Exception {
            enableSessionEndpoint(ipv6, false);
        }

        void enableSessionEndpoint(boolean ipv6, boolean upgrade) throws Exception {
            var key = new JsonObject();
            if (upgrade) key.addProperty("relayUpgrade", true);
            if (ipv6) key.addProperty("ipv6", true);
            key.addProperty("sessionEndpoint", true);
            key.addProperty("relayBarrier", true);
            key.add("nat", new NatInfo(NatType.SYMMETRIC, host, 30000, 30000).toJson());
            sendKey(key);
            connection.request(ControlMessage.of(MessageType.PING)).get(3, TimeUnit.SECONDS);
        }

        void acceptRelay(String session) throws Exception {
            var request = received.poll(3, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals(MessageType.P2P_USE_RELAY, request.type());
            assertEquals(session, request.json().get("sessionId").getAsString());
            assertTrue(request.hasRid(), "开启升级后发起方也要确认中转就绪");
            var ack = new JsonObject();
            ack.addProperty("sessionId", session);
            ack.addProperty("ready", true);
            connection.send(request.reply(MessageType.P2P_USE_RELAY, ack, null));
        }

        ControlMessage prepare(String session) throws Exception {
            var m = received.poll(3, TimeUnit.SECONDS);
            assertNotNull(m);
            assertEquals(MessageType.P2P_ENDPOINT_EXCHANGE, m.type());
            assertEquals(session, m.json().get("sessionId").getAsString());
            assertTrue(m.hasRid(), "中心应先索要本会话实际映射");
            assertTrue(m.json().get("prepareEndpoint").getAsBoolean());
            return m;
        }

        void answer(ControlMessage request, int port) {
            answer(request, port, null);
        }

        void answer(ControlMessage request, int port, String ip6) {
            var json = new JsonObject();
            if (ip6 != null) {
                json.addProperty("ip6", ip6);
                json.addProperty("port6", 32124);
            }
            json.add("sessionId", request.json().get("sessionId"));
            if (request.json().has("upgradeOf")) json.add("upgradeOf", request.json().get("upgradeOf"));
            json.add("nat", new NatInfo(NatType.SYMMETRIC, port == 0 ? "" : host, port, 32123).toJson());
            connection.send(request.reply(MessageType.P2P_ENDPOINT_EXCHANGE, json, null));
        }

        void checkEndpoint(String session, int port) throws Exception {
            var m = received.poll(3, TimeUnit.SECONDS);
            assertNotNull(m);
            assertEquals(MessageType.P2P_ENDPOINT_EXCHANGE, m.type());
            assertEquals(session, m.json().get("sessionId").getAsString());
            assertEquals(port, m.json().get("port").getAsInt());
            assertFalse(m.json().has("ip6"));
            assertFalse(m.json().has("port6"));
            assertTrue(m.json().get("sessionEndpoint").getAsBoolean());
            assertEquals(port == 0, m.json().has("passive"));
        }

        String connect(Peer target) throws Exception {
            JsonObject request = new JsonObject();
            request.addProperty("targetClientId", target.id.toString());
            return connection.request(ControlMessage.of(MessageType.P2P_CONNECT_REQUEST, request))
                    .get(5, TimeUnit.SECONDS).json().get("sessionId").getAsString();
        }

        boolean exchange(String session) throws Exception {
            ControlMessage m = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(m);
            assertEquals(MessageType.P2P_ENDPOINT_EXCHANGE, m.type());
            assertEquals(session, m.json().get("sessionId").getAsString());
            return m.json().has("relayPreparation") && m.json().get("relayPreparation").getAsBoolean();
        }

        String receive(MessageType type) throws Exception {
            ControlMessage m = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(m);
            assertEquals(type, m.type());
            return m.json().get("sessionId").getAsString();
        }

        ControlMessage result(String session, boolean success) {
            JsonObject json = new JsonObject();
            json.addProperty("sessionId", session);
            json.addProperty("success", success);
            return ControlMessage.of(MessageType.P2P_RESULT, json);
        }

        void offer(String session) {
            ControlMessage message = result(session, false);
            message.json().addProperty("relayPrepared", true);
            connection.send(message);
        }

        boolean confirm(String session) throws Exception {
            return connection.request(result(session, true)).get(5, TimeUnit.SECONDS)
                    .json().get("direct").getAsBoolean();
        }

        void success(String session) { connection.send(result(session, true)); }
        void failure(String session) { connection.send(result(session, false)); }
        @Override public void close() { client.close(); }
    }
}
