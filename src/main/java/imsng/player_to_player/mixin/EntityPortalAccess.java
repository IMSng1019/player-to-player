package imsng.player_to_player.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** PortalCooldown 已由原版保存，这里只补齐方块碰撞到下一次实体刻之间的状态。 */
@Mixin(Entity.class)
public interface EntityPortalAccess {
    @Accessor("isInsidePortal")
    boolean player_to_player$insidePortal();

    @Accessor("isInsidePortal")
    void player_to_player$insidePortal(boolean inside);

    @Accessor("portalEntrancePos")
    BlockPos player_to_player$portalEntrance();

    @Accessor("portalEntrancePos")
    void player_to_player$portalEntrance(BlockPos pos);

    @Accessor("portalTime")
    int player_to_player$portalTime();

    @Accessor("portalTime")
    void player_to_player$portalTime(int ticks);
}
