package imsng.player_to_player.p2p;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;

import java.security.GeneralSecurityException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RelayFramesTest {
    @Test
    void keyReportsAreBoundedAndCannotLeakMutableArraysOrSurviveReconnect() throws Exception {
        var gate = new P2PKeyGate();
        var peer = UUID.randomUUID();
        byte[] key = SessionCrypto.encodePublicKey(SessionCrypto.generateKeyPair());
        String fingerprint = KeyFingerprint.ofEncoded(key);
        var report = new JsonObject();
        report.addProperty("fingerprint", fingerprint);
        byte[] copy = key.clone();
        assertTrue(gate.reportCapabilities(peer, report, copy));
        copy[0] = 0;
        assertArrayEquals(key, gate.relayKeyFor(peer, fingerprint));
        gate.relayKeyFor(peer, fingerprint)[0] = 0;
        assertArrayEquals(key, gate.relayKeyFor(peer, fingerprint));
        assertNull(gate.relayKeyFor(peer, "0".repeat(64)));
        assertFalse(gate.reportCapabilities(peer, report, copy));
        assertFalse(gate.reportCapabilities(peer, report, new byte[P2PKeyGate.MAX_PUBLIC_KEY_BYTES + 1]));
        assertArrayEquals(key, gate.relayKeyFor(peer, fingerprint));
        assertTrue(gate.reportCapabilities(peer, report));
        assertNull(gate.relayKeyFor(peer, fingerprint));
        assertTrue(gate.reportCapabilities(peer, report, key));
        gate.forget(peer);
        assertNull(gate.relayKeyFor(peer, fingerprint));
    }

    @Test
    void onlyAValidTicketCanOpenAndExchangeBothDirections() throws Exception {
        var a = SessionCrypto.generateKeyPair();
        var b = SessionCrypto.generateKeyPair();
        var id = UUID.randomUUID().toString();
        var context = UUID.randomUUID().toString();
        var fromA = ticket(id, context, SessionCrypto.encodePublicKey(a));
        var fromB = ticket(id, context, SessionCrypto.encodePublicKey(b));
        RelayFrames first = RelayFrames.establish(a, fromB, true);
        RelayFrames second = RelayFrames.establish(b, fromA, false);
        var data = new byte[]{3, 2, 1};
        var wire = first.seal(data, true);
        assertNull(second.open(data));
        var received = second.open(wire);
        assertNotNull(received);
        assertTrue(received.request());
        assertArrayEquals(data, received.data());
        assertNull(second.open(wire), "同一封装不会重复交付");
        assertFalse(first.open(second.seal(new byte[0], false)).request());
        assertThrows(IllegalArgumentException.class, () -> first.seal(new byte[60_001], false));
        assertThrows(GeneralSecurityException.class, () -> RelayFrames.establish(a, ticket(id, id, fromB.binary()), true));
        fromB.json().remove("peerKeyFingerprint");
        assertThrows(GeneralSecurityException.class, () -> RelayFrames.establish(a, fromB, true));
        fromB.json().addProperty("peerKeyFingerprint", KeyFingerprint.of(a));
        assertThrows(GeneralSecurityException.class, () -> RelayFrames.establish(a, fromB, true));
    }

    private static ControlMessage ticket(String session, String context, byte[] encoded) {
        var offer = new JsonObject();
        offer.addProperty("sessionId", session);
        offer.addProperty("relayContext", context);
        offer.addProperty("peerKeyFingerprint", KeyFingerprint.ofEncoded(encoded));
        return ControlMessage.of(MessageType.P2P_USE_RELAY, offer, encoded);
    }
}
