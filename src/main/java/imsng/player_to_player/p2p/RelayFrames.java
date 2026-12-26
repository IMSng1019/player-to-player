package imsng.player_to_player.p2p;

import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.util.JsonUtil;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * 中转只传递密文和路由头。业务数据与换路请求均须经过已有 SessionCrypto 认证。
 * 直接打洞的备用路径和原 UDP 通道共用同一会话；首次就走中转时则由中心指定独立上下文，
 * 避免复用之前可能已经发送过数据的打洞实例。中心控制连接仍是指纹与分配结果的信任来源。
 */
final class RelayFrames {
    static final int MAX_ENVELOPE = 65_535;
    private static final byte DATA = 4;
    private static final byte RETRY = 5;
    private final SessionCrypto crypto;

    RelayFrames(SessionCrypto crypto) {
        this.crypto = Objects.requireNonNull(crypto);
    }

    /** 首次中转必须有本轮对应的真实公钥与登记指纹。缺失或不一致时不能交付明文通道。 */
    static RelayFrames establish(KeyPair own, ControlMessage message, boolean initiator)
            throws GeneralSecurityException {
        var json = message.json();
        UUID session = P2PSessions.parseUuid(JsonUtil.getString(json, "sessionId", ""));
        UUID context = P2PSessions.parseUuid(JsonUtil.getString(json, "relayContext", ""));
        String expected = JsonUtil.getString(json, "peerKeyFingerprint", "");
        byte[] peer = message.binary();
        if (own == null || session == null || context == null || context.equals(session)
                || peer.length > P2PKeyGate.MAX_PUBLIC_KEY_BYTES || !KeyFingerprint.matches(expected, peer)) {
            throw new GeneralSecurityException("中转凭据缺失或不一致");
        }
        return new RelayFrames(SessionCrypto.establish(own, peer, context.toString(), initiator));
    }

    byte[] seal(byte[] data, boolean request) {
        if (data == null || data.length > P2PChannel.MAX_PAYLOAD_BYTES)
            throw new IllegalArgumentException("中转载荷长度不合法");
        byte[] frame = new byte[1 + data.length];
        frame[0] = request ? RETRY : DATA;
        System.arraycopy(data, 0, frame, 1, data.length);
        try {
            return crypto.encrypt(frame);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("中转帧加密失败", error);
        }
    }

    record Packet(boolean request, byte[] data) { }

    /** 先通过认证和会话内的去重，再解读私有帧类型。中转 JSON 本身不能触发路径变更。 */
    Packet open(byte[] envelope) {
        if (envelope == null || envelope.length == 0 || envelope.length > MAX_ENVELOPE) return null;
        try {
            byte[] frame = crypto.decrypt(envelope);
            if (frame.length == 0 || frame.length > P2PChannel.MAX_PAYLOAD_BYTES + 1
                    || (frame[0] != DATA && frame[0] != RETRY)) return null;
            return new Packet(frame[0] == RETRY, Arrays.copyOfRange(frame, 1, frame.length));
        } catch (GeneralSecurityException invalid) {
            return null;
        }
    }
}
