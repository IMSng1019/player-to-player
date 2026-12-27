package imsng.player_to_player.core;

import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.config.P2PPaths;
import imsng.player_to_player.env.FabricRuntimeMods;
import imsng.player_to_player.group.ChatRelay;
import imsng.player_to_player.group.GroupServerHooks;
import imsng.player_to_player.proxy.ProxyServerService;
import imsng.player_to_player.server.P2PServerService;
import imsng.player_to_player.server.PortSyncServer;
import net.fabricmc.api.EnvType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/**
 * 公共引导（服务端与客户端共用的初始化流程，模组主入口调用）。
 * <p>
 * 职责（对应规范"玩家加载模组"事件的公共部分）：
 * <ol>
 *   <li>检测/创建 player-to-player 文件夹；</li>
 *   <li>载入总配置文件（首次按运行环境自动生成 mode：服务器环境 → server，客户端环境 → client）；</li>
 *   <li>填充 {@link NodeContext}；</li>
 *   <li>按模式挂接服务端/中转端服务的生命周期（客户端侧的引导在
 *       {@code client.boot.ClientBootstrap} 中完成）。</li>
 * </ol>
 */
public final class P2PBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger("player_to_player/bootstrap");

    private P2PBootstrap() {
    }

    /** 模组主入口（ModInitializer.onInitialize）调用，双端均执行。 */
    public static void onCommonInit() {
        // 计算进程和无人接管的中心均会持有模组区块状态，必须在角色分流前登记清理。
        ServerLifecycleEvents.SERVER_STOPPED.register(imsng.player_to_player.group.ChunkDataRegistry::stopped);
        if (imsng.player_to_player.runtime.WorkerBootstrap.initializeIfWorker()) return;
        FabricLoader loader = FabricLoader.getInstance();
        EnvType envType = loader.getEnvironmentType();
        Path gameDir = loader.getGameDir();

        // 1. 目录骨架：没有 player-to-player 文件夹则创建（规范要求）
        String sharedRoot = System.getProperty("player_to_player.dataRoot", "");
        P2PPaths paths = envType == EnvType.CLIENT && !sharedRoot.isBlank()
                ? P2PPaths.atRoot(Path.of(sharedRoot)) : new P2PPaths(gameDir);
        try {
            paths.ensureBaseDirs();
        } catch (IOException e) {
            // 目录都建不了属于致命环境问题，直接快速失败比带病运行更安全
            throw new IllegalStateException("无法创建 player-to-player 目录: " + paths.root(), e);
        }

        // 2. 总配置：首次生成时按环境自动检测默认模式
        NodeMode defaultMode = envType == EnvType.SERVER ? NodeMode.SERVER : NodeMode.CLIENT;
        GlobalConfig config = GlobalConfig.loadOrCreate(paths.globalConfig(), defaultMode);
        NodeMode mode = config.nodeMode();

        // 物理环境与配置模式的合法性纠正：
        // 客户端物理环境上配置 server/proxy_server 无意义（没有服务端类），强制回退 client。
        if (envType == EnvType.CLIENT && mode != NodeMode.CLIENT) {
            LOGGER.warn("客户端环境下配置了 mode={}，已强制回退为 client", mode.id());
            mode = NodeMode.CLIENT;
        }

        // 3. 填充全局上下文
        NodeContext ctx = NodeContext.get();
        ctx.setPaths(paths);
        ctx.setConfig(config);
        ctx.setMode(mode);
        // 服务端/中转端没有玩家 UUID，用随机 UUID 作为节点身份；
        // 客户端在加入世界时以玩家 UUID 覆盖（见 ClientBootstrap）。
        ctx.setClientId(UUID.randomUUID());

        FabricRuntimeMods.logStartup(mode.id());
        LOGGER.debug("player_to_player 数据目录: {}", paths.root());

        // 4. 按模式挂接生命周期
        switch (mode) {
            case SERVER -> {
                // MC 频道端口同步：玩家加入时下发本机实际绑定的 controlPort/relayPort。
                // 必须在任何玩家可能加入之前注册（模组初始化早于 SERVER_STARTED）。
                PortSyncServer.register();
                imsng.player_to_player.server.EnvironmentPreflightServer.registerLogin();
                // 服务端主服务在 MC 服务器完全启动后再启动（需要注册表/世界目录就绪）
                ServerLifecycleEvents.SERVER_STARTED.register(P2PServerService::start);
                net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.register(
                        imsng.player_to_player.metadata.MetadataService::tick);
                net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.START_SERVER_TICK.register(
                        imsng.player_to_player.server.IdleSimulation::tick);
                ServerLifecycleEvents.SERVER_STOPPING.register(server -> P2PServerService.stop());
                ServerLifecycleEvents.SERVER_STOPPED.register(imsng.player_to_player.saveddata.SavedDataBarrier::stopped);
            }
            case PROXY_SERVER -> {
                // 中转服务端同样宿主在一个 fabric 服务端实例上
                ServerLifecycleEvents.SERVER_STARTED.register(server -> ProxyServerService.start());
                ServerLifecycleEvents.SERVER_STOPPING.register(server -> ProxyServerService.stop());
            }
            case CLIENT -> {
                // 客户端侧引导（算力/NAT 探测、加入世界钩子）由 ClientBootstrap 负责，
                // 这里只挂组客户端的集成服务端钩子（Phase 2）：集成服务端类在
                // common 侧可见，接管/区块释放/位置上报等逻辑无需进 client 源集。
                GroupServerHooks.register();
                // 跨组聊天捕获（Phase 4）：同为集成服务端事件，事件体内按接管状态门控
                ChatRelay.installHooks();
            }
        }
    }
}
