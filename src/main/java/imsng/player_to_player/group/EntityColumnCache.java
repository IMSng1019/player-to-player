package imsng.player_to_player.group;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.storage.IOWorker;

/** 每个维度的实体存储持有一份尚未加载或已经休眠的权威列，生命周期与地形归属一致。 */
public interface EntityColumnCache {
    /** 只绑定实际启动托管服务的中心维度，生命周期与该维度的 EntityStorage 一致。 */
    void player_to_player$bindCenter();
    IOWorker player_to_player$entityWorker();
    void player_to_player$install(long key, CompoundTag column, long tick);
    boolean player_to_player$accepts(long key, java.util.UUID id);
    CompoundTag player_to_player$column(long key);
    void player_to_player$forget(long key);
}
