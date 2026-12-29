package imsng.player_to_player.saveddata;

import com.mojang.serialization.Codec;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.IdentityHashMap;

import static org.junit.jupiter.api.Assertions.*;

/** 实际注册表和数据编解码器，只有依赖 Mixin 的 Level 换成观测写入次数和引用的容器。 */
class FabricWorldAttachmentsTest implements AttachmentTarget {
    private static final AttachmentType<Integer> COUNT = AttachmentRegistry.createPersistent(
            new ResourceLocation("p2p_probe", "count"), Codec.INT);
    private static final AttachmentType<CompoundTag> EXTRA = AttachmentRegistry.createPersistent(
            new ResourceLocation("p2p_probe", "extra"), CompoundTag.CODEC);
    private static final AttachmentType<String> SESSION = AttachmentRegistry.create(
            new ResourceLocation("p2p_probe", "session"));
    private final IdentityHashMap<AttachmentType<?>, Object> values = new IdentityHashMap<>();
    private final CompoundTag extra = new CompoundTag();
    private int writes;
    private boolean failOnExtra;

    FabricWorldAttachmentsTest() {
        values.put(COUNT, 10);
        values.put(EXTRA, extra);
        values.put(SESSION, "live");
    }

    @Override @SuppressWarnings("unchecked")
    public <T> T getAttached(AttachmentType<T> type) { return (T) values.get(type); }

    @Override @SuppressWarnings("unchecked")
    public <T> T setAttached(AttachmentType<T> type, T value) {
        writes++;
        T previous = (T) (value == null ? values.remove(type) : values.put(type, value));
        if (failOnExtra && type == EXTRA) {
            failOnExtra = false;
            throw new IllegalStateException("模组写后回调失败");
        }
        return previous;
    }

    private CompoundTag data(int count) {
        var data = new CompoundTag();
        var entries = new CompoundTag();
        entries.putInt(COUNT.identifier().toString(), count);
        entries.put(EXTRA.identifier().toString(), extra.copy());
        data.put(NBT_ATTACHMENT_KEY, entries);
        return data;
    }

    @Test void changingOnePersistentKeyKeepsTransientAndUnchangedReferences() {
        assertTrue(FabricWorldAttachments.apply(this, data(10), data(21)));
        assertEquals(21, getAttached(COUNT));
        assertEquals(1, writes);
        assertSame(extra, getAttached(EXTRA));
        assertEquals("live", getAttached(SESSION));
        assertTrue(FabricWorldAttachments.apply(this, data(21), data(21)));
        assertEquals(1, writes);
    }

    @Test void deletionDoesNotDiscardTransientValues() {
        assertTrue(FabricWorldAttachments.apply(this, data(10), null));
        assertNull(getAttached(COUNT));
        assertNull(getAttached(EXTRA));
        assertEquals("live", getAttached(SESSION));
        assertEquals(2, writes);
    }

    @Test void malformedOrUnknownAttachmentCannotPartiallyReplaceTheTable() {
        for (String invalid : new String[] {"unknown:entry", "not valid", "p2p_probe:session", "p2p_probe:extra"}) {
            var next = data(21);
            next.getCompound(NBT_ATTACHMENT_KEY).putInt(invalid, 12);
            assertFalse(FabricWorldAttachments.apply(this, data(10), next));
        }
        // INT 能从 LONG 读值，但再写会改变 NBT 类型，不能静默降级。
        var wrongType = data(21);
        wrongType.getCompound(NBT_ATTACHMENT_KEY).putLong(COUNT.identifier().toString(), 21L);
        assertFalse(FabricWorldAttachments.apply(this, data(10), wrongType));
        var unknownRoot = data(21);
        unknownRoot.putBoolean("side", true);
        assertFalse(FabricWorldAttachments.apply(this, data(10), unknownRoot));
        assertEquals(0, writes);
        assertEquals(10, getAttached(COUNT));
        assertSame(extra, getAttached(EXTRA));
    }

    @Test void failingSetterRestoresBothTheFailingAndEarlierKeys() {
        var next = data(21);
        next.getCompound(NBT_ATTACHMENT_KEY).getCompound(EXTRA.identifier().toString()).putInt("v", 1);
        failOnExtra = true;
        assertThrows(IllegalStateException.class, () -> FabricWorldAttachments.apply(this, data(10), next));
        assertEquals(10, getAttached(COUNT));
        assertSame(extra, getAttached(EXTRA));
        assertEquals(4, writes);
    }
}
