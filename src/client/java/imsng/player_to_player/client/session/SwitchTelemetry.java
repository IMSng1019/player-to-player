package imsng.player_to_player.client.session;

import imsng.player_to_player.client.group.WorldSwitcher;
import imsng.player_to_player.util.WorkflowTrace;
import net.minecraft.client.Minecraft;
import java.util.UUID;

/**
 * 客户端切换计时：JOIN 只是登录完成，不代表脚下区块可用。
 * 在原版加载界面退出且脚下区块到达后记录 playable；该指标不宣称全部视距已渲染。
 */
public final class SwitchTelemetry {
    private static WorkflowTrace active;
    private static boolean joined;
    private static boolean disconnectRecorded;
    private static boolean preparingInitialJoin;
    private static String displayStatus = "正在连接服务端";
    private SwitchTelemetry() { }

    public static synchronized void begin(String reason, String id) {
        finish("superseded");
        active = new WorkflowTrace(reason, id == null ? UUID.randomUUID().toString() : id);
        joined = false;
        disconnectRecorded = false;
        preparingInitialJoin = "join".equals(reason);
        displayStatus = switch (reason) {
            case "split" -> "正在等待原组保存并卸载交接区域";
            case "primary_exit" -> "主客户端正在退出，等待保存后接管组世界";
            case "primary_lost" -> "主客户端已离线，正在从最近确认的存档恢复";
            default -> "正在连接服务端";
        };
    }

    public static synchronized void mark(String phase) {
        if (active != null) active.mark(phase);
        displayStatus = switch (phase) {
            case "env_begin", "environment_begin" -> "正在校验和同步世界环境";
            case "env_ready", "environment_ready", "role_begin" -> "正在分配组内角色";
            case "player_state_begin", "player_state_ready" -> "正在准备玩家状态";
            case "waiting_primary" -> "正在等待主客户端恢复连接或释放区块";
            case "transport_begin", "transport_prepared" -> "正在准备组内连接";
            case "disconnect_begin" -> "正在保存并退出旧世界";
            case "local_load_begin", "login_begin" -> "正在加载目标世界";
            case "local_save_prepared", "worker_metadata_begin" -> "正在同步世界元数据";
            case "worker_install_begin" -> "正在准备组世界运行环境";
            case "worker_verify_begin" -> "正在校验组世界运行文件";
            case "worker_jvm_started" -> "正在启动组世界，加载模组和数据包";
            case "worker_server_ready" -> "正在确认组世界权限与最新状态";
            case "worker_ready" -> "组世界已就绪，正在连接";
            default -> displayStatus;
        };
        if ("disconnect_begin".equals(phase)) preparingInitialJoin = false;
    }

    public static synchronized String displayStatus() { return displayStatus; }

    public static synchronized void joined() {
        joined = true;
        mark("login_complete");
    }

    public static synchronized void finish(String result) {
        if (active != null) active.finish(result);
        active = null;
        joined = false;
        preparingInitialJoin = false;
    }

    public static void tick(Minecraft client) {
        // 合并确认可能同步回调网络和会话清理，不能持有计时器锁。
        imsng.player_to_player.client.group.MergeClient.tickRedirect(client);
        WorldSession.tickPendingSplit(client);
        tickDisplay(client);
    }

    private static synchronized void tickDisplay(Minecraft client) {
        if (active == null) return;
        // 原版在登录/配置阶段掉线时可能根本没有 PLAY 的断开回调。
        // 每次切换只记一次界面状态，不采集服务端返回的任意断线文本，也不干预界面处理。
        if (!disconnectRecorded && client.screen instanceof net.minecraft.client.gui.screens.DisconnectedScreen) {
            disconnectRecorded = true;
            active.mark(joined ? "disconnect_before_playable" : "disconnect_before_join");
        }
        if (preparingInitialJoin && client.level != null && client.screen == null) {
            client.setScreen(new JoinProgressScreen());
        }
        if (joined && client.screen == null && client.player != null && client.level != null
                && WorldSwitcher.hasPlayerChunk(client.player)) {
            finish("playable");
        } else if (active.elapsedMillis() > 300_000) {
            if (preparingInitialJoin) WorldSession.transitionFailed(null, "准备组世界超时，请检查连接后重试。");
            finish("timeout");
        }
    }
}
