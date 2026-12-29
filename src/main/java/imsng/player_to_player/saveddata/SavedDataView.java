package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.storage.DimensionDataStorage;

import java.nio.file.Path;
import java.util.Map;

/**
 * 每个 DimensionDataStorage 自己持有工厂，不以存档名或维度名做静态缓存。
 * 同名模组在不同世界的反序列化函数可能闭包引用不同 ServerLevel，不能跨实例调用。
 * 以下方法只允许在对应的服务器线程调用。
 */
public interface SavedDataView {
    Path player_to_player$directory();
    Map<String, SavedData> player_to_player$values();
    Map<String, SavedData.Factory<?>> player_to_player$factories();

    static SavedDataView of(DimensionDataStorage storage) {
        return (SavedDataView) (Object) storage;
    }

    /** 未加载的文档清除负缓存，保持原版懒加载。已加载的文档交给读取该实例的工厂重建。 */
    default boolean reload(MinecraftServer server, String id, CompoundTag data) {
        var values = player_to_player$values();
        var old = values.get(id);
        if (old == null) {
            values.remove(id);
            return true;
        }
        var factory = player_to_player$factories().get(id);
        // 某些模组仅 set 而没有调用 get，或维护外部单例。此处不能反射猜测其字段含义。
        if (factory == null) return false;
        // 只处理 Fabric 自己占用的根键。它的读取工厂会直接修改 Level，不能用作验证用的临时实例。
        if (id.equals("fabric_attachments")) return FabricWorldAttachments.reload(server, this, old, factory, data);
        if (data == null) {
            // 缓存 null 才是原版的“已查询且不存在”。直接 remove 会让未落盘的删除从本机旧档复活。
            values.put(id, null);
            return true;
        }
        SavedData value = factory.deserializer().apply(data.copy());
        if (value == null || !old.getClass().isInstance(value)) return false;
        // 模组版本或注册表不同会导致工厂悄悄丢字段。此时保留原对象并让中心屏障继续挡住旧写者。
        if (!data.equals(value.save(new CompoundTag()))) return false;
        values.put(id, value);
        return true;
    }
}
