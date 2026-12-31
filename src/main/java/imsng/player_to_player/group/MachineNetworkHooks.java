package imsng.player_to_player.group;

import imsng.player_to_player.env.pack.SimulationNetworks;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** 仅有生效规则的计算进程才安装。事件在实体进入或离开世界时发生，休眠容器不依赖 ticker。 */
final class MachineNetworkHooks {
    private final Map<BlockEntityType<?>, List<NetworkKeys.Selector>> selectors = new IdentityHashMap<>();
    private MachineNetworkSampler<BlockEntity> sampler;

    MachineNetworkHooks(SimulationNetworks rules) {
        // 在全部模组入口完成注册后解析类型。配置拼错或缺少对应模组时，不允许悄悄少算一端。
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            selectors.clear();
            rules.definitions().forEach((family, devices) -> devices.forEach((name, paths) -> {
                var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getOptional(new ResourceLocation(name))
                        .orElseThrow(() -> new IllegalStateException("设备网络找不到方块实体类型 " + name));
                selectors.computeIfAbsent(type, ignored -> new ArrayList<>()).add(new NetworkKeys.Selector(family, paths));
            }));
            sampler = new MachineNetworkSampler<>(entity -> {
                if (entity.isRemoved() || !(entity.getLevel() instanceof ServerLevel level)
                        || !GroupRuntime.isManagedLevel(level)) return null;
                return entity.saveWithoutMetadata();
            });
            LoggerFactory.getLogger("player_to_player/device-networks").info(
                    "[P2P-DIAG] event=network_rules families={} types={}", rules.definitions().size(), selectors.size());
        });
        ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.register((entity, level) -> track(entity, level, true));
        ServerBlockEntityEvents.BLOCK_ENTITY_UNLOAD.register((entity, level) -> track(entity, level, false));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            sampler = null;
            selectors.clear();
        });
    }

    private void track(BlockEntity entity, ServerLevel level, boolean loaded) {
        var server = level.getServer();
        if (!server.isSameThread()) {
            // 兼容把装载回调放在工作线程的区块模组。只排队传引用，不在工作线程访问实体状态。
            server.execute(() -> track(entity, level, loaded));
            return;
        }
        if (sampler == null) return;
        var rules = selectors.get(entity.getType());
        if (rules == null) return;
        if (!loaded) {
            sampler.unloaded(entity);
        } else if (!entity.isRemoved() && entity.getLevel() == level) {
            var pos = entity.getBlockPos();
            sampler.loaded(entity, new ChunkKey(level.dimension().location().toString(),
                    pos.getX() >> 4, pos.getZ() >> 4), rules);
        }
    }

    /** 保存 NBT 前只复查本地写权及释放状态，不通过访问区块制造新的票。 */
    private static boolean active(ChunkClaimClient claims, ChunkKey key) {
        var releasing = GroupRuntime.preUnloads();
        return claims == GroupRuntime.claims() && claims.isClaimed(key) && releasing != null
                && !releasing.isReleasing(key) && !GroupRuntime.writerRetired() && !GroupRuntime.isExitDraining();
    }

    void tick(ChunkClaimClient claims) {
        if (sampler != null) sampler.tick(claims.machines, key -> active(claims, key));
    }

    void recheck(ChunkClaimClient claims, MergeContact contact) {
        if (sampler != null) sampler.recheck(claims.machines, key -> active(claims, key), contact);
    }
}
