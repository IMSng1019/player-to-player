package imsng.player_to_player.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityPersistentStorage;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 不能用可见实体的包围盒查询做存档，隐藏分区和跨边界的大型实体都会出错。 */
@Mixin(PersistentEntitySectionManager.class)
public interface EntityManagerAccess {
    @Accessor("permanentStorage")
    EntityPersistentStorage<Entity> player_to_player$storage();

    @Accessor("sectionStorage")
    EntitySectionStorage<Entity> player_to_player$sections();

    /** 只在维度主线程检查是否已排空。值是原版私有的 PENDING / LOADED 状态，不改写它。 */
    @Accessor("chunkLoadStatuses")
    Long2ObjectMap<?> player_to_player$columnStatuses();
}
