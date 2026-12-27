package imsng.player_to_player.client.session;

import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.env.*;
import imsng.player_to_player.netproto.*;
import imsng.player_to_player.runtime.WorkerProcess;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 每个正式游戏会话的环境后台服务。新版本只下载到 pending，不覆写运行中的环境；
 * 重新连接会再次走预检和独立运行目录安装。主客户端配置上传采用文件基础哈希，
 * 冲突文件保留在本地且显示提示，绝不把未知存档数据纳入通用文件同步。
 */
public final class EnvironmentLiveUpdates {
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/env-live");
    private static volatile Session active;
    private EnvironmentLiveUpdates() { }

    public static synchronized void start(ControlClient handlers, ControlConnection connection,
                                           Path folder, EnvironmentPreflightInfo info,
                                           EnvSyncClient.PairResult installed) {
        stop();
        Session session = new Session(connection, folder, info, installed);
        active = session;
        handlers.on(MessageType.ENV_CHANGED, (conn, message) -> {
            if (active != session) return;
            try { session.changed(EnvironmentPreflightInfo.fromJson(message.json())); }
            catch (RuntimeException invalid) { LOGGER.warn("忽略无效的环境更新通知", invalid); }
        });
        // 捕获本次会话，不能在旧 worker 停止时通过全局 active 把旧世界文件回传给新服务器。
        WorkerProcess.setStoppedFlush(path -> flushSession(session, path));
        WorkerProcess.setDocumentFlush(path -> CompletableFuture.runAsync(() -> {
            try { session.upload(path, true, true); }
            catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
        }, ThreadPools.io()));
        session.timer = ThreadPools.scheduler().scheduleWithFixedDelay(session::tick, 10, 10, TimeUnit.SECONDS);
    }

    public static synchronized void stop() {
        Session session = active;
        active = null;
        if (session != null && session.timer != null) session.timer.cancel(false);
    }

    /** 子进程完成停服存盘后调用；future 完成前父会话仍保持连接，覆盖停服时修改的配置。 */
    public static CompletableFuture<Void> flushRuntime(Path runtime) {
        Session session = active;
        if (session == null || runtime == null) return CompletableFuture.completedFuture(null);
        return flushSession(session, runtime);
    }

    private static CompletableFuture<Void> flushSession(Session session, Path runtime) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        ThreadPools.startBlocking("environment-final-upload", () -> {
            try { session.upload(runtime, true); done.complete(null); }
            catch (Exception failure) {
                if (active == session) notifyPlayer("停服环境回传未完成，请保留本机运行目录并检查日志。");
                done.completeExceptionally(failure);
            }
        });
        return done;
    }

    private static final class Session {
        final ControlConnection connection;
        final Path folder;
        final EnvironmentPreflightInfo initial;
        final EnvironmentUploads uploads;
        final AtomicBoolean polling = new AtomicBoolean();
        final AtomicBoolean downloading = new AtomicBoolean();
        final AtomicReference<EnvironmentPreflightInfo> desired = new AtomicReference<>();
        volatile String preparedHash = "";
        volatile ScheduledFuture<?> timer;

        Session(ControlConnection connection, Path folder, EnvironmentPreflightInfo info,
                EnvSyncClient.PairResult installed) {
            this.connection = connection;
            this.folder = folder;
            this.initial = info;
            this.uploads = new EnvironmentUploads(() -> Objects.requireNonNullElse(
                    WorkerProcess.installedManifest(), installed.primaryManifest()), info.worldPath(),
                    EnvironmentLiveUpdates::notifyPlayer);
        }

        void tick() {
            if (active != this || !connection.isOpen() || !polling.compareAndSet(false, true)) return;
            ThreadPools.startBlocking("environment-update", () -> {
                try {
                    // 周期查询覆盖客户端刚注册处理器前丢失的通知，不依赖某一次推送必达。
                    ControlMessage reply = connection.request(ControlMessage.of(MessageType.ENV_CHANGED))
                            .get(20, TimeUnit.SECONDS);
                    if (reply.type() == MessageType.ENV_CHANGED) changed(EnvironmentPreflightInfo.fromJson(reply.json()));
                    if (active == this && WorkerProcess.isManagedWorld()) upload(WorkerProcess.currentDirectory(), false);
                } catch (Exception failure) {
                    if (active == this) LOGGER.warn("后台环境检查暂未完成，将在下次检查重试: {}", failure.toString());
                } finally { polling.set(false); }
            });
        }

        void changed(EnvironmentPreflightInfo info) {
            if (active != this || !info.ready() || !info.worldName().equals(initial.worldName())
                    || !info.worldPath().equals(initial.worldPath())
                    || info.runtimeHash().equals(initial.runtimeHash()) || info.runtimeHash().equals(preparedHash)) return;
            desired.set(info);
            if (!downloading.compareAndSet(false, true)) return;
            ThreadPools.startBlocking("environment-download-update", () -> {
                try {
                    EnvironmentPreflightInfo next;
                    while (active == this && (next = desired.getAndSet(null)) != null) {
                        EnvSyncClient.forWorld(connection, NodeContext.get().config(), next).syncWorld(
                                folder, next.snapshotId(), true,
                                () -> active == this && connection.isOpen()).join();
                        if (active != this) return;
                        preparedHash = next.runtimeHash();
                        notifyPlayer("已预取服务器环境更新，当前组继续使用原版本。所有旧组退出后，新连接将使用更新版本。");
                    }
                } catch (Exception failure) {
                    if (active == this) LOGGER.warn("新环境暂存失败，保留正在使用的版本: {}", failure.toString());
                } finally {
                    downloading.set(false);
                    EnvironmentPreflightInfo next = desired.get();
                    if (next != null && active == this) changed(next);
                }
            });
        }

        /** 路径相同不代表还是同一子服，取代次并跨越每次网络等待检查。 */
        void upload(Path runtime, boolean stopped) throws Exception {
            upload(runtime, stopped, false);
        }

        void upload(Path runtime, boolean stopped, boolean documentsOnly) throws Exception {
            UUID generation = WorkerProcess.currentRuntimeId();
            Path save = WorkerProcess.currentSaveDirectory();
            ControlConnection target = WorkerProcess.uploadConnection();
            UUID merge = WorkerProcess.retiredMerge();
            if (generation == null || target == null || !ownsRuntime(runtime)) {
                if (documentsOnly) throw new java.io.IOException("交接期间计算实例已变更");
                return;
            }
            java.util.function.BooleanSupplier sameWorker = () ->
                    generation.equals(WorkerProcess.currentRuntimeId()) && ownsRuntime(runtime)
                    && Objects.equals(save, WorkerProcess.currentSaveDirectory());
            java.util.function.BooleanSupplier canSend = () -> target == WorkerProcess.uploadConnection() && target.isOpen()
                    && Objects.equals(merge, WorkerProcess.retiredMerge());
            if (documentsOnly) uploads.flushDocuments(target, generation, runtime, save, sameWorker, canSend);
            else if (stopped) uploads.flush(target, generation, runtime, save, merge, sameWorker, canSend);
            else if (merge == null) uploads.poll(target, generation, runtime, save, sameWorker, canSend);
        }

        private boolean ownsRuntime(Path runtime) {
            Path actual = WorkerProcess.currentDirectory();
            Path actualFolder = WorkerProcess.currentWorldFolder();
            return active == this && runtime != null && actual != null && actualFolder != null
                    && connection == WorkerProcess.connection()
                    && folder.toAbsolutePath().normalize().equals(actualFolder.toAbsolutePath().normalize())
                    && runtime.toAbsolutePath().normalize().equals(actual.toAbsolutePath().normalize());
        }
    }

    private static void notifyPlayer(String message) {
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.player != null) minecraft.player.displayClientMessage(Component.literal(message), false);
        });
    }
}
