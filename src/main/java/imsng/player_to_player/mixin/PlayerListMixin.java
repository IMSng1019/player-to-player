package imsng.player_to_player.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import imsng.player_to_player.group.GroupRuntime;
import imsng.player_to_player.group.RespawnGate;
import imsng.player_to_player.group.ChunkTimestamps;
import imsng.player_to_player.metadata.MetadataClient;
import net.minecraft.nbt.CompoundTag;
import imsng.player_to_player.group.LoginLoadGuard;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 登录窗口（P0-3 诊断/兜底）的权威开启点。
 *
 * <p>{@code PlayerList.placeNewPlayer} 在同一服务端线程上连续完成
 * {@code load(playerdata)} → {@code setServerLevel} → {@code addNewPlayer}，
 * 是"登录锚点 + 登录期区块加载"的准确边界。窗口从这里开启、由
 * {@code GroupServerHooks} 的 JOIN 回调结束：
 * <ul>
 *   <li>比 {@code ServerPlayer} 构造器更精确：死亡重生只走构造器、不走
 *       {@code placeNewPlayer}，因此不会产生假的 120 秒登录窗口；</li>
 *   <li>比 JOIN 更早：playerdata 读取与 addNewPlayer 触发的区块加载都在窗口内。</li>
 * </ul>
 * 构造器内另有只覆盖 {@code fudgeSpawnLocation} 的短窗口（{@code ServerPlayerMixin}）。
 */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    // 物理服用于原版准入的临时实体可能晚于计算服被移除。若已载入完整的权威快照，
    // 原版离开时不得把旧背包、旧统计和旧进度覆盖回中心。首登和未接管的服务器仍走原版。
    @org.spongepowered.asm.mixin.Unique
    private final java.util.Set<ServerPlayer> player_to_player$lobbyPlayers =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    @Inject(method = "save", at = @At("HEAD"), cancellable = true)
    private void player_to_player$protectProfile(ServerPlayer player, CallbackInfo ci) {
        if (player_to_player$lobbyPlayers.contains(player)) ci.cancel();
    }


    /**
     * 保留 PlayerList 中的连接和身份，跳过旧坐标的实体追踪与视距票。此时原维度的区块
     * 可能已交给第三组。后续由原版 PlayerList.respawn 创建新实体、挂入已获准的目标世界。
     * 未点击的玩家需要重新看到死亡界面，不能用一次重连代替他的选择。
     */
    @WrapWithCondition(method = "placeNewPlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;addNewPlayer(Lnet/minecraft/server/level/ServerPlayer;)V"))
    private boolean player_to_player$attachLivePlayer(ServerLevel level, ServerPlayer player) {
        RespawnGate.Request request = (RespawnGate.Request) player;
        if (!GroupRuntime.isManagedLevel(level) || !request.player_to_player$detachedLogin()) return true;
        player.setRemoved(Entity.RemovalReason.DISCARDED);
        if (!request.player_to_player$waitingForRespawn()) {
            var food = player.getFoodData();
            player.connection.send(new ClientboundSetHealthPacket(0, food.getFoodLevel(), food.getSaturationLevel()));
            player.connection.send(new ClientboundPlayerCombatKillPacket(player.getId(), Component.empty()));
        }
        return false;
    }

    /** 登录时 load 返回的 RootVehicle 随后会单独交给 loadEntityRecursive，先还原载具的本地时间。 */
    @Inject(method = "load", at = @At("RETURN"))
    private void player_to_player$restoreVehicleTime(ServerPlayer player, CallbackInfoReturnable<CompoundTag> cir) {
        if (GroupRuntime.isManagedLevel(player.serverLevel())) {
            ChunkTimestamps.shiftVehicle(cir.getReturnValue(), -MetadataClient.centerTimeOffset());
        } else if (imsng.player_to_player.metadata.MetadataService.isAuthorityActive(player.server)
                && cir.getReturnValue() != null && cir.getReturnValue().contains(
                        imsng.player_to_player.group.PlayerProgress.KEY, net.minecraft.nbt.Tag.TAG_COMPOUND)) {
            player_to_player$lobbyPlayers.add(player);
        }
    }

    @Inject(
            method = "placeNewPlayer(Lnet/minecraft/network/Connection;"
                    + "Lnet/minecraft/server/level/ServerPlayer;"
                    + "Lnet/minecraft/server/network/CommonListenerCookie;)V",
            at = @At("HEAD")
    )
    private void player_to_player$beginLoginWindow(Connection connection,
                                                   ServerPlayer player,
                                                   CommonListenerCookie cookie,
                                                   CallbackInfo ci) {
        if (player == null || !GroupRuntime.isManagedLevel(player.serverLevel())) {
            return;
        }
        // HEAD 时 playerdata 尚未读取，位置仍是构造器初始值（共享出生点），仅作日志锚点；
        // JOIN 日志会打印读取后的权威位置。
        LoginLoadGuard.beginLogin(player.getUUID(),
                player.getGameProfile().getName(),
                player.serverLevel().dimension().location().toString(),
                player.chunkPosition().x, player.chunkPosition().z);
    }
}
