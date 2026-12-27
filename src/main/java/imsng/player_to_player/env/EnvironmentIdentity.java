package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.env.ModPrefixResolver.Target;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.Sha256;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * 仅中心持有环境发布密钥。签名绑定快照、目标角色和整个分页清单摘要，独立于玩家的
 * P2P 会话密钥。使用 JDK 17 的 Ed25519 实现；中转可传递文件但不能代签发布内容。
 */
public final class EnvironmentIdentity {
    private static final String ALGORITHM = "Ed25519";
    private final KeyPair pair;
    private record Saved(String publicKey, String privateKey) { }

    private EnvironmentIdentity(KeyPair pair) { this.pair = pair; }

    public String fingerprint() { return Sha256.hex(pair.getPublic().getEncoded()); }

    public static synchronized EnvironmentIdentity open(Path path) throws IOException {
        Path file = path.toAbsolutePath().normalize();
        EnvironmentDirectoryTransaction.validateRoot(file.getParent());
        Files.createDirectories(file.getParent());
        ManagedPath.check(file);
        Path lock = file.resolveSibling(file.getFileName() + ".lock");
        ManagedPath.check(lock);
        try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS); var lease = channel.lock()) {
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                var generated = KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
                var data = new Saved(encode(generated.getPublic()),encode(generated.getPrivate()));
                // 临时文件与密钥同目录。已有文件损坏只能由服主恢复，不自动生成另一个身份。
                Path tmp = Files.createTempFile(file.getParent(), ".publisher-", ".tmp");
                try {
                    Files.writeString(tmp, JsonUtil.GSON.toJson(data));
                    try (var sink = FileChannel.open(tmp, StandardOpenOption.WRITE)) { sink.force(true); }
                    try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE); }
                    catch (AtomicMoveNotSupportedException unsupported) { Files.move(tmp, file); }
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 4096)
                throw new IOException("环境身份文件异常，需从备份恢复");
            var saved = JsonUtil.readFile(file, Saved.class);
            var factory = KeyFactory.getInstance(ALGORITHM);
            var key = factory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(saved.privateKey())));
            var identity = new EnvironmentIdentity(new KeyPair(decode(saved.publicKey()), key));
            var test = new JsonObject();
            test.addProperty("snapshotId", "0".repeat(64));
            test.addProperty("filteredHash", "0".repeat(64));
            identity.sign(test, null);
            verify(test, null);
            return identity;
        } catch (GeneralSecurityException | RuntimeException invalid) {
            // 解析器异常可能包含输入片段，日志中不得打印任何密钥原文。
            throw new IOException("无法校验环境发布密钥，请检查文件权限或恢复原密钥");
        }
    }

    private static String encode(Key key) { return Base64.getEncoder().encodeToString(key.getEncoded()); }

    private static PublicKey decode(String encoded) throws GeneralSecurityException {
        return KeyFactory.getInstance(ALGORITHM).generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(encoded)));
    }

    private static byte[] message(JsonObject header, Target target) throws IOException {
        String id = JsonUtil.getString(header,"snapshotId","");
        String hash = JsonUtil.getString(header,"filteredHash","");
        if (!id.matches("[0-9a-f]{64}") || !hash.matches("[0-9a-f]{64}"))
            throw new IOException("签名清单摘要格式错误");
        return ("player_to_player/environment/v1\n" + (target == null ? "PUBLIC" : target.name())
                + "\n" + id + "\n" + hash).getBytes(StandardCharsets.US_ASCII);
    }

    void sign(JsonObject header, Target target) throws IOException {
        try {
            var signer = Signature.getInstance(ALGORITHM);
            signer.initSign(pair.getPrivate());
            signer.update(message(header, target));
            header.addProperty("publisherKey", encode(pair.getPublic()));
            header.addProperty("publisherSignature", Base64.getEncoder().encodeToString(signer.sign()));
        } catch (GeneralSecurityException failed) {
            throw new IOException("无法签署环境清单", failed);
        }
    }

    static String verify(JsonObject header, Target target) throws IOException {
        if (!header.has("publisherKey") && !header.has("publisherSignature")) return "";
        String key = JsonUtil.getString(header, "publisherKey", "");
        String signature = JsonUtil.getString(header, "publisherSignature", "");
        if (key.isEmpty() || signature.isEmpty() || key.length() > 256 || signature.length() > 256)
            throw new IOException("环境发布者签名不完整");
        try {
            var signer = Signature.getInstance(ALGORITHM);
            var publicKey = decode(key);
            signer.initVerify(publicKey);
            signer.update(message(header, target));
            if (!signer.verify(Base64.getDecoder().decode(signature))) throw new IOException("环境发布者签名不匹配");
            return Sha256.hex(publicKey.getEncoded());
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IOException("环境发布者公钥或签名无效", invalid);
        }
    }
}
