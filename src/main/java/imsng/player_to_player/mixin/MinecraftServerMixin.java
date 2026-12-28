package imsng.player_to_player.mixin;

import imsng.player_to_player.config.GlobalConfig;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.GroupControlTasks;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.world.SpawnChunkPolicy;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.progress.ChunkProgressListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 出生点常加载区块禁用（规范出处：player_to_player-prompt.txt
 * "装载了该模组的服务器不加载出生点常加载区块"；见 docs/DESIGN.md "出生点常加载禁用"）。
 * <p>
 * <b>覆盖范围</b>：本 mixin 只负责<b>启动预热</b>这一条入口（{@code prepareLevels}）。
 * 每次登录还会经过 {@code ServerPlayer.fudgeSpawnLocation} 同步加载共享出生点区块，
 * 受管组世界的该入口由 {@code ServerPlayerMixin} 取消，避免读取玩家存档前加载无关的
 * 共享出生点。运行时 {@code /setworldspawn} 重新添加 START 票据的入口则由
 * {@code ServerLevelMixin} 拦截；三处分别保护启动、登录和出生点变更路径。
 * <p>
 * <b>注入点选择理由</b>：{@code MinecraftServer.prepareLevels(ChunkProgressListener)}
 * 是原版启动流程中唯一负责"出生点预热"的方法：它给出生点挂 START 级 ticket
 * （常加载来源）、阻塞等待周边区块全部就绪、再启动强制区块（forced chunks）。
 * 在 HEAD 直接取消即可一并跳过这三件事，避免与玩家实际位置无关的常驻出生区块。
 * 玩家真实出生、重生和视距所需的加载仍由各自路径处理。相比之下若去改
 * DistanceManager/TicketType 等更深层结构，侵入面大且版本脆弱。
 * <p>
 * <b>配置门控</b>：SERVER / PROXY_SERVER 模式且
 * {@link GlobalConfig#disableSpawnChunks} 为 true 时取消；这两种模式可通过关闭该配置
 * 恢复原版行为，配置尚未装载时也放行。CLIENT 模式下，组世界从预置阶段起始终跳过
 * 预热，普通单人世界不受影响；具体判定与运行期入口共用 {@link SpawnChunkPolicy}。
 * <p>
 * <b>已知风险</b>：
 * <ul>
 *   <li>组端启动时的显式强加载由 {@link GroupRuntime#tryAttach} 在初始化申请通道后恢复；</li>
 *   <li>首位玩家加入时出生点区块未预热，登录瞬间的区块由主客户端演算供给，
 *       这正是本模组的设计路径；</li>
 *   <li>prepareLevels 是 private 方法，mixin 注入不受访问级别限制，
 *       已用 javap 对 mojmap 1.20.4 核实其签名为
 *       {@code prepareLevels(Lnet/minecraft/server/level/progress/ChunkProgressListener;)V}。</li>
 * </ul>
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {

    @Unique
    private static final Logger player_to_player$LOGGER =
            LoggerFactory.getLogger("player_to_player/mixin");

    /** 一轮维度演算只有一个入口和一个出口。下界、末地与主世界共用同一次冻结裁决。 */
    @Inject(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;getAllLevels()Ljava/lang/Iterable;"))
    private void player_to_player$beginLevels(java.util.function.BooleanSupplier budget, CallbackInfo ci) {
        GroupRuntime.beginLevelTurn((MinecraftServer) (Object) this);
    }

    /** 原版此处已完成所有维度的实体、方块实体和邻居回调，尚未处理新一轮玩家连接。 */
    @Inject(method = "tickChildren(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;getConnection()Lnet/minecraft/server/network/ServerConnectionListener;"))
    private void player_to_player$endLevels(java.util.function.BooleanSupplier budget, CallbackInfo ci) {
        GroupRuntime.endLevelTurn((MinecraftServer) (Object) this);
    }

    /**
     * 未进入同步区块等待时由正常服务器轮询推进迁移控制任务；每次最多执行一项，
     * 原版任务队列保持独立，区块等待入口也不会因此重入游戏指令。
     */
    @Inject(method = "pollTask()Z", at = @At("HEAD"), cancellable = true)
    private void player_to_player$pollMigrationControlTasks(CallbackInfoReturnable<Boolean> cir) {
        if (GroupControlTasks.poll((MinecraftServer) (Object) this)) {
            cir.setReturnValue(true);
        }
    }

    /** 只包装每 tick 执行完常规任务后的休眠条件，不打断区块等待、卸载和保存。 */
    @ModifyArg(method = "waitUntilNextTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;managedBlock(Ljava/util/function/BooleanSupplier;)V"),
            index = 0)
    private java.util.function.BooleanSupplier player_to_player$retirementWait(
            java.util.function.BooleanSupplier elapsed) {
        return GroupControlTasks.tickWait((MinecraftServer) (Object) this, elapsed);
    }

    /**
     * 1.20.4 会在 saveAllChunks 之前执行一次或多次不模拟世界的区块维护。
     * 其中的卸载路径同样会调用 ChunkMap.save，保留原有期限、票据和存盘顺序。
     */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "stopServer",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerChunkCache;tick(Ljava/util/function/BooleanSupplier;Z)V"),
            require = 0)
    private void player_to_player$retiredDrain(net.minecraft.server.level.ServerChunkCache source,
            java.util.function.BooleanSupplier budget, boolean simulate,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (simulate || !server.isStopped() || !GroupRuntime.writerRetired() || !server.isSameThread()
                || !GroupRuntime.isManagedServer(server) || source.getLevel().getServer() != server) {
            original.call(source, budget, simulate);
            return;
        }
        long start = System.nanoTime();
        int writes = imsng.player_to_player.group.RetiredFlush.drain(source.chunkMap,
                () -> original.call(source, budget, simulate));
        if (writes > 0) player_to_player$LOGGER.info("[P2P-DIAG] event=retired_pack phase=unload columns={} elapsed_ms={}",
                writes, (System.nanoTime() - start) / 1_000_000);
    }

    /** 退休后的独立计算实例已经停止模拟。普通存盘、快速退出、中心和单人世界一律不改顺序。 */
    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "saveAllChunks",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerLevel;save(Lnet/minecraft/util/ProgressListener;ZZ)V"),
            require = 0)
    private void player_to_player$retiredLevel(net.minecraft.server.level.ServerLevel level,
            net.minecraft.util.ProgressListener listener, boolean flush, boolean skip,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (!flush || skip || !server.isStopped() || !GroupRuntime.writerRetired()
                || !GroupRuntime.isManagedLevel(level) || !server.isSameThread()) {
            original.call(level, listener, flush, skip);
            return;
        }
        imsng.player_to_player.group.RetiredFlush.dimension(level.getChunkSource().chunkMap,
                () -> original.call(level, listener, flush, skip));
    }

    @Unique private long player_to_player$drainWait;
    @Unique private int player_to_player$drainCycles;

    @Inject(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerConnectionListener;stop()V", shift = At.Shift.AFTER))
    private void player_to_player$measureNetwork(CallbackInfo ci) {
        if (GroupRuntime.isManagedServer((MinecraftServer) (Object) this))
            GroupRuntime.markFreezeStage("network_stopped");
    }

    @Inject(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/players/PlayerList;removeAll()V", shift = At.Shift.AFTER))
    private void player_to_player$measurePlayers(CallbackInfo ci) {
        if (GroupRuntime.isManagedServer((MinecraftServer) (Object) this))
            GroupRuntime.markFreezeStage("players_saved");
    }

    @com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation(method = "stopServer",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;waitUntilNextTick()V"))
    private void player_to_player$measureWait(MinecraftServer world,
            com.llamalad7.mixinextras.injector.wrapoperation.Operation<Void> original) {
        if (!GroupRuntime.isManagedServer(world)) { original.call(world); return; }
        long start = System.nanoTime();
        original.call(world);
        player_to_player$drainWait += System.nanoTime() - start;
        player_to_player$drainCycles++;
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void player_to_player$measureStop(CallbackInfo ci) {
        if (GroupRuntime.isManagedServer((MinecraftServer) (Object) this))
            GroupRuntime.markFreezeStage("vanilla_stop");
    }

    @Inject(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;saveAllChunks(ZZZ)Z"))
    private void player_to_player$measureDrain(CallbackInfo ci) {
        if (GroupRuntime.isManagedServer((MinecraftServer) (Object) this)) {
            GroupRuntime.markFreezeStage("vanilla_drained");
            player_to_player$LOGGER.info("[P2P-DIAG] event=vanilla_drain cycles={} wait_ms={}",
                    player_to_player$drainCycles, player_to_player$drainWait / 1_000_000);
        }
    }

    @Inject(method = "stopServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;saveAllChunks(ZZZ)Z", shift = At.Shift.AFTER))
    private void player_to_player$measureSaved(CallbackInfo ci) {
        if (GroupRuntime.isManagedServer((MinecraftServer) (Object) this))
            GroupRuntime.markFreezeStage("vanilla_saved");
    }

    /**
     * 在 prepareLevels 头部按配置整体跳过出生点常加载与等待。
     */
    @Inject(
            method = "prepareLevels(Lnet/minecraft/server/level/progress/ChunkProgressListener;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void player_to_player$skipSpawnPreparation(ChunkProgressListener listener, CallbackInfo ci) {
        NodeContext ctx = NodeContext.get();
        // GroupRuntime 在打开组世界前 arm，早于 SERVER_STARTED 的实际接管；不能只
        // 检查 isManagedLevel，否则启动窗口内仍会留下原版 START 常驻票据。
        if (!SpawnChunkPolicy.shouldDisable(ctx.mode(), GroupRuntime.isArmedOrActive(), ctx.config())) {
            return;
        }
        if (ctx.isClient()) {
            // 1.20.4 原版会挂半径 11 的 START 票据并等待 441（21×21）个 ticking
            // 区块生成完成；跳过整段预热，避免无关远端区块在玩家实际登录前被加载。
            player_to_player$LOGGER.info("组客户端集成服务端：已跳过出生点常加载区块预热");
        } else {
            player_to_player$LOGGER.info(
                    "已跳过出生点常加载区块的预热与等待（mode={}，disableSpawnChunks=true）",
                    ctx.mode().id());
        }
        ci.cancel();
    }
}
