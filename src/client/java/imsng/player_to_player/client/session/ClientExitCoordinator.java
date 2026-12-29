package imsng.player_to_player.client.session;

import imsng.player_to_player.client.group.WorldSwitcher;
import imsng.player_to_player.client.mixin.PauseScreenAccessor;
import imsng.player_to_player.group.ExitBundle;
import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.group.ExitTransactionClient;
import imsng.player_to_player.util.DiagnosticThrottle;
import imsng.player_to_player.util.ThreadPools;
import imsng.player_to_player.runtime.WorkerProcess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.Connection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 客户端主客户端退出屏障。
 * <p>
 * Mixin 只负责询问“是否取消本次原版调用”；完整流程在后台执行，渲染线程保持原版
 * 进度界面可响应。正常退出等待中心回执，失联时隔离保留本地副本并报告未提交。
 */
public final class ClientExitCoordinator {

    private static final Logger LOGGER =
            LoggerFactory.getLogger("player_to_player/client-exit");

    private static final AtomicBoolean ACTIVE = new AtomicBoolean();
    private static final AtomicBoolean BYPASS_DISCONNECT = new AtomicBoolean();
    private static final AtomicBoolean BYPASS_STOP = new AtomicBoolean();
    private static final AtomicBoolean BYPASS_PAUSE_DISCONNECT = new AtomicBoolean();
    private static final AtomicBoolean CLOSE_PROCESS_REQUESTED = new AtomicBoolean();

    private static volatile CompletableFuture<ExitBundle> bundleFuture;
    private static volatile GameDisconnect pendingDisconnect;

    /** 一次退出只清理本次游戏连接。原版断线回调和等待保存的后台线程共用完成信号。 */
    private static final class GameDisconnect {
        final ProgressScreen progress = new ProgressScreen(true);
        final Connection connection;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        boolean running; // 只在渲染线程读写，避免原版清理期间重入自身。

        GameDisconnect(Minecraft minecraft) {
            var listener = minecraft.getConnection();
            connection = listener == null ? null : listener.getConnection();
        }
    }

    private ClientExitCoordinator() {
    }

    private enum ExitKind {
        DIRECT_DISCONNECT,
        CLOSED_CONNECTION,
        PAUSE_DISCONNECT,
        STOP
    }

    /** @return true 表示 Mixin 必须取消本次原版 disconnect。 */
    public static boolean interceptDisconnect(Minecraft minecraft, Screen targetScreen) {
        if (BYPASS_DISCONNECT.getAndSet(false)) {
            return false;
        }
        if (ACTIVE.get()) {
            // 控制链路先丢失时，计算服可能在隔离存档落盘之前就关闭游戏通道。此时继续
            // 拦截原版清理会让 ClientLevel 每刻重复处理一次断线。只清掉本次已关闭的
            // 游戏连接，保存进度、控制会话与计算服仍交给原退出流程收尾。
            GameDisconnect step = pendingDisconnect;
            if (step != null && minecraft.isSameThread() && !step.running && !step.done.isDone()
                    && minecraft.screen == step.progress && step.connection != null && !step.connection.isConnected()
                    && minecraft.getConnection() != null && minecraft.getConnection().getConnection() == step.connection) {
                try { disconnectGame(minecraft, targetScreen, step, ExitKind.CLOSED_CONNECTION); }
                catch (RuntimeException error) { LOGGER.warn("清理已关闭的游戏连接失败，继续保存计算服", error); }
            }
            return true;
        }
        if (WorldSwitcher.isSwitching() || !isManagedWorld(minecraft)) {
            return false;
        }
        CLOSE_PROCESS_REQUESTED.set(false);
        var listener = minecraft.getConnection();
        boolean alreadyClosed = listener != null && !listener.getConnection().isConnected();
        start(minecraft, targetScreen, alreadyClosed ? ExitKind.CLOSED_CONNECTION : ExitKind.DIRECT_DISCONNECT);
        return true;
    }

    /** 暂停菜单必须在 ClientLevel.disconnect() 之前拦截。 */
    public static boolean interceptPauseDisconnect(PauseScreen pauseScreen) {
        WorldSession.manualLeave();
        if (BYPASS_PAUSE_DISCONNECT.getAndSet(false)) {
            return false;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (ACTIVE.get()) {
            return true;
        }
        if (WorldSwitcher.isSwitching() || !isManagedWorld(minecraft)) {
            return false;
        }
        CLOSE_PROCESS_REQUESTED.set(false);
        start(minecraft, pauseScreen, ExitKind.PAUSE_DISCONNECT);
        return true;
    }

    /** @return true 表示 Mixin 必须取消本次原版 stop。 */
    public static boolean interceptStop(Minecraft minecraft) {
        WorldSession.manualLeave();
        if (BYPASS_STOP.getAndSet(false)) {
            return false;
        }
        if (ACTIVE.get()) {
            CLOSE_PROCESS_REQUESTED.set(true);
            return true;
        }
        if (!isManagedWorld(minecraft)) {
            return false;
        }
        CLOSE_PROCESS_REQUESTED.set(true);
        start(minecraft, new ProgressScreen(true), ExitKind.STOP);
        return true;
    }

    public static boolean isActive() {
        return ACTIVE.get();
    }

    /** 子进程在 SERVER_STOPPED 后完成最终本机尾部文件，父进程从IO线程通知。 */
    public static void onExitBundle(ExitBundle bundle) {
        CompletableFuture<ExitBundle> future = bundleFuture;
        if (future == null || !future.complete(bundle)) {
            throw new IllegalStateException("退出协调器尚未接受最终 bundle");
        }
    }

    private static boolean isManagedWorld(Minecraft minecraft) {
        return minecraft != null
                && WorkerProcess.isManagedWorld();
    }

    private static void start(Minecraft minecraft, Screen sourceScreen,
                              ExitKind kind) {
        if (!ACTIVE.compareAndSet(false, true)) {
            return; // 已有退出流程：后续退出/关闭请求继续被拦截
        }
        GameDisconnect step = new GameDisconnect(minecraft);
        pendingDisconnect = step;
        minecraft.setScreen(step.progress);
        CompletableFuture<ExitBundle> finalBundle = new CompletableFuture<>();
        bundleFuture = finalBundle;
        long workflowStartedNanos = System.nanoTime();

        // 游戏连接已经关闭时必须尽快解除本地 ClientLevel，否则原版每 tick 都会重复
        // handleDisconnection。ACTIVE 仍保留控制通道和独立计算服的全部退出保护。
        if (kind == ExitKind.CLOSED_CONNECTION) {
            try { disconnectGame(minecraft, sourceScreen, step, kind); }
            catch (RuntimeException error) { LOGGER.warn("清理已断开的原版连接失败，继续保存计算服", error); }
        }
        // 退出需要等待持久化和服务端确认，
        // 且同一条线程上还要等区块批次 ACK 上行完成 —— 属长驻阻塞任务，必须走专用线程：
        // 若它占住有界 io 池的名额，等待的批次上传任务反而排不上队，自我死锁。
        ThreadPools.startBlocking("client-exit", () -> runWorkflow(
                minecraft, sourceScreen, step, kind, finalBundle,
                workflowStartedNanos));
    }

    private static void runWorkflow(Minecraft minecraft, Screen sourceScreen,
                                    GameDisconnect step, ExitKind kind,
                                    CompletableFuture<ExitBundle> finalBundle,
                                    long workflowStartedNanos) {
        UUID shutdownId = UUID.randomUUID();
        boolean gameClosed = kind == ExitKind.CLOSED_CONNECTION;
        try {
            LOGGER.info("[P2P-DIAG] event=client_exit_begin tx={} group={} trigger={}",
                    shutdownId, WorkerProcess.activeGroupId(), kind);
            long phaseStarted = System.nanoTime();
            ExitManifest local = beginLocalUntilReady(shutdownId);
            long prepareMillis = elapsedMillis(phaseStarted);
            ExitTransactionClient transaction = WorldSession.createExitTransactionClient();
            phaseStarted = System.nanoTime();
            ExitTransactionClient.BeginOutcome begin =
                    transaction.beginUntilAccepted(local);
            long beginMillis = elapsedMillis(phaseStarted);
            WorkerProcess.adoptExitManifest(begin.manifest());
            LOGGER.info("[P2P-DIAG] event=client_exit_protected shutdownId={} ownedChunks={} players={} "
                            + "exit.prepare_ms={} exit.begin_ms={}",
                    shutdownId, begin.manifest().chunks().size(),
                    begin.manifest().playerIds().size(), prepareMillis, beginMillis);

            if (!gameClosed) {
                disconnectGame(minecraft, sourceScreen, step, kind);
                gameClosed = true;
            }
            LOGGER.info("[P2P-DIAG] event=client_exit_stop_worker tx={} elapsed_ms={}",
                    shutdownId, elapsedMillis(workflowStartedNanos));

            // 游戏连接断开不再隐式停止集成服：显式通知独立计算进程保存并停服。
            // finalBundle只有子服SERVER_STOPPED之后的耐久本机尾部就绪事件才能完成。
            // EXIT_BEGIN 到尾部核对之间仍可能断线。重连后再次确认同一个清单，
            // 保留原冻结进程和原 shutdownId；未收到确认绝不跳到最终包提交。
            phaseStarted = System.nanoTime();
            for (int attempt = 1; ; attempt++) {
                try {
                    WorkerProcess.stopForExit().get(90, TimeUnit.SECONDS);
                    break;
                } catch (java.util.concurrent.ExecutionException failure) {
                    if (attempt >= 3) throw failure;
                    LOGGER.warn("[P2P-DIAG] event=exit_stop_retry tx={} attempt={} cause={}",
                            shutdownId, attempt, failure.getCause() == null
                                    ? failure.getClass().getName() : failure.getCause().getClass().getName());
                    sleepUninterruptibly(Math.min(30, attempt), TimeUnit.SECONDS);
                    var confirmed = transaction.beginUntilAccepted(begin.manifest());
                    if (!begin.manifest().equals(confirmed.manifest()))
                        throw new IllegalStateException("退出重连后中心确认清单已变化，禁止覆盖");
                }
            }

            // 子服通常已在停服确认前交付最终包。save_ms 是整个保存阶段耗时，
            // stop_ms 含停服重试和环境刷新，bundle_wait_ms 只计其后额外等待。
            long stopped = System.nanoTime();
            ExitBundle bundle = finalBundle.get(60, TimeUnit.SECONDS);
            long saved = System.nanoTime();
            LOGGER.info("[P2P-DIAG] event=client_exit_saved shutdownId={} ownedChunks={} "
                            + "writtenChunks={} compressedBytes={} exit.save_ms={} exit.stop_ms={} exit.bundle_wait_ms={}",
                    shutdownId, bundle.manifest().chunks().size(),
                    bundle.writtenChunks().size(), bundle.compressedBytes(),
                    TimeUnit.NANOSECONDS.toMillis(saved - phaseStarted),
                    TimeUnit.NANOSECONDS.toMillis(stopped - phaseStarted),
                    TimeUnit.NANOSECONDS.toMillis(saved - stopped));
            phaseStarted = System.nanoTime();
            boolean canDiscard = transaction.commitAndCheckDiscard(bundle);
            long commitMillis = elapsedMillis(phaseStarted);
            long durableTotalMillis = elapsedMillis(workflowStartedNanos);
            LOGGER.info("[P2P-DIAG] event=client_exit_committed shutdownId={} exit.commit_ms={} "
                            + "exit.total_to_durable_ms={}",
                    shutdownId, commitMillis, durableTotalMillis);
            phaseStarted = System.nanoTime();
            // 当前位于独立退出线程，且仍持有本代计算实例。回收失败交给后续登录校验重试。
            if (canDiscard) WorkerProcess.discardCommittedExit(bundle.manifest());
            WorldSession.teardownSession();
            LOGGER.info("[P2P-DIAG] event=client_exit_closed shutdownId={} exit.teardown_ms={}",
                    shutdownId, elapsedMillis(phaseStarted));

            finish(minecraft, sourceScreen, kind, null);
        } catch (Exception failure) {
            // 退出拒绝后不能跨过确认直接写入中心。已在本机落盘的退出包原样保留；
            // 如未停服，先隔离实时连接，再由计算端完成原版存盘和本机尾部持久化。
            LOGGER.warn("[P2P-DIAG] event=exit_unconfirmed tx={} 中心未确认退出，改为本机保存", shutdownId, failure);
            String notice;
            try {
                WorkerProcess.stopForLocalExit(shutdownId).get(90, TimeUnit.SECONDS);
                ExitBundle saved = finalBundle.get(60, TimeUnit.SECONDS);
                if (!saved.manifest().shutdownId().equals(shutdownId))
                    throw new IllegalStateException("本机退出包事务不符");
                LOGGER.warn("[P2P-DIAG] event=exit_local_saved tx={} chunks={} players={} 不向中心重放",
                        shutdownId, saved.writtenChunks().size(), saved.playerIds().size());
                notice = "中心服未确认本次保存。已保留本地退出包，请联系管理员核对，避免用旧数据覆盖新进度。";
            } catch (Exception saveFailed) {
                // IPC 中断时绝不把停服或文件存在当作提交成功。保留运行目录及未核验的尾部文件。
                LOGGER.error("[P2P-DIAG] event=exit_local_unverified tx={} 请保留运行目录核查存档", shutdownId, saveFailed);
                notice = "中心服与本地退出包均未确认。请保留世界运行目录并联系管理员核对存档。";
            }
            try {
                if (!gameClosed) disconnectGame(minecraft, sourceScreen, step, ExitKind.DIRECT_DISCONNECT);
            } catch (RuntimeException error) {
                LOGGER.warn("本地隔离后清理原版连接失败", error);
            } finally {
                try { WorldSession.teardownSession(); }
                finally { finish(minecraft, sourceScreen, kind, notice); }
            }
        }
    }

    private static void finish(Minecraft minecraft, Screen sourceScreen, ExitKind kind, String notice) {
        minecraft.execute(() -> {
            bundleFuture = null;
            pendingDisconnect = null;
            ACTIVE.set(false);
            if (CLOSE_PROCESS_REQUESTED.getAndSet(false)) {
                BYPASS_STOP.set(true);
                try {
                    minecraft.stop();
                } finally {
                    BYPASS_STOP.set(false);
                }
            } else if (notice != null) {
                minecraft.setScreen(new net.minecraft.client.gui.screens.DisconnectedScreen(
                        new TitleScreen(), net.minecraft.network.chat.Component.literal("退出保存未确认"),
                        net.minecraft.network.chat.Component.literal(notice)));
            } else if (kind == ExitKind.PAUSE_DISCONNECT) {
                minecraft.setScreen(new TitleScreen());
            } else {
                minecraft.setScreen(sourceScreen);
            }
        });
    }

    private static void disconnectGame(Minecraft minecraft, Screen sourceScreen, GameDisconnect step, ExitKind kind) {
        // Minecraft.disconnect 会清空渲染任务队列。如果原版断线回调先执行，后台等待的
        // 任务即使被清空，也会由同一份 done 唤醒。迟到或重入的任务不能再清理第二次。
        CompletableFuture<Void> disconnected = step.done;
        Runnable close = () -> {
            if (disconnected.isDone() || step.running) return;
            step.running = true;
            try {
                if (kind == ExitKind.PAUSE_DISCONNECT) {
                    BYPASS_PAUSE_DISCONNECT.set(true);
                    BYPASS_DISCONNECT.set(true);
                    ((PauseScreenAccessor) sourceScreen)
                            .player_to_player$invokeOnDisconnect();
                    // 原版方法会立即切标题页；最终提交前继续显示保存进度。
                    minecraft.setScreen(step.progress);
                } else {
                    BYPASS_DISCONNECT.set(true);
                    minecraft.disconnect(step.progress);
                }
                disconnected.complete(null);
            } catch (Throwable t) {
                disconnected.completeExceptionally(t);
            } finally {
                // 正常路径会在对应 Mixin 的 HEAD 消费一次性旗标；若重放调用
                // 在进入目标方法前异常，也必须撤销许可，避免下一次关闭绕过屏障。
                BYPASS_PAUSE_DISCONNECT.set(false);
                BYPASS_DISCONNECT.set(false);
                step.running = false;
            }
        };
        // 网络断开有时就在渲染线程处理连接回调，此时不能排队再等待自身执行。
        if (minecraft.isSameThread()) close.run();
        else if (!disconnected.isDone()) minecraft.execute(close);
        disconnected.join();
    }

    private static ExitManifest beginLocalUntilReady(UUID shutdownId) {
        int attempt = 0;
        // 固定清单每秒重试一次，按事务限频，下一次退出仍立即记录首个故障。
        DiagnosticThrottle failures = new DiagnosticThrottle(30);
        while (true) {
            attempt++;
            try {
                return WorkerProcess.beginExitDrain(shutdownId).get(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                if (e instanceof java.util.concurrent.TimeoutException || attempt >= 3)
                    throw new IllegalStateException("本机退出清单未就绪", e);
                long skipped = failures.sample();
                if (skipped >= 0) LOGGER.warn("[P2P-DIAG] event=exit_manifest_retry tx={} attempt={} suppressed={} cause={}",
                        shutdownId, attempt, skipped, e.getCause() == null ? e.getClass().getName() : e.getCause().getClass().getName());
                sleepUninterruptibly(1, TimeUnit.SECONDS);
            }
        }
    }

    private static void sleepUninterruptibly(long duration, TimeUnit unit) {
        long deadline = System.nanoTime() + unit.toNanos(duration);
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(remaining);
            } catch (InterruptedException ignored) {
                // 用户明确要求退出事务不可取消。
            }
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }
}
