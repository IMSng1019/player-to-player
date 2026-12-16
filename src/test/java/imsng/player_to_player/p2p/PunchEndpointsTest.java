package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 纯地址校验，不连接任何私网或公网设备。 */
class PunchEndpointsTest {
    @Test
    void publicFieldsCannotReintroduceUnnegotiatedPrivateAddresses() {
        var broker = new InetSocketAddress("192.0.2.7", 31000);
        assertNull(PunchEndpoints.mappedIpv4("10.24.1.2", 32002, broker));
        assertNull(PunchEndpoints.mappedIpv4("169.254.1.2", 32002, broker));
        assertNull(PunchEndpoints.mappedIpv4("127.0.0.1", 32002, broker));
        assertNotNull(PunchEndpoints.mappedIpv4("192.0.2.1", 32002, broker));
    }

    @Test
    void onlyTheCurrentPortAndSamePrivatePrefixCanBeOffered() {
        var first = new InetSocketAddress("192.168.42.31", 30101);
        var second = new InetSocketAddress("192.168.42.32", 30202);
        var local = PunchEndpoints.localCandidate(first, 32001);
        assertNotNull(local);
        assertEquals(first.getAddress(), local.getAddress());
        assertEquals(32001, local.getPort());
        assertTrue(PunchEndpoints.possibleLan(first, second));
        assertTrue(PunchEndpoints.samePrivateNetwork(second, local));
        assertFalse(PunchEndpoints.samePrivateNetwork(first, local));
        assertFalse(PunchEndpoints.samePrivateNetwork(new InetSocketAddress("192.168.41.32", 30102), local));
        var egress = new InetSocketAddress("192.0.2.1", 30001);
        assertTrue(PunchEndpoints.possibleLan(egress, new InetSocketAddress("192.0.2.1", 30002)));
        assertFalse(PunchEndpoints.possibleLan(egress, new InetSocketAddress("192.0.2.2", 30002)));
        assertFalse(PunchEndpoints.possibleLan(egress, null));
        assertNull(PunchEndpoints.localCandidate(egress, 32001));

        // 没有任何公网映射时，已获双方许可的 LAN 仍可单独工作。
        var nat = new NatInfo(NatType.UNKNOWN, "", 0, 32001);
        var endpoints = new PunchEndpoints(nat, null, 32003, local);
        assertTrue(endpoints.available());
        assertEquals(0, endpoints.extraPort());
        var offer = new JsonObject();
        endpoints.appendCandidates(offer, false);
        assertEquals(0, offer.size());
        endpoints.appendCandidates(offer, true);
        assertEquals(local, PunchEndpoints.readLan(offer));
        assertNull(new PunchEndpoints(NatInfo.UNKNOWN, null, 0, local).lan());
    }

    @Test
    void invalidAddressesAndOutOfRangePortsAreNeverPrivateCandidates() {
        var json = new JsonObject();
        json.addProperty("lanPort", 32001);
        for (var host : List.of("::1", "127.0.0.1", "localhost", "169.254.1.1", "192.0.2.2", "10.0.0.0",
                "192.168.1.255", "100.64.0.1", "172.32.1.2", "239.0.0.1", "10.1.2.3:8080")) {
            json.addProperty("lanIp", host);
            assertNull(PunchEndpoints.readLan(json));
        }
        json.addProperty("lanIp", "172.16.1.2");
        var nat = new NatInfo(NatType.SYMMETRIC, "192.0.2.1", 32001, 32002);
        for (var port : List.of(0, -1, 53, 1023, 65536)) {
            json.addProperty("lanPort", port);
            assertNull(PunchEndpoints.readLan(json));
            assertEquals(0, new PunchEndpoints(nat, null, port, null).extraPort());
        }
        assertEquals(0, new PunchEndpoints(nat, null, 32001, null).extraPort());
        assertEquals(32003, new PunchEndpoints(nat, null, 32003, null).extraPort());
    }
}
