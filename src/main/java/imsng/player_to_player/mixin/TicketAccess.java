package imsng.player_to_player.mixin;

import net.minecraft.server.level.Ticket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Ticket 的泛型键在运行时擦除至 Object。恢复时只修正新安装票据的原版创建时刻。 */
@Mixin(Ticket.class)
public interface TicketAccess {
    @Accessor("key")
    Object player_to_player$key();

    @Accessor("createdTick")
    long player_to_player$createdTick();

    @Accessor("createdTick")
    void player_to_player$setCreatedTick(long tick);
}
