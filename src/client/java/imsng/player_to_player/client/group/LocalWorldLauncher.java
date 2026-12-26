package imsng.player_to_player.client.group;

import imsng.player_to_player.client.session.WorldSession;
import imsng.player_to_player.client.session.SwitchTelemetry;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.config.WorldConfig;
import imsng.player_to_player.core.ClientRole;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.PlayerStateFiles;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.metadata.MetadataClient;
import imsng.player_to_player.metadata.MetadataFiles;
import imsng.player_to_player.metadata.MetadataLineage;
import imsng.player_to_player.world.WorldIdentity;
import imsng.player_to_player.runtime.WorkerProcess;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.client.env.EnvironmentPreflightClient;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/**
 * 本地组世界启动器：准备权威存档和冻结环境，后台启动独立 Fabric 服务端 JVM。
 * <p>
 * 被指派为主客户端前后分为两个阶段：
 * <ol>
 *   <li><b>切换前准备</b>：从独立元数据通道取得最新字段快照，校验世界身份，
 *       在未运行的缓存存档安装启动字段；环境只提供数据包、配置和其他资源。随后每次都用
 *       物理服务器权威玩家 NBT 同时覆盖 UUID 玩家文件与 level.dat 内嵌玩家；</li>
 *   <li>由子进程在世界打开前预置区块申请门控、上行捕获与出生点禁用；</li>
 *   <li>父进程核对实际加载证明后，编排性断开旧游戏连接，走原版网络登录加入子服；</li>
 *   <li>{@link GroupHost} 将同组成员的 P2P 连接桥接到这个服务端，身份经 IPC 精确绑定。</li>
 * </ol>
 * 任何一步失败都会停止失败实例并拆除会话，玩家回到标题屏
 * （日志给出可操作的原因），不会留下半初始化状态。
 */
public final class LocalWorldLauncher {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/local-world");

    private LocalWorldLauncher() {
    }

    /**
     * 已完成全部磁盘准备、可以直接在客户端主线程打开的本地世界。
     *
     * @param worldIdentity 已核对的生成哈希（见 {@link WorldIdentity}）
     * @param lineage 本次玩家数据所属的世界实例及恢复代次，子服启动前还须再次核对
     */
    public record PreparedWorld(Path savesRoot, String saveName, String worldIdentity, MetadataLineage lineage,
                                Path worldFolder, Path environment, String worldPath) {
    }

    /**
     * 在发送 ROLE_REQUEST 前准备本地主缓存（io 线程，可阻塞做文件 IO）。
     *
     * @param worldFolder 组世界文件夹（&lt;IP&gt;+&lt;世界名&gt;）
     * @param worldName 服务端世界名（HELLO_ACK 下发）
     * @param playerId  当前玩家 UUID
     * @param playerState 物理服务器实时下发并通过校验的权威玩家 NBT
     */
    public static PreparedWorld prepare(ControlConnection connection, Path worldFolder, String worldName, UUID playerId,
                                        CompoundTag playerState) throws IOException {
        NodeContext ctx = NodeContext.get();
        P2PPaths paths = ctx.paths();
        String saveName = P2PPaths.sanitize(worldName);
        Path savesRoot = paths.dataDir(worldFolder, ClientRole.PRIMARY);
        Path saveDir = savesRoot.resolve(saveName);
        Path environment = paths.environmentDir(worldFolder, ClientRole.PRIMARY);
        String worldPath = EnvironmentPreflightClient.worldPath();
        if (worldPath == null || worldPath.isBlank()) throw new IOException("环境预检未提供权威世界路径");
        Path envWorldDir = environment.resolve(worldPath).normalize();
        if (!envWorldDir.startsWith(environment.normalize())) throw new IOException("世界路径越过环境目录");

        // 远程接入可与旧计算 JVM 最后退出并行。本地重进、重新升主都必须等进程归还目录。
        try {
            WorkerProcess.directoryReady().get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("等待旧计算进程退出时被中断", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("旧计算进程尚未安全释放，禁止改写运行存档元数据", failure);
        }
        if (WorkerProcess.isRunning()) throw new IOException("有其他计算进程已接管存档");
        String identity;
        MetadataLineage lineage;
        try {
            var snapshot = MetadataClient.requestSnapshot(connection, "").get(20, java.util.concurrent.TimeUnit.SECONDS);
            lineage = snapshot.lineage();
            identity = MetadataFiles.prepareSave(envWorldDir, saveDir, snapshot, System.currentTimeMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IOException("世界元数据准备被中断", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("无法取得本次权威世界元数据", failure);
        }
        imsng.player_to_player.env.WorldEnvironmentResources.sync(envWorldDir, saveDir);
        PlayerStateFiles.installAuthoritative(saveDir, playerId, playerState);
        // 本地路径包含服务端地址，使用世界标识、实例与恢复代次核对是否拿到了同一份存档。
        LOGGER.info("[P2P-DIAG] event=player_state_installed client={} world={} instance={} recovery={}",
                playerId, WorldIdentity.shortId(identity), lineage.instanceId(), lineage.recoveryId());
        WorldConfig.updateWorldIdentity(paths.worldConfig(worldFolder), identity);
        SwitchTelemetry.mark("local_save_prepared");
        return new PreparedWorld(savesRoot, saveName, identity, lineage, worldFolder, environment, worldPath);
    }

    /**
     * 后台安装并启动已经准备完成的组世界；渲染线程只执行最终游戏连接切换。
     */
    public static void launchPrepared(Minecraft minecraft, ControlConnection conn,
                                      PreparedWorld world, UUID groupId, boolean promotion) {
        launchPrepared(minecraft, conn, world, groupId, promotion, null);
    }

    public static void launchPrepared(Minecraft minecraft, ControlConnection conn,
                                      PreparedWorld world, UUID groupId, boolean promotion, ChunkKey joinContact) {
        // 独立JVM加载同步来的Fabric服务端环境；启动和IO不占渲染线程。
        // 子服READY之前保留当前游戏连接，失败时不会先把玩家移入半启动世界。
        ThreadPools.startBlocking("worker-launch", () -> {
            try {
                if (!WorldSession.isCurrentConnection(conn)) return;
                int gamePort = WorkerProcess.start(world.worldFolder(), world.environment(), world.worldPath(),
                        world.savesRoot(), world.saveName(), world.worldIdentity(), world.lineage(), groupId, conn,
                        WorldSession.runtimeProperties(),
                        EnvironmentPreflightClient.prepared().environments().primaryManifest(),
                        EnvironmentPreflightClient.prepared().info().runtimeHash(), phase -> {
                            // 取消后迟到的旧 JVM 进度不能覆盖新世界的准备提示。
                            if (WorldSession.isCurrentConnection(conn)) SwitchTelemetry.mark(phase);
                        });
                if (!WorldSession.isCurrentConnection(conn)) { WorkerProcess.closeSession(); return; }
                // 普通上线仍按原顺序发布。接管时把本次房主登录桥与工作服绑定，只有
                // 该连接实际 JOIN 后才让中心放行跟随者，避免同时进入首次配置阶段。
                if (!promotion) GroupHost.startWorker(gamePort, conn, groupId, 0);
                if (joinContact != null) {
                    // 先接待旧组预同步，再让本地房主进入。空区块上的第一次玩家 tick
                    // 会同步等待地形，若此时才开始合并，客户端已在向虚空预测下落。
                    WorkerProcess.awaitJoinChunk(conn, joinContact);
                    if (!WorldSession.isCurrentConnection(conn)) return;
                    LOGGER.info("登录区块已授权并加载: {}", joinContact.asString());
                }
                int bridgePort = WorkerProcess.openLocalPlayerBridge();
                if (promotion) GroupHost.startWorker(gamePort, conn, groupId, bridgePort);
                minecraft.execute(() -> {
                    if (!WorldSession.isCurrentConnection(conn)) { WorkerProcess.closeSession(); return; }
                    WorldSwitcher.markTunnelPort(bridgePort);
                    WorldSwitcher.switchToTunnel(minecraft, bridgePort, NodeContext.get().playerName());
                });
            } catch (Exception error) {
                LOGGER.error("独立计算服务端启动失败", error);
                WorldSession.transitionFailed(conn, "独立计算服务端启动失败，请查看该世界runtime目录下的日志。");
            }
        });
    }

}
