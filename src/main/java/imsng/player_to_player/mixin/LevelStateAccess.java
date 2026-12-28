package imsng.player_to_player.mixin;

import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取原版每个维度独立维护的实体索引和有序方块事件队列。 */
@Mixin(ServerLevel.class)
public interface LevelStateAccess {
    @Accessor("entityTickList")
    EntityTickList player_to_player$entityTicks();

    @Accessor("entityManager")
    PersistentEntitySectionManager<Entity> player_to_player$entityManager();

    @Accessor("blockEvents")
    ObjectLinkedOpenHashSet<BlockEventData> player_to_player$blockEvents();
}
