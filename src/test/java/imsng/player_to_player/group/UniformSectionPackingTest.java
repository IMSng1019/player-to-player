package imsng.player_to_player.group;

import net.minecraft.core.IdMapper;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class UniformSectionPackingTest {
    @Test
    void singleValueMatchesVanillaPackedDataAndMixedSectionsTakeTheNormalPath() {
        var ids = new IdMapper<String>();
        String first = "first";
        String second = "second";
        ids.add(first);
        ids.add(second);
        for (var strategy : List.of(PalettedContainer.Strategy.SECTION_STATES, PalettedContainer.Strategy.SECTION_BIOMES)) {
            var section = new PalettedContainer<>(ids, first, strategy);
            var vanilla = section.pack(ids, strategy);
            assertNull(UniformSectionPacking.tryPack(section, strategy));
            var optimized = UniformSectionPacking.capture(() -> UniformSectionPacking.tryPack(section, strategy));
            assertNotNull(optimized);
            assertTrue(vanilla.storage().isEmpty());
            assertEquals(vanilla, optimized);
            assertSame(first, optimized.paletteEntries().get(0));
            assertNull(UniformSectionPacking.tryPack(section, strategy), "作用域外不接管普通编码");
            section.set(1, 1, 1, second);
            assertNull(UniformSectionPacking.capture(() -> UniformSectionPacking.tryPack(section, strategy)));
            assertTrue(section.pack(ids, strategy).storage().isPresent());
            assertEquals(first, section.get(0, 0, 0));
            assertEquals(second, section.get(1, 1, 1));
            assertEquals(List.of(first), optimized.paletteEntries(), "后续变化不能改写已经返回的数据");
            section.set(1, 1, 1, first);
            assertEquals(List.of(first), section.pack(ids, strategy).paletteEntries());
        }
    }

    @Test
    void scopeIsNestedThreadBoundAndDoesNotInterceptDifferentShapesOrCustomContainers() {
        IdMapper<String> ids = new IdMapper<>();
        ids.add("x");
        var blocks = PalettedContainer.Strategy.SECTION_STATES;
        var biomes = PalettedContainer.Strategy.SECTION_BIOMES;
        var vanilla = new PalettedContainer<>(ids, "x", blocks);
        PalettedContainerRO<String> custom = new PalettedContainer<>(ids, "x", blocks) {};
        UniformSectionPacking.capture(() -> {
            assertNull(UniformSectionPacking.tryPack(vanilla, biomes));
            assertNull(UniformSectionPacking.tryPack(custom, blocks));
            assertThrows(IllegalStateException.class, () -> UniformSectionPacking.capture(() -> {
                throw new IllegalStateException("嵌套采集失败");
            }));
            assertNotNull(UniformSectionPacking.tryPack(vanilla, blocks));
            assertNull(CompletableFuture.supplyAsync(() -> UniformSectionPacking.tryPack(vanilla, blocks)).join());
            return null;
        });
        assertThrows(IllegalStateException.class, () -> UniformSectionPacking.capture(() -> {
            throw new IllegalStateException("主线程采集失败");
        }));
        assertNull(UniformSectionPacking.tryPack(vanilla, blocks));
    }

    @Test
    void paletteExpansionNeverReusesTheFirstValueForAGlobalOrDenseSection() {
        var ids = new IdMapper<String>();
        for (int i = 0; i < 512; ++i) ids.add("state-" + i);
        var states = PalettedContainer.Strategy.SECTION_STATES;
        var container = new PalettedContainer<>(ids, ids.byId(0), states);
        for (int i = 1; i < 512; ++i) {
            container.set(i & 15, i >> 8, (i >> 4) & 15, ids.byId(i));
            if ((i & (i - 1)) == 0) {
                assertNull(UniformSectionPacking.capture(() -> UniformSectionPacking.tryPack(container, states)));
            }
        }
        assertEquals(512, container.pack(ids, states).paletteEntries().size());
    }
}
