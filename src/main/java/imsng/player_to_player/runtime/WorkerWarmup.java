package imsng.player_to_player.runtime;

import imsng.player_to_player.env.EnvironmentManifest;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.util.LogRotation;
import imsng.player_to_player.util.ThreadPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 一次性预热。只允许 WorkerProcess 在同一把锁内摘取候选，摘取后由晋升或取消中的
 * 唯一一方等候安装完成、接收进程和目录锁。预热只允许内存中的候选副本，不打开存档、游戏端口或正式会话。
 */
final class WorkerWarmup {
    static final int ACTIVATE = 1;
    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/worker");

    record Key(Path folder, Path environment, String worldPath, Path savesRoot, String saveName,
               UUID player, String runtimeHash, String manifestHash, Map<String, String> properties) {
        Key { properties = Map.copyOf(properties); }
    }

    final Key key;
    final ControlConnection remote;
    final UUID id = UUID.randomUUID();
    final CompletableFuture<Void> launched = new CompletableFuture<>();
    private volatile boolean cancelled;
    final ShadowPipe shadow = new ShadowPipe();
    WorkerRuntimeLease lease;
    Process process;
    Path working;

    WorkerWarmup(Key key, ControlConnection remote) {
        this.key = key;
        this.remote = remote;
    }

    void begin(EnvironmentManifest manifest, CompletableFuture<Void> previous, long shadowCapacity) {
        ThreadPools.startBlocking("worker-prewarm", () -> {
            try {
                previous.join();
                if (cancelled || !remote.isOpen()) return;
                Path root = key.folder.resolve("runtime");
                lease = WorkerRuntimeLease.acquire(root);
                working = RuntimeInstallation.install(key.environment, root.resolve("primary"),
                        key.worldPath, key.properties, key.runtimeHash, manifest);
                WorkerEnvironmentProof.verifyRuntime(working, key.worldPath, manifest);
                if (cancelled || !remote.isOpen()) return;
                // spec 只能在正式晋升后由父进程创建。即便此时进程意外退出也无权开始模拟。
                process = spawn(working, key.savesRoot, key.saveName, root.resolve("session-" + id + ".json"), true);
                lease.register(process);
                if (shadowCapacity > 0) {
                    try { shadow.start(process.getOutputStream(), shadowCapacity); }
                    catch (IOException error) {
                        shadow.close();
                        // 激活管道可能已写入半条命令。销毁未授权候选，晋升时走冷启动。
                        throw error;
                    }
                }
                LOGGER.info("[P2P-DIAG] event=worker_prewarm runtime={} pid={}", id, process.pid());
            } catch (Exception error) {
                LOGGER.warn("[P2P-DIAG] event=worker_prewarm_failed runtime={} cause={}", id,
                        error.getClass().getSimpleName());
                release();
            } finally {
                if (process == null) release();
                launched.complete(null);
            }
        });
    }

    /** 不能阻塞渲染线程，快速重进时下一代在后台等此屏障。 */
    CompletableFuture<Void> cancel() {
        cancelled = true;
        var closed = new CompletableFuture<Void>();
        ThreadPools.startBlocking("worker-prewarm-close", () -> {
            try {
                launched.join();
                release();
            } finally {
                closed.complete(null);
            }
        });
        return closed;
    }

    /** 失效候选永不获得激活字节。等到操作系统确认退出之后才释放同一目录。 */
    void release() {
        shadow.close();
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            process.onExit().join();
        }
        process = null;
        if (lease != null) {
            try { lease.close(); }
            catch (IOException error) { LOGGER.warn("预热目录锁释放失败", error); }
            lease = null;
        }
    }

    static Process spawn(Path working, Path savesRoot, String saveName, Path sessionFile, boolean warm)
            throws IOException {
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        var command = new ArrayList<>(RuntimeLaunchCommand.build(java, working, savesRoot, saveName, sessionFile));
        if (warm) command.add(1, "-Dp2p.worker.prewarm=true");
        Path console = sessionFile.resolveSibling("worker-console.log");
        RuntimeInstallation.requireNoLinks(console);
        try { LogRotation.rotateIfNeeded(console, 0); }
        catch (IOException failure) { LOGGER.warn("计算进程控制台轮转失败，本次继续追加", failure); }
        return new ProcessBuilder(command).directory(working.toFile())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(console.toFile())).start();
    }
}
