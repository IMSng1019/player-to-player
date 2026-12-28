package imsng.player_to_player.mixin;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 只读原版当前的一代实体顺序。EntityTickList.forEach 不允许在同步区块等待中重入。 */
@Mixin(EntityTickList.class)
public interface EntityTickListAccess {
    @Accessor("active")
    Int2ObjectMap<Entity> player_to_player$active();
}
