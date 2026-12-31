package imsng.player_to_player.runtime;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.ExitBundle;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.group.ExitTransactionClient;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.JsonUtil;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 子进程停止后的退出尾部先保存到本机独占文件，再通知父进程；子 JVM 退出不会丢失尾部。 */
final class WorkerExitBundleStore {
    private static final int MAX_PAYLOAD = 64 * 1024 * 1024;
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("player_to_player/worker");
    private WorkerExitBundleStore() { }
    static void write(Path file, ExitBundle bundle) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW)))) {
            out.writeInt(1);
            byte[] manifest = bundle.manifest().toJson().toString().getBytes(StandardCharsets.UTF_8);
            bytes(out, manifest);
            out.writeInt(bundle.playerIds().size());
            for (UUID player : bundle.playerIds()) { out.writeUTF(player.toString()); bytes(out, bundle.playerData(player)); }
            out.writeInt(bundle.writtenChunks().size());
            for (ChunkKey chunk : bundle.writtenChunks()) { out.writeUTF(chunk.asString()); bytes(out, bundle.chunkData(chunk)); }
        }
        try (var channel = java.nio.channels.FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
    static ExitBundle read(Path file) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)))) {
            ExitManifest manifest = readManifest(in);
            Map<UUID, byte[]> players = new HashMap<>();
            int count = boundedCount(in.readInt());
            for (int i = 0; i < count; i++) players.put(UUID.fromString(in.readUTF()), bytes(in));
            Map<ChunkKey, byte[]> chunks = new HashMap<>();
            count = boundedCount(in.readInt());
            for (int i = 0; i < count; i++) chunks.put(ChunkKey.parse(in.readUTF()), bytes(in));
            if (in.read() != -1) throw new IOException("退出尾部含多余数据");
            return new ExitBundle(manifest, players, chunks);
        }
    }
    private static ExitManifest readManifest(DataInputStream in) throws IOException {
        if (in.readInt() != 1) throw new IOException("未知退出尾部格式");
        return ExitManifest.fromJson(JsonUtil.parseObject(new String(bytes(in), StandardCharsets.UTF_8)));
    }

    /**
     * 原版停服后仍有后台线程组装退出包，只有子进程真正结束才可判定不会再产生新文件。
     * 有些模组会在这里直接结束 JVM（甚至返回 0）。若 IPC 没有先交付，最后核对一次原子
     * 发布的文件。缺失、写了一半或属于其他清单都按未确认处理，不能据此删除或重放旧包。
     */
    static CompletableFuture<ExitBundle> publication(Path file, ExitManifest expected,
                                                     CompletableFuture<ExitBundle> announced,
                                                     CompletableFuture<?> processExit) {
        var result = announced.copy();
        if (!result.isDone()) {
            processExit.thenRunAsync(() -> {
                if (result.isDone()) return;
                try {
                    result.complete(read(file));
                } catch (IOException | RuntimeException failure) {
                    result.completeExceptionally(new IOException("计算进程已退出，无法读取完整的本机退出包", failure));
                }
            }, imsng.player_to_player.util.ThreadPools.io());
        }
        return result.thenApply(bundle -> {
            if (!expected.equals(bundle.manifest()))
                throw new IllegalStateException("最终退出包与本次清单不一致");
            return bundle;
        });
    }

    /** 只读文件头，避免扫描历史退出包时再次将所有区块解压或载入内存。 */
    private static ExitManifest header(Path file) throws IOException {
        RuntimeInstallation.requireNoLinks(file);
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)))) {
            return readManifest(in);
        }
    }

    /** 文件名使用运行实例 ID，事务使用 shutdownId，两者不能混用。删除前再次核对整份清单。 */
    static void discardCommitted(Path file, ExitManifest expected) {
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && expected.equals(header(file))) Files.delete(file);
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("退出包未能移除，下次启动核实后重试: {}", expected.shutdownId(), failure);
        }
    }

    static void acceptStatus(Path file, ExitManifest expected, ControlMessage reply) {
        if (reply.type() != MessageType.EXIT_STATUS || !JsonUtil.getBoolean(reply.json(), "accepted", false)
                || !ExitTransactionClient.confirmsPayload(reply.json()) || !reply.json().has("manifest")) return;
        if (expected.equals(ExitManifest.fromJson(reply.json().getAsJsonObject("manifest"))))
            discardCommitted(file, expected);
    }

    /** 兼容旧客户端留下的退出包。串行查询限制中心压力，网络故障交给下一次启动重试。 */
    static void retryCommitted(Path root, UUID clientId, Path active, ControlConnection remote, BooleanSupplier current) {
        try (var files = Files.newDirectoryStream(root, "exit-*.bin")) {
            for (Path file : files) {
                if (!current.getAsBoolean() || !remote.isOpen()) return;
                if (file.equals(active) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || !file.getFileName().toString().matches("exit-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.bin")) continue;
                ExitManifest expected;
                try { expected = header(file); }
                catch (IOException | RuntimeException invalid) {
                    LOGGER.warn("保留无法验证的历史退出包: {}", file.getFileName());
                    continue;
                }
                if (!clientId.equals(expected.clientId())) continue;
                JsonObject request = new JsonObject();
                request.addProperty("shutdownId", expected.shutdownId().toString());
                ControlMessage reply = remote.request(ControlMessage.of(MessageType.EXIT_STATUS, request)).get(20, TimeUnit.SECONDS);
                if (current.getAsBoolean()) acceptStatus(file, expected, reply);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            LOGGER.warn("历史退出状态暂不可验证，保留本地退出包: {}", failure.toString());
        }
    }
    private static int boundedCount(int count) throws IOException {
        if (count < 0 || count > 1_000_000) throw new IOException("退出尾部记录数非法"); return count;
    }
    private static void bytes(DataOutputStream out, byte[] bytes) throws IOException { out.writeInt(bytes.length); out.write(bytes); }
    private static byte[] bytes(DataInputStream in) throws IOException {
        int size = in.readInt(); if (size < 0 || size > MAX_PAYLOAD) throw new IOException("退出尾部长度非法");
        byte[] bytes = in.readNBytes(size); if (bytes.length != size) throw new EOFException(); return bytes;
    }
}
