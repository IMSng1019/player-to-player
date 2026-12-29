package imsng.player_to_player.client.net;

import imsng.player_to_player.client.group.WorldSwitcher;
import imsng.player_to_player.group.PlayerCooldowns;
import imsng.player_to_player.netproto.CooldownProgressPacket;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

/** 保留原版时长包的顺序。迟到的上一条连接不能修改现在的物品冷却条。 */
public final class CooldownProgressClient {
    private CooldownProgressClient() { }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(CooldownProgressPacket.ID, (client, handler, buf, sender) -> {
            CooldownProgressPacket update;
            try {
                update = CooldownProgressPacket.TYPE.read(buf);
            } catch (RuntimeException invalid) {
                // 该增补只用于显示。无效包沿用原版剩余时间，不主动结束游戏连接。
                return;
            }
            client.execute(() -> {
                if (client.player == null || client.getConnection() != handler
                        || !WorldSwitcher.isGroupGame(handler.getConnection())) return;
                PlayerCooldowns.restoreProgress(client.player.getCooldowns(), update);
            });
        });
    }
}
