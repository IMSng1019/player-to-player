package imsng.player_to_player.mixin;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemCooldowns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/** 只在交接快照和接收原版冷却包后读取。冷却表的内部时钟与世界时间、玩家在线时长都不同。 */
@Mixin(ItemCooldowns.class)
public interface ItemCooldownsAccess {
    @Accessor("tickCount") int player_to_player$clock();
    @Accessor("cooldowns") Map<Item, ?> player_to_player$cooldowns();
}
