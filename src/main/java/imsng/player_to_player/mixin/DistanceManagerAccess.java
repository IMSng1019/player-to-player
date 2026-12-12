package imsng.player_to_player.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.Ticket;
import net.minecraft.util.SortedArraySet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 主线程读取原版票据。重建空 holder 时复用原版的更新队列，不改票据或传播图。 */
@Mixin(DistanceManager.class)
public interface DistanceManagerAccess {
    @Accessor("tickets")
    Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>> player_to_player$tickets();

    @Accessor("chunksToUpdateFutures")
    java.util.Set<ChunkHolder> player_to_player$futureUpdates();
}
