package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.ChunkClaimClient;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.GenerationFringe;
import imsng.player_to_player.group.SplitMonitor;
import imsng.player_to_player.group.LoginAnchorPolicy;
import imsng.player_to_player.group.LoginLoadGuard;
import imsng.player_to_player.group.ChunkLoadMetrics;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.server.IdleSimulation;
import com.mojang.datafixers.util.Either;
import net.minecraft.Util;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 只对受管组端替换读盘来源，仍由原版执行数据升级、生成、票据调度和最终卸载。
 * 物理服挂起时禁止陈旧内存副本写回，避免覆盖主端已提交的区块。
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {

    @Unique
    private static final Logger player_to_player$LOGGER =
            LoggerFactory.getLogger("player_to_player/mixin");

    /** 所属维度（mojmap: ChunkMap#level，package-private final，javap 已核实）。 */
    @Shadow
    @Final
    ServerLevel level;

    @Shadow @Final private net.minecraft.util.thread.BlockableEventLoop<Runnable> mainThreadExecutor;

    /** 物理服务端存盘取消只在首次生效时打日志，避免每次卸载刷屏。 */
    @Unique
    private static volatile boolean player_to_player$saveBlockLogged = false;

    /**
     * 排队时玩家可能立刻折返，原版会从 pendingUnloads 取回同一 holder。
     * 在主线程执行原版回调的前一刻核对两个身份，过时的任务仍交给原版取消或重排。
     * 只有确定要移除的 holder 才捕获最终态。网络确认期间允许原版清理内存，
     * 由同坐标下一次 readChunk 等待可靠释放，避免服务端主线程阻塞在网络上。
     */
    @WrapOperation(method = "scheduleUnload", at = @At(value = "INVOKE", remap = false,
            target = "Ljava/util/concurrent/CompletableFuture;thenAcceptAsync(Ljava/util/function/Consumer;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> player_to_player$confirmUnload(
            CompletableFuture<ChunkAccess> save, Consumer<ChunkAccess> callback, Executor executor,
            Operation<CompletableFuture<Void>> original, long pos, ChunkHolder holder) {
        if (!GroupRuntime.isManagedLevel(level) && !IdleSimulation.owns(level)) return original.call(save, callback, executor);
        // 这里必须早于等待 save。save 本身也在等 EMPTY 的申请结果，若等到回调中才撤销，
        // 一块已远离、仍被邻组占有的地形能让整个旧 holder 的卸载永远无法开始。
        if (GroupRuntime.isManagedLevel(level) && !ChunkLevel.isLoaded(holder.getTicketLevel())
                && ((ChunkMapSplitAccess) this).player_to_player$pendingUnloads().get(pos) == holder) {
            ChunkClaimClient claims = GroupRuntime.claims();
            ChunkPos at = holder.getPos();
            if (claims != null) claims.retirePendingLoad(
                    new ChunkKey(level.dimension().location().toString(), at.x, at.z));
        }
        Consumer<ChunkAccess> checked = chunk -> {
            boolean confirmed = chunk != null && holder.getChunkToSave() == save
                    && ((ChunkMapSplitAccess) this).player_to_player$pendingUnloads().get(pos) == holder;
            if (confirmed && IdleSimulation.owns(level)) IdleSimulation.unloading(level, chunk);
            else if (confirmed && GroupRuntime.isManagedLevel(level)) GroupRuntime.beginChunkPreUnload(level, save);
            callback.accept(chunk);
            // 退出兜底路径可能在原版回调内再次取快照，不能提早丢掉休眠实体。
            if (confirmed) ChunkState.forget(level, pos);
        };
        return original.call(save, checked, executor);
    }

    @Unique private final GenerationFringe player_to_player$fringe = new GenerationFringe();
    @Shadow abstract ChunkHolder updateChunkScheduling(long pos, int level, ChunkHolder holder, int previous);
    @Shadow protected abstract boolean promoteChunkMap();
    @Shadow @Final private it.unimi.dsi.fastutil.longs.LongSet toDrop;

    /**
     * 将冻结分离事务中的遗留数据或长期闲置的结构起点缓存交给本轮原版卸载。
     * 整批降级和恢复在同一次 processUnloads 内配对，DistanceManager 的真实票据不变。
     * 原版会先从更新表移除旧 holder，按保存链执行 scheduleUnload，再由可靠释放写回。
     * 若本 tick 时间预算耗尽，原版 updateChunkScheduling 从 pendingUnloads 取回旧实例，
     * 尚未执行的回调会按身份检查失效，下轮再试。绝不绕过原版直接删表或清空 future。
     */
    @WrapOperation(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;processUnloads(Ljava/util/function/BooleanSupplier;)V"))
    private void player_to_player$drainGenerationFringe(ChunkMap map, BooleanSupplier time, Operation<Void> unload) {
        var regions = SplitMonitor.settledDrain(level);
        if ((regions.isEmpty() && !player_to_player$fringe.idleDue(level)) || !toDrop.isEmpty() || !time.getAsBoolean()) {
            unload.call(map, time);
            return;
        }
        var batch = player_to_player$fringe.select(level, regions);
        // 查遍邻居的保存链也会消耗时间。若此刻已没预算，原版通常只会排队，
        // 无法执行卸载回调，避免无效地降级再恢复整批 holder。
        if (batch.isEmpty() || !time.getAsBoolean()) {
            if (regions.isEmpty()) player_to_player$fringe.deferIdle();
            unload.call(map, time);
            return;
        }
        var access = (ChunkMapSplitAccess) map;
        var distance = (DistanceManagerAccess) map.getDistanceManager();
        int absent = ChunkLevel.MAX_LEVEL + 1;
        try {
            for (var item : batch) {
                updateChunkScheduling(item.holder().getPos().toLong(), absent, item.holder(), item.ticket());
            }
            unload.call(map, time);
        } finally {
            for (var item : batch) {
                long key = item.holder().getPos().toLong();
                var current = access.player_to_player$updatingChunks().get(key);
                // 回调中若有其他模组重新调度了该坐标，不能以过时等级覆盖其新需求。
                if (current != null && (current != item.holder() || current.getTicketLevel() != absent)) continue;
                var restored = updateChunkScheduling(key, item.ticket(), current, absent);
                if (restored != item.holder()) distance.player_to_player$futureUpdates().add(restored);
            }
            // 立即发布新调度表。回到 ServerChunkCache.tick 后原版还会清理四项最近访问缓存。
            promoteChunkMap();
        }
    }

    // ------------------------------------------------- 注入点二：加载门控

    @Unique private final ChunkLoadMetrics player_to_player$loads = new ChunkLoadMetrics();

    /**
     * 1.20.4 的 schedule 会先对父阶段做一次 getNow。网络读还没回来时，即使存档已是
     * FULL，这次探测也会落到 scheduleChunkGeneration，后者立即向四周展开生成依赖。
     * 只截获原版自己允许无邻居加载的宽范围阶段。LIGHT 保持原版的票据和邻域，
     * EMPTY、半径为零的阶段及未受管世界完全不经过等待分支。
     */
    @WrapOperation(method = "schedule", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;scheduleChunkGeneration(Lnet/minecraft/server/level/ChunkHolder;Lnet/minecraft/world/level/chunk/ChunkStatus;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> player_to_player$resolveTerrain(
            ChunkMap map, ChunkHolder holder, ChunkStatus status,
            Operation<CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>> generate) {
        if (status.getRange() <= 0 || status.hasLoadDependencies() || !GroupRuntime.isManagedLevel(level)) {
            return generate.call(map, holder, status);
        }
        // 原版刚刚完成父阶段调度。只取原 future，不新建票据，也不直接读取尚未升级的 NBT。
        var parent = holder.getFutureIfPresentUnchecked(status.getParent());
        if (parent.isDone()) return generate.call(map, holder, status);
        var read = holder.getFutureIfPresentUnchecked(ChunkStatus.EMPTY);
        return read.thenComposeAsync(loaded -> {
            if (loaded.left().isEmpty() || !player_to_player$stillNeeded(holder, status, parent)) {
                return ChunkHolder.UNLOADED_CHUNK_FUTURE;
            }
            if (!loaded.left().get().getStatus().isOrAfter(status)) {
                // 新地形或半成品立即交回原版，让本区块与邻区的后续生成并行。
                player_to_player$loads.recordGeneration(status);
                return generate.call(map, holder, status);
            }
            // 已有存档也必须走父阶段（结构、光照等有实际的加载回调）。父阶段完成后
            // 重走原版 schedule 的 load 路径，保留原有回调及进度通知。此时 parent 已完成，
            // 即使模组降低了 Status，再次落入生成分支也不会递归等待。
            return parent.thenComposeAsync(result -> {
                if (result.left().isEmpty() || !player_to_player$stillNeeded(holder, status, parent)) {
                    return ChunkHolder.UNLOADED_CHUNK_FUTURE;
                }
                player_to_player$loads.recordReuse();
                return map.schedule(holder, status);
            }, mainThreadExecutor);
        }, mainThreadExecutor);
    }

    /** 回调只在服务端主线程读取原版容器，核对同一实例、同一父阶段及当前票据等级。 */
    @Unique
    private boolean player_to_player$stillNeeded(ChunkHolder holder, ChunkStatus status, CompletableFuture<?> parent) {
        return GroupRuntime.isManagedLevel(level)
                && ((ChunkMapSplitAccess) this).player_to_player$updatingChunks().get(holder.getPos().toLong()) == holder
                && ChunkLevel.isLoaded(holder.getTicketLevel())
                && ChunkLevel.generationStatus(holder.getTicketLevel()).isOrAfter(status)
                && holder.getFutureIfPresentUnchecked(status.getParent()) == parent;
    }

    /**
     * 受管世界的原版异常降级会绕过所有权检查。取消、超时和升级失败都应保持未加载。
     */
    @Inject(method = "handleChunkLoadFailure", at = @At("HEAD"), cancellable = true)
    private void player_to_player$finishTransferredLoad(
            Throwable error, ChunkPos pos,
            CallbackInfoReturnable<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> cir) {
        if (GroupRuntime.isManagedLevel(level) || IdleSimulation.owns(level) || ChunkClaimClient.isTransferredFailure(error)) {
            // 1.20.4 也会把普通 CompletionException 降级成空 ProtoChunk。受管世界只有
            // 明确缺块才可走生成分支，超时、取消、损坏和网络异常都必须保持未加载。
            if (!ChunkClaimClient.isTransferredFailure(error)) {
                player_to_player$LOGGER.error("权威区块加载失败，禁止以空区块覆盖: {}", pos, error);
            }
            cir.setReturnValue(ChunkHolder.UNLOADED_CHUNK);
        }
    }

    /**
     * 只包装实际加载链的读盘调用。1.20.4 的 isExistingChunkFull 也会在保存
     * ProtoChunk 时同步 join 同一个 readChunk。后者只探测本地磁盘，若向中心
     * 重新申请会在卸载中夺回刚刚释放的区块，甚至阻塞整个服务器线程。
     */
    @WrapOperation(method = "scheduleChunkLoad", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;readChunk(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Optional<CompoundTag>> player_to_player$gateChunkLoad(
            ChunkMap map, ChunkPos pos, Operation<CompletableFuture<Optional<CompoundTag>>> original,
            @Share("holderRead") LocalRef<CompletableFuture<Optional<CompoundTag>>> token) {
        if (IdleSimulation.owns(level)) {
            return IdleSimulation.read(level, pos, mainThreadExecutor);
        }
        if (!GroupRuntime.isManagedLevel(this.level)) return original.call(map, pos);
        ChunkClaimClient claims = GroupRuntime.claims();
        if (claims == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("组端已停止"));
        }
        ChunkKey key = new ChunkKey(this.level.dimension().location().toString(), pos.x, pos.z);
        // 本地 MCA 可能是较早的缓存，同种子或同世界也不能证明它是当前版本。
        var releases = GroupRuntime.preUnloads();
        CompletableFuture<Void> ready = releases == null
                ? CompletableFuture.completedFuture(null) : releases.awaitRelease(key);
        player_to_player$fringe.onLoad();
        var load = claims.loadForHolder(key, ready);
        token.set(load);
        CompletableFuture<Optional<CompoundTag>> composed = load
                .thenApplyAsync(opt -> opt.map(tag -> {
                    // 升级旧存档后再查坐标和 Status，兼容原版将旧版 Level 结构展开。
                    // 原版对缺失 Status 会直接新建空区块，必须在这里拦住损坏的数据。
                    CompoundTag upgraded = ((ChunkMapAccess) this).player_to_player$upgradeChunkTag(tag);
                    if (!upgraded.contains("xPos", 3) || !upgraded.contains("zPos", 3)
                            || upgraded.getInt("xPos") != key.x() || upgraded.getInt("zPos") != key.z()
                            || upgraded.getString("Status").isBlank()) {
                        throw new IllegalStateException("权威区块字段缺失或坐标不符: " + key.asString());
                    }
                    return upgraded;
                }), Util.backgroundExecutor());
        // 看门狗先决定本次授权是否仍有效，迟到的网络包不能污染下一次同坐标加载。
        return player_to_player$guardLoginWait(claims, key, composed).whenComplete((ignored, error) -> {
            // 网络读失败、登录超时及 NBT 校验失败均可能发生在授予之后。按本次令牌回收，
            // 迟到的失败回调不影响玩家折返后已排队的新一代加载。
            if (error != null) claims.retirePendingLoad(key, load);
        });
    }

    /**
     * 将附属列安装和原版 ChunkSerializer.read 放入同一主线程回调，解析成功才消费令牌。
     * 两次注入只通过当前 scheduleChunkLoad 调用栈传递令牌，不能用坐标猜测是哪一代。
     * 损坏的存档会让原版返回未加载，此时没有可供 scheduleUnload 保存的区块，必须在这里
     * 可靠归还授权，否则后续同坐标加载会一直被自己的旧申请阻塞。
     */
    @WrapOperation(method = "scheduleChunkLoad", at = @At(value = "INVOKE", remap = false,
            target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> player_to_player$installAndDecode(
            CompletableFuture<Optional<CompoundTag>> input,
            Function<Optional<CompoundTag>, Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> decode,
            Executor executor, Operation<CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>> original,
            ChunkPos pos, @Share("holderRead") LocalRef<CompletableFuture<Optional<CompoundTag>>> token) {
        var load = token.get();
        if (load == null) return original.call(input, decode, executor);
        ChunkClaimClient claims = GroupRuntime.claims();
        ChunkKey key = new ChunkKey(level.dimension().location().toString(), pos.x, pos.z);
        Function<Optional<CompoundTag>, Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> checked = terrain -> {
            if (claims == null || GroupRuntime.claims() != claims || !claims.isCurrentHolderLoad(key, load)) {
                throw new ChunkClaimClient.ChunkLoadRetiredException("区块已移交 " + key);
            }
            boolean delivered = false;
            try {
                ChunkState.install(level, pos, terrain);
                var result = decode.apply(terrain);
                if (result.left().isEmpty()) return result;
                delivered = claims.deliverToHolder(key, load);
                if (!delivered) throw new ChunkClaimClient.ChunkLoadRetiredException("解码期间区块已移交 " + key);
                player_to_player$loads.recordRead(terrain.isPresent(), key.dimension());
                return result;
            } finally {
                if (!delivered) ChunkState.discardFailedInstall(level, pos);
            }
        };
        return original.call(input, checked, executor).whenComplete((result, error) -> {
            if (claims != null && (error != null || result.left().isEmpty())) claims.retirePendingLoad(key, load);
        });
    }

    /**
     * 登录期加载看门狗（P0-3）。
     * <p>
     * 被拒的 claim 会让 future 一直悬置，而原版登录会在服务端主线程同步
     * {@code join()} 这个区块 future（{@code ServerChunkCache.getChunk} 经
     * {@code managedBlock} 等），历史事故里主线程被挂住 295 秒。
     * {@code scheduleChunkLoad} 由区块调度在主线程发起，因此这里对"登录窗口 + 服务端主线程"
     * 的组合加载武装：
     * <ul>
     *   <li>5 秒 WARN：区块键、阻塞组、玩家/维度/锚点、调用栈；</li>
     *   <li>60 秒硬超时：<b>仅当同一个登录窗口仍然有效</b>时，以
     *       {@link LoginLoadGuard.LoginLoadTimeoutException} 异常结束本次加载。</li>
     * </ul>
     * 看门狗异常由 handleChunkLoadFailure 转换为未加载，禁止生成空区块。
     */
    @Unique
    private CompletableFuture<Optional<CompoundTag>> player_to_player$guardLoginWait(
            ChunkClaimClient claims, ChunkKey key,
            CompletableFuture<Optional<CompoundTag>> composed) {
        if (!LoginLoadGuard.isLoginPhase()) {
            return composed;
        }
        LoginLoadGuard.recordClaim(key);
        // 共享出生点区块在登录期出现 = P0-1 没有覆盖到的路径，留下 WARN + 调用栈
        net.minecraft.core.BlockPos spawn = this.level.getSharedSpawnPos();
        if (LoginAnchorPolicy.isSharedSpawnChunk(
                spawn.getX(), spawn.getZ(), key.x(), key.z())) {
            LoginLoadGuard.warnSpawnChunkClaim(key);
        }
        boolean serverThread = this.level.getServer() != null
                && this.level.getServer().isSameThread();
        if (!LoginAnchorPolicy.shouldArmSyncWatchdog(true, serverThread)) {
            return composed;
        }
        return LoginLoadGuard.guard(key, composed,
                () -> player_to_player$describeClaimDiagnostics(claims, key), true);
    }

    /** 看门狗告警/超时时使用的只读 claim 诊断。 */
    @Unique
    private static String player_to_player$describeClaimDiagnostics(
            ChunkClaimClient claims, ChunkKey key) {
        ChunkClaimClient.ClaimDiagnostics diagnostics = claims.diagnostics(key);
        if (diagnostics == null) {
            return "阻塞组=未知（尚未收到拒绝应答或正在等待服务端/网络）";
        }
        return "阻塞组=" + diagnostics.blockingGroup()
                + " 阻塞区块=" + diagnostics.blockingChunk()
                + " 尝试=" + diagnostics.attempts()
                + " 首次拒绝=" + diagnostics.firstDeniedAtMillis() + "ms"
                + " 最近拒绝=" + diagnostics.lastDeniedAtMillis() + "ms";
    }

    /** 交权后的原版停服存盘也需要编码数百列。仅缩短单值调色板的编码，不跳过存盘或刷新。 */
    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/storage/ChunkSerializer;write(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;)Lnet/minecraft/nbt/CompoundTag;"),
            require = 0)
    private CompoundTag player_to_player$retiredTerrainWrite(ServerLevel world, ChunkAccess chunk,
                                                             Operation<CompoundTag> original) {
        if (!GroupRuntime.writerRetired()) return original.call(world, chunk);
        return imsng.player_to_player.group.RetiredFlush.serialize(this, () -> original.call(world, chunk));
    }

    /** 仅作用于原版整批保存末尾的 flushWorker，缺少兼容注入点时退回原版同步实现。 */
    @WrapOperation(method = "saveAllChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;flushWorker()V"), require = 0)
    private void player_to_player$finalTerrainFlush(ChunkMap map, Operation<Void> original) {
        if (GroupRuntime.writerRetired())
            imsng.player_to_player.group.RetiredFlush.terrain(map, () -> original.call(map));
        else original.call(map);
    }

    // -------------------------------------------- 注入点三：物理服务端存盘取消
    @Inject(method = "save", at = @At("HEAD"), cancellable = true)
    private void player_to_player$blockPhysicalServerSave(
            ChunkAccess chunk, CallbackInfoReturnable<Boolean> cir) {
        NodeContext ctx = NodeContext.get();
        GlobalConfig config = ctx.config();
        if (config == null || !ctx.isServer() || (!config.suspendWorldTick
                && !imsng.player_to_player.metadata.MetadataService.isAuthorityActive(level.getServer()))) {
            return; // 客户端（含集成服务端）与未挂起的服务端：原版存盘
        }
        if (!player_to_player$saveBlockLogged) {
            player_to_player$saveBlockLogged = true;
            player_to_player$LOGGER.info(
                    "物理服务端区块存盘已取消（世界演算已下放）："
                            + "MCA 从权威日志物化，防止陈旧内存态覆盖");
        }
        cir.setReturnValue(false);
    }
}
