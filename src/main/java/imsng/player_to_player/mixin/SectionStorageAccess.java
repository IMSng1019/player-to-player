package imsng.player_to_player.mixin;

import com.mojang.serialization.DynamicOps;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;

/** 只对 PoiManager 使用。重用原版列反序列化，包括版本升级、脏回调和村庄距离更新。 */
@Mixin(SectionStorage.class)
public interface SectionStorageAccess {
    @Accessor("worker")
    IOWorker player_to_player$worker();

    @Accessor("storage")
    Long2ObjectMap<Optional<PoiSection>> player_to_player$storage();

    @Accessor("dirty")
    LongLinkedOpenHashSet player_to_player$dirty();

    @Invoker("readColumn")
    void player_to_player$readColumn(ChunkPos pos, DynamicOps<Tag> ops, Object column);

    @Invoker("onSectionLoad")
    void player_to_player$refreshDistance(long section);
}
