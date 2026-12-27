package imsng.player_to_player.saveddata;

import imsng.player_to_player.util.ManagedPath;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * 原版共享记录使用原版存档布局。服务器线程只提交不可变副本，单个世界按顺序写盘。
 * 上传者获得确认之前必须完成临时文件强刷及替换，出错时保留待重试的最新一份。
 */
final class DocumentFiles {
    private final Path directory;
    private final Map<String, Write> retry = new LinkedHashMap<>();
    private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);

    DocumentFiles(Path directory) { this.directory = directory.toAbsolutePath().normalize(); }

    private static final class Write {
        private final Path destination;
        private final CompoundTag root = new CompoundTag();
        private final Runnable publish;
        private Path temp;

        Write(Path file, CompoundTag state) {
            this.destination = file;
            root.put("data", state.copy());
            NbtUtils.addCurrentDataVersion(root);
            publish = SavedDataBarrier.guard(destination, this::replace);
        }

        private void replace() {
            try {
                try { Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException failed) { throw new UncheckedIOException(failed); }
        }

        void run() throws IOException {
            ManagedPath.check(destination.getParent());
            ManagedPath.check(destination);
            Files.createDirectories(destination.getParent());
            temp = Files.createTempFile(destination.getParent(), ".p2p-document-", ".tmp");
            try {
                NbtIo.writeCompressed(root, temp);
                try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
                // Windows 短暂持有读取句柄期间，覆盖旧文件可能返回 AccessDenied。
                // 等待只发生在后台，重试时重新经过写入代次检查，不能让延迟的旧版本回滚新存盘。
                for (int attempt = 0; ; attempt++) {
                    try { publish.run(); break; }
                    catch (UncheckedIOException error) {
                        if (!(error.getCause() instanceof AccessDeniedException) || attempt >= 5)
                            throw error;
                        try { Thread.sleep(10L << attempt); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException("世界文档持久化被中断", interrupted);
                        }
                    }
                }
            } finally { Files.deleteIfExists(temp); }
        }
    }

    synchronized CompletableFuture<Void> submit(Map<String, CompoundTag> records) {
        if (records.isEmpty() && !tail.isCompletedExceptionally()) return tail;
        var batch = new LinkedHashMap<String, Write>();
        records.forEach((key, value) -> {
            if (!key.equals("idcounts") && !DocumentMerge.supported(key))
                throw new IllegalArgumentException("非法原版记录路径");
            batch.put(key, new Write(directory.resolve(key + ".dat"), value));
        });
        // retry 仅由同一条有序的 IO 续体访问。相同文档的新副本可代替之前失败的版本。
        tail = tail.handleAsync((done, prior) -> {
            retry.putAll(batch);
            for (var it = retry.values().iterator(); it.hasNext();) {
                try {
                    it.next().run();
                    it.remove();
                } catch (IOException error) { throw new UncheckedIOException(error); }
            }
            return null;
        }, ThreadPools.io());
        return tail;
    }
}
