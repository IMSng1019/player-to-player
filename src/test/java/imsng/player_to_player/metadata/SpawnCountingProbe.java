package imsng.player_to_player.metadata;

/**
 * 测试模组在隔离的原版 LevelChunk 上生成真实 SpawnState。实体只参与原版计数，
 * 不加入世界或引入第二个写者。物理服与被测计算服之间的报文不做任何改写。
 */
final class SpawnCountingProbe {
    static final String SOURCE = """
            private final java.util.Map<String, net.minecraft.world.level.NaturalSpawner.SpawnState> spawnSamples
                    = new java.util.HashMap<>();

            private void prepareSpawnSample(net.minecraft.server.level.ServerLevel level) {
                if (!imsng.player_to_player.group.GroupRuntime.isManagedLevel(level)) return;
                var root = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
                if (!java.nio.file.Files.exists(root.resolve("sample-spawns"))) return;
                if (level.dimension() != net.minecraft.world.level.Level.OVERWORLD
                        && level.dimension() != net.minecraft.world.level.Level.NETHER) return;
                boolean heavy = level.dimension() == net.minecraft.world.level.Level.OVERWORLD
                        && java.nio.file.Files.exists(root.resolve("many-zombies"));
                var key = level.dimension().location().toString() + "/" + heavy;
                var state = spawnSamples.computeIfAbsent(key, ignored -> {
                    var chunk = new net.minecraft.world.level.chunk.LevelChunk(level,
                            new net.minecraft.world.level.ChunkPos(0, 0));
                    java.util.List<net.minecraft.world.entity.Entity> entities = new java.util.ArrayList<>();
                    int expected = heavy ? 155 : 0;
                    for (int i = 0; i <= expected; i++) {
                        var mob = new net.minecraft.world.entity.monster.Zombie(level);
                        mob.setPos(1.5 + i % 12, 64, 1.5 + i / 12);
                        if (i == expected) mob.setPersistenceRequired();
                        entities.add(mob);
                    }
                    var result = net.minecraft.world.level.NaturalSpawner.createState(289, entities, (pos, use) -> {
                        if (pos != 0L) throw new IllegalStateException("实体计数访问了样本外的列");
                        use.accept(chunk);
                    }, new net.minecraft.world.level.LocalMobCapCalculator(level.getChunkSource().chunkMap));
                    int actual = result.getMobCategoryCounts().getInt(net.minecraft.world.entity.MobCategory.MONSTER);
                    if (actual != expected) throw new IllegalStateException("原版计数未正确排除需持久保留的实体");
                    return result;
                });
                // 仅在具名开发环境中固定本轮的可生成区块数与计数，随后走真实状态采样、发送与许可安装。
                try {
                    var field = net.minecraft.server.level.ServerChunkCache.class.getDeclaredField("lastSpawnState");
                    field.setAccessible(true);
                    field.set(level.getChunkSource(), state);
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException(failure);
                }
            }
            """;
}
