package imsng.player_to_player.saveddata;

import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.impl.attachment.AttachmentPersistentState;
import net.fabricmc.fabric.impl.attachment.AttachmentRegistryImpl;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Fabric 1.20.4 的世界附件读取工厂会直接替换 Level 上的整张表。即使事后比对存档失败，
 * 不落盘的附件也已经消失。在线应用只能操作有持久化编解码器、且内容确实变化的条目。
 * 该版公开 API 没有按 ID 取类型的入口。将对实现类的依赖限制在本类，不反射访问世界字段。
 */
final class FabricWorldAttachments {
    private static final String KEY = AttachmentTarget.NBT_ATTACHMENT_KEY;

    private FabricWorldAttachments() { }

    static boolean reload(MinecraftServer server, SavedDataView view, SavedData old,
                          SavedData.Factory<?> factory, CompoundTag data) {
        if (!(old instanceof AttachmentPersistentState) || server == null || !server.isSameThread()) return false;
        for (var level : server.getAllLevels()) {
            if (SavedDataView.of(level.getDataStorage()) != view) continue;
            var target = (AttachmentTarget) level;
            var before = old.save(new CompoundTag());
            if (!apply(target, before, data)) return false;
            // 这个工厂的空构造只记录当前世界是否含有持久附件，不会改写 Level。
            // 重新绑定后再删掉最后一个附件，Fabric 才知道要把旧值从本地文件中清掉。
            // 远端清空内容时保留之前的写者，保证跟随组也能把空值写回原版存档。
            if (data == null || !data.getCompound(KEY).isEmpty()) {
                view.player_to_player$values().put(AttachmentPersistentState.ID, factory.constructor().get());
            }
            return true;
        }
        return false;
    }

    /** 先完整解码并验证整份提议。未知、瞬态、会漏字段的类型不能先应用一部分再放弃。 */
    static boolean apply(AttachmentTarget target, CompoundTag before, CompoundTag data) {
        if (!valid(before) || data != null && !valid(data)) return false;
        var current = before.getCompound(KEY);
        var incoming = data == null ? new CompoundTag() : data.getCompound(KEY);
        var keys = new TreeSet<>(current.getAllKeys());
        keys.addAll(incoming.getAllKeys());
        var changes = new ArrayList<Change<?>>();
        for (var key : keys) {
            if (Objects.equals(current.get(key), incoming.get(key))) continue;
            var id = ResourceLocation.tryParse(key);
            if (id == null || !id.toString().equals(key)) return false;
            var type = AttachmentRegistryImpl.get(id);
            if (type == null || !type.isPersistent()) return false;
            var change = decode(target, type, incoming.get(key));
            if (change == null) return false;
            changes.add(change);
        }
        int applied = 0;
        try {
            for (var change : changes) {
                applied++;
                change.write(target, false);
            }
            return true;
        } catch (RuntimeException failure) {
            // 其它模组也可能拦截 setAttached。按反序恢复原先的对象引用，连抛错的那项一起恢复。
            while (applied > 0) {
                try { changes.get(--applied).write(target, true); }
                catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
            }
            throw failure;
        }
    }

    private static boolean valid(CompoundTag tag) {
        return tag.isEmpty() || tag.size() == 1 && tag.contains(KEY, Tag.TAG_COMPOUND);
    }

    private record Change<T>(AttachmentType<T> type, T original, T next) {
        void write(AttachmentTarget target, boolean undo) {
            target.setAttached(type, undo ? original : next);
        }
    }

    private static <T> Change<T> decode(AttachmentTarget target, AttachmentType<T> type, Tag raw) {
        T next = null;
        if (raw != null) {
            var codec = Objects.requireNonNull(type.persistenceCodec());
            next = codec.parse(NbtOps.INSTANCE, raw.copy()).result().orElse(null);
            if (next == null || !raw.equals(codec.encodeStart(NbtOps.INSTANCE, next).result().orElse(null)))
                return null;
        }
        return new Change<>(type, target.getAttached(type), next);
    }
}
