package imsng.player_to_player.api;

import imsng.player_to_player.group.ChunkDataRegistry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.Optional;

/**
 * 用于模组自有的、仅由当前区块持有者修改的附加数据。请在 Fabric 的公共初始化入口
 * 注册。所有回调均在对应世界主线程中执行，不能等待网络、同步加载区块或跨区块写入。
 * 同一坐标在不同世界、不同维度必须隔离。全局经济或任务数据不能使用区块级接口。
 */
public interface ChunkDataAdapter {
    /** id 应使用模组自己的命名空间。version 从 1 开始，升级后必须能读取仍在使用的旧版本。 */
    static void register(ResourceLocation id, int version, ChunkDataAdapter adapter) {
        ChunkDataRegistry.register(id, version, adapter);
    }

    /**
     * 正常保存、预同步和最终卸载都可能调用，多次读取不能消费数据。空值表示权威删除。
     * 仅附加数据变化时，也请把已加载的对应原版区块标为需要保存。
     */
    Optional<CompoundTag> save(ServerLevel level, ChunkPos pos);

    /**
     * 地形交给原版反序列化之前调用，此时不保证已有 LevelChunk。参数为隔离副本，
     * 首次生成或没有本模组数据时 savedVersion 为 0、payload 为空。不能解码时请抛出异常。
     */
    void load(ServerLevel level, ChunkPos pos, int savedVersion, Optional<CompoundTag> payload);

    /** 实际卸载、加载回滚、世界停止时释放本机引用；不要在此发送写入或重新生成区块。 */
    default void unload(ServerLevel level, ChunkPos pos) { }
}
