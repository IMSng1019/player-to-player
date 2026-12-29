package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 模拟运行中仍引用旧对象、工厂丢掉未知字段以及删除已有缓存三个边界。 */
class SavedDataViewTest implements SavedDataView {
    private final Map<String, SavedData> cache = new HashMap<>();
    private final Map<String, SavedData.Factory<?>> factories = new HashMap<>();

    @Override public Path player_to_player$directory() { return Path.of("data"); }
    @Override public Map<String, SavedData> player_to_player$values() { return cache; }
    @Override public Map<String, SavedData.Factory<?>> player_to_player$factories() { return factories; }

    private static final class State extends SavedData {
        int count;
        @Override public CompoundTag save(CompoundTag tag) { tag.putInt("count", count); return tag; }
    }

    private void loadCounter() {
        cache.put("counter", new State());
        factories.put("counter", new SavedData.Factory<>(State::new, tag -> {
            var state = new State();
            state.count = tag.getInt("count");
            return state;
        }, null));
    }

    @Test void loaderThatDropsAnUnknownFieldCannotBecomeTheNextDiskWriter() {
        loadCounter();
        var incoming = new CompoundTag();
        incoming.putInt("count", 12);
        incoming.putString("newerExtension", "keep");
        var before = cache.get("counter");
        assertFalse(reload(null, "counter", incoming));
        assertSame(before, cache.get("counter"));
    }

    @Test void successfulReadReplacesTheObjectAndADeliberateDeletionKeepsTheNegativeCache() {
        loadCounter();
        var before = cache.get("counter");
        var value = new CompoundTag();
        value.putInt("count", 24);
        assertTrue(reload(null, "counter", value));
        value.putInt("count", 0);
        assertNotSame(before, cache.get("counter"));
        assertEquals(24, ((State)cache.get("counter")).count);
        assertTrue(reload(null, "counter", null));
        assertTrue(cache.containsKey("counter"));
        assertNull(cache.get("counter"));
    }

    @Test void noFactoryCannotReplaceAnExistingObject() {
        var state = new State();
        cache.put("opaque", state);
        assertFalse(reload(null, "opaque", new CompoundTag()));
        assertSame(state, cache.get("opaque"));
    }
}
