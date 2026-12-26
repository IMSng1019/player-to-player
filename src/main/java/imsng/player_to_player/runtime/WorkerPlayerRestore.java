package imsng.player_to_player.runtime;

import imsng.player_to_player.group.PlayerStateNbt;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * 每个计算进程持有一份本组成员的首次登录记录。冷启动时，只有房主在启动前已经安装过权威
 * 存档，副客户端首次连入必须向中心读取。后续同一成员断线重连时，优先保留本进程中较新的
 * 原版保存结果。退出组再加入或更换计算进程则重新校验，不能让旧目录中的背包复活。
 */
final class WorkerPlayerRestore {
    private final Map<UUID, CompletableFuture<Void>> installed = new HashMap<>();

    synchronized void retainMembers(Set<UUID> members) {
        installed.keySet().retainAll(members);
    }

    /** 仅在本次接管的玩家文件全部原子替换成功后调用。 */
    synchronized void adopted(Set<UUID> players) {
        for (UUID player : players) installed.put(player, CompletableFuture.completedFuture(null));
    }

    synchronized CompletableFuture<Void> prepare(UUID player, Path dir, Callable<CompoundTag> load,
                                                  Executor executor) {
        var existing = installed.get(player);
        if (existing != null) return existing.copy();
        var result = new CompletableFuture<Void>();
        installed.put(player, result);
        try {
            executor.execute(() -> {
                try {
                    writeIfCurrent(player, dir, load.call(), result);
                    result.complete(null);
                } catch (Exception error) {
                    if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                    synchronized (this) { installed.remove(player, result); }
                    result.completeExceptionally(error);
                }
            });
        } catch (RuntimeException error) {
            installed.remove(player, result);
            result.completeExceptionally(error);
        }
        return result.copy();
    }

    private void writeIfCurrent(UUID player, Path dir, CompoundTag tag, CompletableFuture<Void> token)
            throws IOException {
        PlayerStateNbt.verifyIdentity(tag, player);
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".p2p-login-", ".tmp");
        try {
            NbtIo.writeCompressed(tag, tmp);
            synchronized (this) {
                // 账号可能已离组、重新入组或由本轮 COMMIT 安装。迟到回复不能替换其新存档。
                if (installed.get(player) != token) throw new IOException("玩家恢复请求已失效");
                imsng.player_to_player.group.PlayerProgress.install(dir.getParent(), player, tag);
                Files.move(tmp, dir.resolve(player + ".dat"),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
