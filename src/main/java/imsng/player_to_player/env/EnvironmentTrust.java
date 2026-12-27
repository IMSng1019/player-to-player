package imsng.player_to_player.env;

import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ManagedPath;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/**
 * 绑定点取玩家在连接界面选定的规范主机和端口，绝不取远端声明的世界名。
 * 另在每个世界保存本次来源，后台预取和升主前的增量也必须来自同一发布者。
 * 自动首次记录不能证明首次连接可信，服主可通过独立渠道给玩家预置公钥指纹。
 */
final class EnvironmentTrust {
    private static final String WORLD_KEY = "environment-publisher.txt";
    private final Path binding;
    private final String expected;
    private final boolean required;

    private EnvironmentTrust(Path binding, String expected, boolean required) {
        this.binding = binding;
        this.expected = expected;
        this.required = required;
    }

    static EnvironmentTrust forLogin(P2PPaths paths, String address, GlobalConfig config) {
        String expected = "";
        if (config.environmentPublisherPins != null && config.environmentPublisherPins.containsKey(address)) {
            String pin = config.environmentPublisherPins.get(address);
            if (pin == null || !pin.matches("[a-fA-F0-9]{64}"))
                throw new IllegalArgumentException("手动指定的环境发布者指纹格式错误");
            expected = pin.toLowerCase(Locale.ROOT);
        }
        return new EnvironmentTrust(paths.publisherBinding(address), expected, config.requireSignedEnvironments);
    }

    void accept(Path world, String issuer) throws IOException {
        synchronized (EnvironmentTrust.class) {
            EnvironmentDirectoryTransaction.validateRoot(binding.getParent());
            Files.createDirectories(binding.getParent());
            Path lock = binding.getParent().resolve("publisher.lock");
            ManagedPath.check(lock);
            try (var channel = FileChannel.open(lock, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                    LinkOption.NOFOLLOW_LINKS); var held = channel.lock()) {
                String known = read(binding);
                String chosen = expected.isEmpty() ? known : expected;
                if (required && issuer.isEmpty()) throw new IOException("该服务器未签署环境清单");
                match(chosen, issuer);
                EnvironmentDirectoryTransaction.validateRoot(world);
                Path active = world.resolve(WORLD_KEY);
                String old = read(active);
                // 轮换必须由玩家本机明确指定。更换世界目录不能改变同一地址的既有身份。
                if (expected.isEmpty()) match(old, issuer);
                if (!issuer.isEmpty()) {
                    if (!issuer.equals(known)) save(binding, issuer);
                    if (!issuer.equals(old)) save(active, issuer);
                }
            }
        }
    }

    static void verifyActive(Path world, String issuer) throws IOException {
        EnvironmentDirectoryTransaction.validateRoot(world);
        match(read(world.resolve(WORLD_KEY)), issuer);
    }

    private static void match(String expected, String actual) throws IOException {
        if (!actual.isEmpty() && !actual.matches("[a-f0-9]{64}")) throw new IOException("环境签名指纹无效");
        if (!expected.isEmpty() && !expected.equals(actual))
            throw new IOException("环境发布者已更换或签名丢失，已停止安装。请与服主核对指纹后再更新本机配置。");
    }

    private static String read(Path file) throws IOException {
        ManagedPath.check(file);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return "";
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != 64)
            throw new IOException("本机环境信任记录损坏");
        String value = Files.readString(file);
        if (!value.matches("[a-f0-9]{64}")) throw new IOException("本机环境信任记录格式无效");
        return value;
    }

    private static void save(Path file, String fingerprint) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), ".publisher-", ".tmp");
        try {
            Files.writeString(tmp, fingerprint);
            try (var channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) { channel.force(true); }
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }

    private record Review(String snapshotId, String publisher, Map<String,String> files,
                          Set<String> added, Set<String> changed, Set<String> removed) { }

    /** 仅记录可执行依赖的相对路径和哈希，便于撤包或回退时核对，不记录配置内容与账号参数。 */
    static void recordChanges(Path world, EnvSyncClient.PairResult pair, String issuer) throws IOException {
        Path file = world.resolve("environment-review.json");
        EnvironmentDirectoryTransaction.validateRoot(world);
        ManagedPath.check(file);
        ManagedPath.check(file.resolveSibling("environment-review.json.tmp"));
        Map<String,String> old = Map.of();
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= 32L * 1024 * 1024) {
            try {
                Review previous = JsonUtil.readFile(file, Review.class);
                if (previous != null && previous.files() != null) {
                    if (pair.snapshotId().equals(previous.snapshotId()) && issuer.equals(previous.publisher())) return;
                    old = Map.copyOf(previous.files());
                }
            } catch (RuntimeException damaged) {
                // 变更报告不参与信任判定。报告损坏时重建，不借此放宽公钥验证。
            }
        }
        var files = new TreeMap<String,String>();
        index(files, "primary/", pair.primaryManifest());
        index(files, "render/", pair.secondaryManifest());
        Set<String> removed = new TreeSet<>(old.keySet()), added = new TreeSet<>(), changed = new TreeSet<>();
        for (var entry : files.entrySet()) {
            String path = entry.getKey();
            if (!removed.remove(path)) added.add(path);
            else if (!entry.getValue().equals(old.get(path))) changed.add(path);
        }
        JsonUtil.writeFileAtomic(file, new Review(pair.snapshotId(), issuer, files, added, changed, removed));
    }

    private static void index(Map<String,String> files, String prefix, EnvironmentManifest manifest) {
        manifest.files().forEach((name, entry) -> {
            if (EnvironmentUploadStore.isCode(name)) files.put(prefix + name, entry.sha256());
        });
    }
}
