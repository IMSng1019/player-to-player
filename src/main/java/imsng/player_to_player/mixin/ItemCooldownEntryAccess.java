package imsng.player_to_player.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 原版 1.20.4 的嵌套类型不可公开引用。只校正新建条目的进度起点，不改变原版到期刻。
 * 同一物品下一次调用 addCooldown 会生成新对象，不会继承旧起点。
 */
@Mixin(targets = "net.minecraft.world.item.ItemCooldowns$CooldownInstance")
public interface ItemCooldownEntryAccess {
    @Accessor("startTime") int player_to_player$start();
    @Accessor("endTime") int player_to_player$end();
    @Mutable @Accessor("startTime") void player_to_player$setStart(int start);
}
