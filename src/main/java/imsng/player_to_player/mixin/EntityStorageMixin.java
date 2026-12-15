package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.group.EntityColumnCache;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.server.IdleSimulation;
import imsng.player_to_player.group.EntityColumnIndex;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.entity.ChunkEntities;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 组端替换实体读盘的数据来源，挂起中心的登录临时列与真实存档隔离。
 * 反序列化、数据升级、乘客递归和 UUID 去重仍由原版完成。
 * 缓存仅由维度主线程访问。实体退到不可见区时可能比地形早几百 tick 写盘，必须记住最后一列，
 * 包括所有实体都被取走时的显式空列。没有本次授权的坐标也绝不读取上次游戏的本地实体。
 */
@Mixin(EntityStorage.class)
public abstract class EntityStorageMixin implements EntityColumnCache {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private IOWorker worker;
    @Shadow @Final private LongSet emptyChunks;
    @Unique private final EntityColumnIndex player_to_player$columns = new EntityColumnIndex();

    // SERVER_STOPPING 会先关闭中心服务，随后原版才保存世界。绑定必须覆盖最后一次存盘，
    // 不能在停服时重新根据已经置空的服务单例决定是否将临时空列写回。
    @Unique private boolean player_to_player$managedCenter;

    @Override public void player_to_player$bindCenter() {
        player_to_player$managedCenter = true;
    }

    /**
     * 玩家经过物理服登录时，实体可能正在工作服跨列移动。临时视图读入两代磁盘列会重复
     * 登记同一个 UUID。直接交给原版管理器一列空结果，不触碰反序列化队列和 emptyChunks。
     * 无人接管（含交回排空阶段）仍走原有的权威列缓存。WAL 物化直接使用底层 IOWorker。
     */
    @Inject(method = "loadEntities", at = @At("HEAD"), cancellable = true)
    private void player_to_player$readTemporaryColumn(ChunkPos pos,
            CallbackInfoReturnable<CompletableFuture<ChunkEntities<Entity>>> result) {
        if (player_to_player$managedCenter && !IdleSimulation.owns(level)) {
            result.setReturnValue(CompletableFuture.completedFuture(new ChunkEntities<>(pos, List.of())));
        }
    }

    /** 在原版将坐标加入 emptyChunks 或安排写盘之前拦截，避免卸载时把权威实体清掉。 */
    @Inject(method = "storeEntities", at = @At("HEAD"), cancellable = true)
    private void player_to_player$ignoreTemporarySave(ChunkEntities<Entity> entities, CallbackInfo ci) {
        if (player_to_player$managedCenter && !IdleSimulation.owns(level)) ci.cancel();
    }

    @Override public IOWorker player_to_player$entityWorker() { return worker; }

    @Override public void player_to_player$install(long key, CompoundTag column, long tick) {
        emptyChunks.remove(key);
        player_to_player$columns.put(key, column, tick,
                ((LevelStateAccess) level).player_to_player$entityManager()::isLoaded);
    }

    @Override public boolean player_to_player$accepts(long key, java.util.UUID id) {
        if (!GroupRuntime.isManagedLevel(level) && !IdleSimulation.owns(level)) return true;
        return player_to_player$columns.accepts(key, id)
                && !((LevelStateAccess) level).player_to_player$entityManager().isLoaded(id);
    }

    @Override public CompoundTag player_to_player$column(long key) {
        return player_to_player$columns.read(key, ((LevelStateAccess) level).player_to_player$entityManager()::isLoaded);
    }

    @Override public void player_to_player$forget(long key) {
        player_to_player$columns.remove(key);
    }

    @WrapOperation(method = "loadEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/storage/IOWorker;loadAsync(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Optional<CompoundTag>> player_to_player$read(
            IOWorker io, ChunkPos pos, Operation<CompletableFuture<Optional<CompoundTag>>> original) {
        if (!GroupRuntime.isManagedLevel(level) && !IdleSimulation.owns(level)) return original.call(io, pos);
        CompoundTag column = player_to_player$column(pos.toLong());
        return CompletableFuture.completedFuture(Optional.ofNullable(column == null ? null : column.copy()));
    }

    @WrapOperation(method = "storeEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/storage/IOWorker;store(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/nbt/CompoundTag;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> player_to_player$remember(IOWorker io, ChunkPos pos, CompoundTag tag,
            Operation<CompletableFuture<Void>> original) {
        // 中心临时接管的三列统一从同一版本的 WAL 物化，防止延迟卸载覆盖已经交回的新实体。
        if (IdleSimulation.owns(level)) {
            if (player_to_player$columns.containsKey(pos.toLong()))
                player_to_player$columns.put(pos.toLong(), tag, level.getGameTime(), id -> false);
            return CompletableFuture.completedFuture(null);
        }
        if (GroupRuntime.isManagedLevel(level) && player_to_player$columns.containsKey(pos.toLong())) {
            // 原版从本列的现有实体生成数据，写入时它们可能尚未从管理器注销。
            CompoundTag previous = player_to_player$columns.put(pos.toLong(), tag, level.getGameTime(), id -> false);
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
