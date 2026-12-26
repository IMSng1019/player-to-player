package imsng.player_to_player.client.monitor;

import imsng.player_to_player.client.session.WorldSession;
import imsng.player_to_player.monitor.MonitorSnapshot;
import imsng.player_to_player.netproto.ControlConnection;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** /p2p 在聊天界面退出后的下一次客户端 Tick 打开，避免被原版提交命令时的关屏动作覆盖。 */
public final class MonitorCommand {
    private static ControlConnection requested;

    private MonitorCommand() { }

    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) ->
                dispatcher.register(ClientCommandManager.literal("p2p").executes(command -> {
                    var connection = WorldSession.monitorConnection();
                    if (connection == null) {
                        command.getSource().sendError(Component.literal("当前没有可用的金织组世界会话"));
                        return 0;
                    }
                    requested = connection;
                    return 1;
                })));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            var connection = requested;
            requested = null;
            if (connection == null || connection != WorldSession.monitorConnection()
                    || client.level == null || client.player == null) return;
            client.setScreen(new MonitorScreen(connection, () -> position(client),
                    () -> client.level != null && client.player != null && WorldSession.monitorConnection() == connection));
        });
    }

    private static MonitorSnapshot.View position(Minecraft client) {
        var pos = client.player.chunkPosition();
        return new MonitorSnapshot.View(client.level.dimension().location().toString(), pos.x, pos.z, 1);
    }
}
