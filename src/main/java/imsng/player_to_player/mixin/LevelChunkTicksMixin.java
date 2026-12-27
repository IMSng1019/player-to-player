package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.RedstoneOrder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.function.LongUnaryOperator;

/**
 * 只替换本次从已授权区块读出的计划刻的次序。旧世界和无顺序信息的条目保留原版负序号。
 * 延迟很久才真正提升到 FULL 的列按原版加载时间解包，不让存档中的时间直接驱动新世界。
 */
@Mixin(LevelChunkTicks.class)
public abstract class LevelChunkTicksMixin<T> implements RedstoneOrder.OrderedTicks {
    @Unique private Map<RedstoneOrder.Key, Long> player_to_player$pending;
    @Unique private LongUnaryOperator player_to_player$activation;
    @Unique private long player_to_player$basis;

    @Override public void player_to_player$setOrders(Map<RedstoneOrder.Key, Long> order, LongUnaryOperator activation) {
        player_to_player$pending = order;
        player_to_player$activation = activation;
    }

    @Override public Map<RedstoneOrder.Key, Long> player_to_player$orders() {
        return player_to_player$pending == null ? Map.of() : player_to_player$pending;
    }

    @WrapOperation(method = "unpack", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/ticks/SavedTick;unpack(JJ)Lnet/minecraft/world/ticks/ScheduledTick;"))
    private ScheduledTick<T> player_to_player$unpack(SavedTick<T> task, long now, long ordinal,
                                                     Operation<ScheduledTick<T>> original) {
        if (player_to_player$pending != null) {
            String id = task.type() instanceof Block block ? BuiltInRegistries.BLOCK.getKey(block).toString()
                    : task.type() instanceof Fluid fluid ? BuiltInRegistries.FLUID.getKey(fluid).toString() : null;
            Long restored = id == null ? null : player_to_player$pending.get(new RedstoneOrder.Key(task.pos(), id));
            if (restored != null) {
                ordinal = restored;
                if (player_to_player$activation != null) {
                    player_to_player$basis = player_to_player$activation.applyAsLong(now);
                    player_to_player$activation = null;
                }
                now = player_to_player$basis;
            }
        }
        return original.call(task, now, ordinal);
    }

    @Inject(method = "unpack", at = @At("RETURN"))
    private void player_to_player$forgetOrders(long now, CallbackInfo ci) {
        player_to_player$pending = null;
        player_to_player$activation = null;
    }
}
