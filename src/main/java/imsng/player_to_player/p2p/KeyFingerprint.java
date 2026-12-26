package imsng.player_to_player.p2p;

import imsng.player_to_player.util.Sha256;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * P2P 公钥指纹工具。指纹为 X.509 公钥编码的 SHA-256，使用项目共用的 {@link Sha256}。
 * 正式会话必须在控制连接取得有效指纹。UDP 打洞与首次中转分别校验实际收到的公钥。
 * 缺失或非法字段统一返回 null 或 false，调用方不能把无效值当作合法公钥的指纹。
 * <p>
 * 指纹的信任来源是中心。启用原版登录验证或强制离线配对时，中心还会核对同一次
 * 物理服 PLAY 登录的档案。离线兼容模式仍使用自报身份。控制连接本身及中转路由头
 * 不属于本类的保护范围，应用层也不能据此证明某个玩家端在诚实执行世界逻辑。
 * <p>
 * 线程安全：全部为无状态静态方法。
 */
public final class KeyFingerprint {

    /** SHA-256 指纹的十六进制字符数（32 字节 → 64 字符）。 */
    public static final int HEX_CHARS = 64;

    private KeyFingerprint() {
    }

    /** 计算 X.509 编码公钥的指纹（64 位小写 hex）。 */
    public static String ofEncoded(byte[] publicKeyDer) {
        if (publicKeyDer == null) {
            throw new IllegalArgumentException("publicKeyDer 不得为 null");
        }
        return Sha256.hex(publicKeyDer);
    }

    /** 计算密钥对中公钥的指纹（与打洞时经 KEY 包发出的字节完全同源）。 */
    public static String of(KeyPair keyPair) {
        return ofEncoded(SessionCrypto.encodePublicKey(keyPair));
    }

    /** 判定是否形如合法指纹：恰为 64 位十六进制字符（大小写均可）；其余一律 false。 */
    public static boolean isWellFormed(String fingerprint) {
        if (fingerprint == null || fingerprint.length() != HEX_CHARS) {
            return false;
        }
        for (int i = 0; i < HEX_CHARS; i++) {
            char c = fingerprint.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /**
     * 归一化为小写 hex；null / 空白 / 长度或字符非法一律返回 null（= 不可用，调用方降级）。
     * <p>
     * 归一化而非拒绝大小写差异：服务端与客户端可能由不同版本/不同平台拼串，
     * 大小写不属于安全语义，统一小写再比对可避开"仅大小写不同"的假失败。
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!isWellFormed(trimmed)) {
            return null;
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    /**
     * 期望指纹与对端公钥实际指纹是否一致（内部先归一化，返回 false 表示不一致或参数不可用）。
     * <p>
     * 用 {@link MessageDigest#isEqual} 做常量时间比较：认证判定不做数据相关的短路，
     * 避免比对时间泄漏"前缀猜对了多少"（此处虽只是公钥哈希，仍保持认证代码的一致习惯）。
     */
    public static boolean matches(String expectedFingerprint, byte[] peerPublicKeyDer) {
        String expected = normalize(expectedFingerprint);
        if (expected == null || peerPublicKeyDer == null || peerPublicKeyDer.length == 0) {
            return false;
        }
        byte[] expectedBytes = expected.getBytes(StandardCharsets.US_ASCII);
        byte[] actualBytes = ofEncoded(peerPublicKeyDer).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expectedBytes, actualBytes);
    }
}
