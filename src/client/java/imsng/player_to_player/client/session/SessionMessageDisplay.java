package imsng.player_to_player.client.session;

import imsng.player_to_player.client.env.EnvironmentPreflightClient;
import imsng.player_to_player.client.group.WorldSwitcher;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.PlayerDirectory;
import imsng.player_to_player.group.SessionMessages;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.entity.player.ChatVisiblity;

/** 组服连接可随合并、分离或重载而重建，玩家的实际进退由同一次中心会话的目录决定。 */
public final class SessionMessageDisplay {
    private SessionMessageDisplay() { }

    public static void register() {
        PlayerDirectory.SESSION.setListener(snapshot ->
                SessionMessages.SESSION.update(snapshot, NodeContext.get().clientId()));
        ClientReceiveMessageEvents.ALLOW_GAME.register((message, overlay) -> {
            if (overlay || !(message.getContents() instanceof TranslatableContents translated)) return true;
            // 精确过滤三个原版连接提示，保留死亡、进度、聊天和模组自定义消息。
            return switch (translated.getKey()) {
                case "multiplayer.player.joined", "multiplayer.player.joined.renamed", "multiplayer.player.left" ->
                        !usesDirectory(Minecraft.getInstance());
                default -> true;
            };
        });
        ClientTickEvents.END_CLIENT_TICK.register(SessionMessageDisplay::tick);
    }

    private static boolean usesDirectory(Minecraft client) {
        var server = client.getCurrentServer();
        if (server == null) return false;
        // 物理服是短暂停留的登录入口；旧中心缺少分组目录时，组服内保留原版提示。
        if (WorldSwitcher.isTunnelAddress(server.ip)) return PlayerDirectory.SESSION.snapshot() != null;
        return EnvironmentPreflightClient.preparedFor(server.ip) != null;
    }

    private static void tick(Minecraft client) {
        if (client.level == null || client.player == null || WorldSwitcher.isSwitching()) return;
        var server = client.getCurrentServer();
        if (server == null || !WorldSwitcher.isTunnelAddress(server.ip)) return;
        for (var line : SessionMessages.SESSION.drain(NodeContext.get().groupId())) {
            var visibility = client.options.chatVisibility().get();
            if (visibility == ChatVisiblity.HIDDEN) continue;
            var text = Component.literal(line.text());
            if (line.sender() == null) {
                text.withStyle(ChatFormatting.YELLOW);
            } else if (visibility != ChatVisiblity.FULL || client.options.onlyShowSecureChat().get()
                    || !client.getChatStatus().isChatAllowed(false) || client.isBlocked(line.sender())) {
                // 跨组公聊无法复用签名，依然遵守聊天可见性、仅安全聊天与屏蔽设置。
                continue;
            }
            client.getChatListener().handleSystemMessage(text, false);
        }
    }
}
