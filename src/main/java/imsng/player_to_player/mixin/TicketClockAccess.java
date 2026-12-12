package imsng.player_to_player.mixin;

import net.minecraft.server.level.DistanceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 原版按距离管理器自己的计数器过期票据，暂停、修改世界时间都不能用 gameTime 代替。 */
@Mixin(DistanceManager.class)
public interface TicketClockAccess {
    @Accessor("ticketTickCounter")
    long player_to_player$ticketTickCounter();
}
