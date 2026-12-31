package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.MergeContact;
import imsng.player_to_player.registry.SimulationLinks;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MachineNetworkSamplerTest {
    private final ChunkKey source = new ChunkKey("lab:world", 77, 8);
    private final ChunkKey target = new ChunkKey("lab:other", 0, -98);
    private final List<NetworkKeys.Selector> rules = List.of(new NetworkKeys.Selector("lab:test", List.of("Name")));
    private final MachineLinks links = new MachineLinks(UUID.randomUUID(), source::equals,
            ignored -> new CompletableFuture<>(), (id, contact) -> fail());
    private final AtomicInteger saves = new AtomicInteger();
    private final MachineNetworkSampler<CompoundTag> sampler = new MachineNetworkSampler<>(tag -> {
        saves.incrementAndGet();
        if (tag.contains("Failed")) throw new IllegalStateException("模拟模组无法生成快照");
        return tag;
    });

    private CompoundTag device(String name) {
        var tag = new CompoundTag();
        tag.putString("Name", name);
        return tag;
    }

    @Test void sameColumnIdenticalDevicesRemainIndependentAndRetuneIsRecheckedOnDemand() {
        var a = device("abc");
        var b = device("abc");
        sampler.loaded(a, source, rules);
        sampler.loaded(b, source, rules);
        sampler.loaded(b, source, rules);
        sampler.loaded(device("remote"), target, rules);
        sampler.tick(links, source::equals);
        assertEquals(2, saves.get(), "不读异组设备，不按 NBT 的内容相等性共用生命周期");
        assertEquals(1, links.local().networks().size());
        assertFalse(links.local().saturated());
        String network = links.local().networks().get(0).network();
        var contact = new MergeContact(target, target, source, network);
        sampler.unloaded(a);
        sampler.tick(links, source::equals);
        assertTrue(links.confirm(contact));
        b.putString("Name", "other");
        sampler.recheck(links, source::equals, contact);
        assertFalse(links.confirm(contact), "不能等下个周期才发现刚被改写的设备");
        assertEquals(1, links.local().networks().size());
        sampler.unloaded(b);
        sampler.tick(links, source::equals);
        assertEquals(SimulationLinks.EMPTY, links.local());
    }

    @Test void continualArrivalsCannotStarveAnExistingChannelsRefresh() {
        var original = device("first");
        sampler.loaded(original, source, rules);
        sampler.tick(links, source::equals);
        var first = links.local().networks().get(0);
        original.putString("Name", "second");
        for (int i = 0; i < 21; i++) {
            var arrivals = new java.util.ArrayList<CompoundTag>();
            for (int n = 0; n < MachineNetworkSampler.BUDGET; n++) {
                var fresh = device("other");
                arrivals.add(fresh);
                sampler.loaded(fresh, source, rules);
            }
            sampler.tick(links, source::equals);
            arrivals.forEach(sampler::unloaded);
        }
        assertFalse(links.local().networks().contains(first), "连续加载设备不能让旧频道永久在线");
    }

    @Test void scansAreBoundedAndDoNotTreatFailuresAsDisconnectionEvidence() {
        for (int n = 0; n < MachineNetworkSampler.BUDGET + 1; n++) sampler.loaded(device("a"), source, rules);
        sampler.tick(links, source::equals);
        assertEquals(MachineNetworkSampler.BUDGET, saves.get());
        assertTrue(links.local().saturated());
        sampler.tick(links, source::equals);
        assertEquals(MachineNetworkSampler.BUDGET + 1, saves.get());
        assertFalse(links.local().saturated());
        var invalid = device("b");
        invalid.putBoolean("Failed", true);
        sampler.loaded(invalid, source, rules);
        sampler.tick(links, source::equals);
        assertTrue(links.local().saturated());
        invalid.remove("Failed");
        for (int i = 0; i < 21; i++) sampler.tick(links, source::equals);
        assertEquals(2, links.local().networks().size());
        assertFalse(links.local().saturated());
        assertTrue(saves.get() <= 2 * (MachineNetworkSampler.BUDGET + 2));
        invalid.remove("Name");
        for (int i = 0; i < 21; i++) sampler.tick(links, source::equals);
        assertEquals(1, links.local().networks().size());
    }
}
