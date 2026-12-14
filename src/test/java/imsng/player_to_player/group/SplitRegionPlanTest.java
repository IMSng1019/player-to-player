package imsng.player_to_player.group;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.SplitRegion;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SplitRegionPlanTest {
    private static final String DIM = "minecraft:overworld";

    @Test
    void departureIncludesActualDependencyRingBeyondRenderRectangle() {
        Set<ChunkKey> tracked = rectangle(-20, 20, -20, 20);
        tracked.addAll(rectangle(100, 140, 100, 140));
        List<SplitRegion> result = SplitRegionPlan.plan(tracked,
                List.of(region(-12, 12, -12, 12)),
                List.of(region(108, 132, 108, 132)), List.of()).orElseThrow();
        assertTrue(result.stream().anyMatch(r -> r.contains(new ChunkKey(DIM, 20, 20))),
                "旧实现只交接625格渲染方形，会把外围依赖留给旧组");
        assertFalse(result.stream().anyMatch(r -> r.contains(new ChunkKey(DIM, 120, 120))));
    }

    @Test
    void connectedDependencyChainIntoRemainingPlayerPreventsSplit() {
        Set<ChunkKey> tracked = rectangle(0, 50, 0, 0);
        assertTrue(SplitRegionPlan.plan(tracked,
                List.of(region(0, 2, 0, 0)),
                List.of(region(48, 50, 0, 0)), List.of()).isEmpty());
    }

    @Test
    void diagonalGenerationDependenciesRemainInSameIsland() {
        Set<ChunkKey> tracked = Set.of(new ChunkKey(DIM, 0, 0),
                new ChunkKey(DIM, 1, 1), new ChunkKey(DIM, 2, 2));
        List<SplitRegion> result = SplitRegionPlan.plan(tracked,
                List.of(region(0, 0, 0, 0)), List.of(), List.of()).orElseThrow();
        assertTrue(result.stream().anyMatch(r -> r.contains(new ChunkKey(DIM, 2, 2))));
    }

    @Test
    void specialTicketInfluencePreventsPartialHandoff() {
        assertTrue(SplitRegionPlan.plan(rectangle(0, 20, 0, 20),
                List.of(region(0, 4, 0, 4)), List.of(),
                List.of(region(19, 30, 19, 30))).isEmpty());
    }

    @Test
    void endIslandCanOnlyMoveWithAllItsPlayersAndWithoutMachineActivity() {
        // 26.12.14 23:35:15 现场，两个离组成员都在末地平台附近，留组主端已回主世界。
        String end = "minecraft:the_end";
        var departing = List.of(new SplitRegion(end, -18, 30, -24, 24),
                new SplitRegion(end, -18, 30, -25, 23));
        var retained = List.of(region(-21, 27, -24, 24));
        assertTrue(SplitMonitor.movesEntireEnd(departing, retained));
        assertFalse(SplitMonitor.movesEntireEnd(departing, List.of(new SplitRegion(end, 80, 108, 80, 108))),
                "即使留组玩家远离主岛，也不能把这次分离视为末地整体迁移");
        assertFalse(SplitMonitor.movesEntireEnd(List.of(new SplitRegion(end, 80, 108, 80, 108)), retained));
        assertFalse(SplitMonitor.movesEntireEnd(retained, departing), "主世界原点与龙战中心不是同一区块");

        var island = new SplitRegion(end, -23, 23, -23, 23);
        var center = Set.of(new ChunkKey(end, 0, 0));
        var demand = List.of(departing.get(0), departing.get(1), island);
        assertTrue(SplitRegionPlan.plan(center, departing, retained, List.of(island)).isEmpty());
        assertEquals(List.of(new SplitRegion(end, -23, 30, -25, 24)),
                SplitRegionPlan.plan(center, demand, retained, List.of()).orElseThrow());
        // 现场之后又出现主世界 (0,0) 至末地 (6,0) 的机器活动，仍须保护两个端点。
        assertTrue(SplitRegionPlan.plan(center, demand, retained,
                List.of(region(0, 0, 0, 0), new SplitRegion(end, 6, 6, 0, 0))).isEmpty());
    }

    @Test
    void differentDimensionsAreIndependentAndMissingClaimsCannotBeTransferred() {
        SplitRegion nether = new SplitRegion("minecraft:the_nether", 0, 5, 0, 5);
        assertTrue(SplitRegionPlan.plan(rectangle(0, 5, 0, 5),
                List.of(region(0, 5, 0, 5)), List.of(nether), List.of()).isPresent());
        assertTrue(SplitRegionPlan.plan(Set.of(),
                List.of(region(0, 5, 0, 5)), List.of(), List.of()).isEmpty());
    }

    @Test
    void onlyGenerationJobsNearTheReservedAreaMayBlockTheDrain() {
        var regions = List.of(region(18, 46, 20, 48));
        assertTrue(GenerationFringe.near(regions, DIM, 5, 7, 13));
        assertFalse(GenerationFringe.near(regions, DIM, 4, 7, 13));
        assertFalse(GenerationFringe.near(regions, "minecraft:the_end", 24, 36, 13));
        assertFalse(GenerationFringe.near(regions, DIM, Integer.MAX_VALUE, Integer.MIN_VALUE, 13));
    }

    @Test
    void settledBridgeReservesTheActualReloadAndKeepsBiomeAndSpecialTicketsOut() {
        var departure = List.of(region(18, 46, 20, 48));
        var retained = List.of(region(-15, 15, -16, 14));
        assertEquals(departure, SplitRegionPlan.planSettled(departure, retained, List.of()).orElseThrow());
        assertTrue(SplitRegionPlan.planSettled(departure, retained, List.of(region(0, 0, 0, 0))).isEmpty());
        assertTrue(SplitRegionPlan.planSettled(List.of(region(16, 44, -1, 27)), retained, List.of()).isEmpty(),
                "四邻触碰留组 BIOMES 时必须回退");
        assertTrue(SplitRegionPlan.planSettled(List.of(), retained, List.of()).isEmpty());
        assertTrue(SplitRegionPlan.planSettled(departure, List.of(), List.of()).isEmpty());
    }

    @Test
    void generationBridgeCanBeReservedWholeWithoutPretendingItIsAlreadyTwoIslands() {
        Set<ChunkKey> tracked = rectangle(-23, 55, -24, 57);
        List<SplitRegion> demand = List.of(region(-24, 24, -25, 23), region(8, 56, 10, 58));
        assertTrue(SplitRegionPlan.plan(tracked, List.of(demand.get(1)),
                List.of(demand.get(0)), List.of()).isEmpty());
        List<SplitRegion> rebuilt = SplitRegionPlan.planReload(tracked, demand, List.of()).orElseThrow();
        assertEquals(List.of(region(-24, 56, -25, 58)), rebuilt,
                "必须把留组区域和生成桥一起预约，等全部旧玩家/holder退出后才提交");
        assertTrue(tracked.stream().allMatch(key -> rebuilt.stream().anyMatch(r -> r.contains(key))));
    }

    @Test
    void fullReloadCannotDropIndependentTicketsOrAnUnboundedReservation() {
        Set<ChunkKey> tracked = Set.of(new ChunkKey(DIM, 0, 0), new ChunkKey(DIM, 20, 20));
        List<SplitRegion> demand = List.of(region(0, 0, 0, 0), region(20, 20, 20, 20));
        assertTrue(SplitRegionPlan.planReload(tracked, demand,
                List.of(new SplitRegion("minecraft:the_end", 0, 0, 0, 0))).isEmpty(),
                "玩家断开不能撤销独立的传送门/强加载票据，即使位于其他维度也不能假定全组会排空");
        assertTrue(SplitRegionPlan.planReload(tracked,
                List.of(region(0, 0, 0, 0), region(2000, 2000, 0, 0)), List.of()).isEmpty());
        assertTrue(SplitRegionPlan.planReload(Set.of(), demand, List.of()).isEmpty());
    }

    @Test
    void fullReloadReservesEachDimensionSeparately() {
        Set<ChunkKey> tracked = Set.of(new ChunkKey(DIM, 0, 0), new ChunkKey("minecraft:the_nether", 8, 8));
        List<SplitRegion> result = SplitRegionPlan.planReload(tracked,
                List.of(region(-1, 1, -1, 1)), List.of()).orElseThrow();
        assertEquals(2, result.size());
        assertTrue(tracked.stream().allMatch(key -> result.stream().anyMatch(r -> r.contains(key))));
    }

    @Test
    void reloadDoesNotResolveAnOverlapOfTheNecessaryLiveLoadingEdges() {
        SplitRegion source = region(-14, 14, -15, 13);
        assertFalse(SplitRegionPlan.reloadDemandSeparated(List.of(region(10, 38, -14, 14)),
                List.of(source)), "必需边缘仍相连时不应反复断开玩家再合并");
        assertTrue(SplitRegionPlan.reloadDemandSeparated(List.of(region(18, 46, 20, 48)),
                List.of(source)), "现场坐标的必需边缘可分开，只有历史12格世代依赖仍把两方连接");
    }

    private static SplitRegion region(int minX, int maxX, int minZ, int maxZ) {
        return new SplitRegion(DIM, minX, maxX, minZ, maxZ);
    }

    private static Set<ChunkKey> rectangle(int minX, int maxX, int minZ, int maxZ) {
        Set<ChunkKey> result = new HashSet<>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) result.add(new ChunkKey(DIM, x, z));
        }
        return result;
    }
}
