package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.SimulationLinks.Endpoint;
import net.minecraft.nbt.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 测试键的结构、类型隔离和未绑定状态，不依赖模组或真实世界注册表。 */
class NetworkKeysTest {
    private static final String FAMILY = "lab:bus";
    private static final ChunkKey KEY = new ChunkKey("lab:world", -8, 6);

    @Test void sendersAndReceiversCanUseDifferentCompoundPathsAndIntegerWidths() {
        var sender = new NetworkKeys.Selector(FAMILY, List.of("Link.Owner", "Frequency"));
        var receiver = new NetworkKeys.Selector(FAMILY, List.of("OwnerId", "Channel.Id"));
        var a = new CompoundTag();
        var b = new CompoundTag();
        UUID owner = UUID.randomUUID();
        var link = new CompoundTag();
        link.putUUID("Owner", owner);
        a.put("Link", link);
        a.putInt("Frequency", -20);
        b.putUUID("OwnerId", owner);
        var channel = new CompoundTag();
        channel.putLong("Id", -20);
        b.put("Channel", channel);
        String digest = sender.extract(a);
        assertEquals(digest, receiver.extract(b));
        assertEquals(NetworkKeys.digest(FAMILY, link.get("Owner"), LongTag.valueOf(-20)), digest);
        assertTrue(new Endpoint(KEY, digest).network().matches("[0-9a-f]{64}"));
        a.putString("unrelated", "other");
        assertEquals(digest, sender.extract(a));
        b.putUUID("OwnerId", UUID.randomUUID());
        assertNotEquals(digest, receiver.extract(b));
        channel.putString("Id", "-20");
        b.putUUID("OwnerId", owner);
        assertNotEquals(digest, receiver.extract(b));
    }

    @Test void boundariesAndMissingValuesCannotAccidentallyCreateASharedDefaultNetwork() {
        String one = NetworkKeys.digest(FAMILY, StringTag.valueOf("a/b"), StringTag.valueOf("c"));
        assertNotEquals(one, NetworkKeys.digest(FAMILY, StringTag.valueOf("a"), StringTag.valueOf("b/c")));
        assertNotEquals(one, NetworkKeys.digest("lab:other", StringTag.valueOf("a/b"), StringTag.valueOf("c")));
        var path = new NetworkKeys.Selector(FAMILY, List.of("Link.Id"));
        var tag = new CompoundTag();
        assertNull(path.extract(tag));
        var link = new CompoundTag();
        tag.put("Link", link);
        assertNull(path.extract(tag));
        link.putString("Id", "  ");
        assertNull(path.extract(tag));
        link.putUUID("Id", new UUID(0, 0));
        assertNull(path.extract(tag));
        link.putInt("Id", 0);
        assertNotNull(path.extract(tag), "0 频段可以是合法网络");
        link.putIntArray("Id", new int[]{42});
        assertThrows(IllegalArgumentException.class, () -> path.extract(tag));
        link.put("Id", new ListTag());
        assertThrows(IllegalArgumentException.class, () -> path.extract(tag));
        link.putDouble("Id", 0.5);
        assertThrows(IllegalArgumentException.class, () -> path.extract(tag));
        link.putString("Id", "a".repeat(257));
        assertThrows(IllegalArgumentException.class, () -> path.extract(tag));
        tag.putString("Link", "other");
        assertThrows(IllegalArgumentException.class, () -> path.extract(tag));
    }
}
