package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.EntityColumnCache;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.server.IdleSimulation;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 只替换组端实体读盘的数据来源。反序列化、数据升级、乘客递归和 UUID 去重仍由原版完成。
 * 缓存仅由维度主线程访问。实体退到不可见区时可能比地形早几百 tick 写盘，必须记住最后一列，
 * 包括所有实体都被取走时的显式空列。没有本次授权的坐标也绝不读取上次游戏的本地实体。
 */
@Mixin(EntityStorage.class)
public abstract class EntityStorageMixin implements EntityColumnCache {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private IOWorker worker;
    @Shadow @Final private LongSet emptyChunks;
    @Unique private final Long2ObjectOpenHashMap<CompoundTag> player_to_player$columns =
            new Long2ObjectOpenHashMap<>();

    @Override public IOWorker player_to_player$entityWorker() { return worker; }

    @Override public void player_to_player$install(long key, CompoundTag column) {
        emptyChunks.remove(key);
        player_to_player$columns.put(key, column);
    }

    @Override public CompoundTag player_to_player$column(long key) {
        return player_to_player$columns.get(key);
    }

    @Override public void player_to_player$forget(long key) {
        player_to_player$columns.remove(key);
    }

    @WrapOperation(method = "loadEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/storage/IOWorker;loadAsync(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Optional<CompoundTag>> player_to_player$read(
            IOWorker io, ChunkPos pos, Operation<CompletableFuture<Optional<CompoundTag>>> original) {
        if (!GroupRuntime.isManagedLevel(level) && !IdleSimulation.owns(level)) return original.call(io, pos);
        CompoundTag column = player_to_player$columns.get(pos.toLong());
        return CompletableFuture.completedFuture(Optional.ofNullable(column == null ? null : column.copy()));
    }

    @WrapOperation(method = "storeEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/storage/IOWorker;store(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> player_to_player$remember(IOWorker io, ChunkPos pos, CompoundTag tag,
            Operation<CompletableFuture<Void>> original) {
        // 中心临时接管的三列统一从同一版本的 WAL 物化，防止延迟卸载覆盖已经交回的新实体。
        if (IdleSimulation.owns(level)) {
            if (player_to_player$columns.containsKey(pos.toLong())) player_to_player$columns.put(pos.toLong(), tag);
            return CompletableFuture.completedFuture(null);
        }
        if (GroupRuntime.isManagedLevel(level) && player_to_player$columns.containsKey(pos.toLong())) {
            CompoundTag previous = player_to_player$columns.put(pos.toLong(), tag);
            // 实体自动保存与地形脏标记相互独立。仅实体发生变化时也要触发上行。
            // 正在卸载的列由最终释放屏障接管，此处绝不反向创建或等待区块。
            if (!java.util.Objects.equals(previous, tag)) {
                var uploads = GroupRuntime.uploads();
                var claims = GroupRuntime.claims();
                var releases = GroupRuntime.preUnloads();
                var key = new imsng.player_to_player.registry.ChunkKey(
                        level.dimension().location().toString(), pos.x, pos.z);
                if (uploads != null && claims != null && claims.isClaimed(key)
                        && releases != null && !releases.isReleasing(key)) {
                    var full = level.getChunkSource().getChunkNow(pos.x, pos.z);
                    if (full != null) {
                        uploads.enqueue(key, imsng.player_to_player.group.ChunkState.snapshot(level, full));
                    }
                }
            }
        }
        return original.call(io, pos, tag);
    }
}
