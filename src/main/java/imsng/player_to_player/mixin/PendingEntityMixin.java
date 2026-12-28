package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.EntityColumnCache;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.ChunkEntities;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.stream.Stream;

/** 异步解码与真正加入世界之间可能收到更新的相邻列。只在原版处理收件箱的主线程复核。 */
@Mixin(PersistentEntitySectionManager.class)
public abstract class PendingEntityMixin {
    @WrapOperation(method = "processPendingLoads", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/entity/ChunkEntities;getEntities()Ljava/util/stream/Stream;"))
    private Stream<Entity> player_to_player$recheckPending(ChunkEntities<Entity> chunk,
                                                          Operation<Stream<Entity>> original) {
        Stream<Entity> entities = original.call(chunk);
        if (!(((EntityManagerAccess) this).player_to_player$storage() instanceof EntityColumnCache cache))
            return entities;
        long key = chunk.getPos().toLong();
        return entities.filter(entity -> {
            if (cache.player_to_player$accepts(key, entity.getUUID())) {
                imsng.player_to_player.group.RedstoneEntities.accepted(entity, key);
                return true;
            }
            // 解码器同时还原双向骑乘关系和扁平列表。仅过滤列表会使保留的载具下次
            // 存盘时再次带上被拒乘客。这里只拆掉待加载副本的引用，绝不操作已入世实例。
            entity.removeVehicle();
            for (Entity passenger : entity.getPassengers()) passenger.removeVehicle();
            return false;
        });
    }
}
