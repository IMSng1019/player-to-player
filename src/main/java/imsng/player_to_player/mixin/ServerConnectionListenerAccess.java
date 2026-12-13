package imsng.player_to_player.mixin;

import io.netty.channel.ChannelFuture;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/** 仅读取原版已绑定的监听通道。端口为 0 时，配置值不能用来连接游戏服务。 */
@Mixin(ServerConnectionListener.class)
public interface ServerConnectionListenerAccess {
    @Accessor("channels")
    List<ChannelFuture> player_to_player$listeners();
}
