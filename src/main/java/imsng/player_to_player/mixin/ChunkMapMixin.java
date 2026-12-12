package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.ChunkClaimClient;
import imsng.player_to_player.group.ChunkState;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.LoginAnchorPolicy;
import imsng.player_to_player.group.LoginLoadGuard;
import imsng.player_to_player.group.PresyncStore;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.server.IdleSimulation;
import com.mojang.datafixers.util.Either;
import net.minecraft.Util;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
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
import java.util.function.Consumer;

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

    // ------------------------------------------------- 注入点二：加载门控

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
            ChunkMap map, ChunkPos pos, Operation<CompletableFuture<Optional<CompoundTag>>> original) {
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
        CompletableFuture<Optional<CompoundTag>> composed = ready
                .thenCompose(ignored -> claims.claimWithRetry(key))
                .thenCompose(outcome -> PresyncStore.awaitPublication(key).thenApply(ignored -> outcome))
                .thenCompose(outcome -> {
                    if (outcome.hasServerData()) return claims.fetchChunkData(key);
                    return CompletableFuture.completedFuture(Optional.ofNullable(PresyncStore.take(key)));
                })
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
        return player_to_player$guardLoginWait(claims, key, composed).thenApplyAsync(terrain -> {
            if (GroupRuntime.claims() != claims || !claims.isClaimed(key)) {
                throw new IllegalStateException("安装附属状态前区块已移交 " + key);
            }
            ChunkState.install(level, pos, terrain);
            return terrain;
        }, mainThreadExecutor);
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
