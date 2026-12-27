package imsng.player_to_player.runtime;

/** 在受管计算进程内经过原版地形编解码器，不给探针区块添加票据或注册活动实体。 */
final class ImposterProbe {
    private ImposterProbe() { }

    static final String SOURCE = """
            private static void verifyImposter(net.minecraft.server.level.ServerLevel level) {
                var pos = new net.minecraft.world.level.ChunkPos(-713, 683);
                var at = new net.minecraft.core.BlockPos(pos.getMinBlockX() + 2, 70, pos.getMinBlockZ() + 4);
                var seed = new net.minecraft.world.level.chunk.LevelChunk(level, pos);
                var state = net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState();
                seed.getSection(level.getSectionIndex(70)).setBlockState(2, 6, 4, state);
                var chest = new net.minecraft.world.level.block.entity.ChestBlockEntity(at, state);
                chest.setCustomName(net.minecraft.network.chat.Component.literal("BeforePostLoad"));
                chest.setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 7));
                seed.setBlockEntity(chest);
                seed.setInhabitedTime(98765L);
                var terrain = net.minecraft.world.level.chunk.storage.ChunkSerializer.write(level, seed);
                // 比较同一整列的原版持久化字节。含有空气、生物群系单值区段及一个带箱子的混合区段。
                // 仅对照 sections，排除原版保存时间和 P2P 附加数据的差异。
                var snapshot = imsng.player_to_player.group.ChunkState.snapshot(level, seed);
                if (terrain.getList("sections", 10).size() < 2
                        || !java.util.Arrays.equals(sectionBytes(terrain), sectionBytes(snapshot)))
                    throw new IllegalStateException("P2P 快照与原版区段持久化字节不一致");
                System.out.println("SPLIT_PROBE_PALETTE_OK");
                // 原版把光层交给异步任务。读完立刻保存时，如果光层还没有写进快照，
                // 该快照必须允许下一次原版加载重新计算光照。
                terrain.putBoolean("isLightOn", true);
                var light = new byte[2048];
                java.util.Arrays.fill(light, (byte) 0x77);
                var section = imposterLightSection(terrain);
                section.putByteArray("BlockLight", light);
                section.putByteArray("SkyLight", light.clone());
                var expected = terrain.getList("block_entities", 10).copy();
                var decoded = net.minecraft.world.level.chunk.storage.ChunkSerializer.read(
                        level, level.getPoiManager(), pos, terrain);
                if (!(decoded instanceof net.minecraft.world.level.chunk.ImposterProtoChunk proxy)
                        || expected.size() != 1 || !proxy.getWrapped().getBlockEntitiesPos().isEmpty())
                    throw new IllegalStateException("未构造出仍等待原版 postLoad 的 FULL 存档");
                var before = imsng.player_to_player.group.ChunkState.snapshot(level, proxy);
                var savedLight = imposterLightSection(before);
                boolean lightsComplete = java.util.Arrays.equals(light, savedLight.getByteArray("BlockLight"))
                        && java.util.Arrays.equals(light, savedLight.getByteArray("SkyLight"));
                System.out.println("SPLIT_PROBE_IMPOSTER_LIGHT complete=" + lightsComplete
                        + " valid=" + before.getBoolean("isLightOn"));
                if (!lightsComplete && before.getBoolean("isLightOn"))
                    throw new IllegalStateException("外圈快照未取得完整光层却保留了光照完成标记");
                var full = proxy.getWrapped();
                var viaFull = imsng.player_to_player.group.ChunkState.snapshot(level, full);
                if (before.getLong("InhabitedTime") != 98765L || !expected.equals(before.get("block_entities"))
                        || !expected.equals(viaFull.get("block_entities")) || !full.getBlockEntitiesPos().isEmpty())
                    throw new IllegalStateException("外圈快照丢失方块实体或居住时间，或提前触发了 postLoad");
                before.getList("block_entities", 10).clear();
                full.runPostLoad();
                if (!(full.getBlockEntity(at) instanceof net.minecraft.world.level.block.entity.ChestBlockEntity live)
                        || !"BeforePostLoad".equals(live.getName().getString()) || live.getItem(0).getCount() != 7)
                    throw new IllegalStateException("原版 postLoad 没有恢复命名箱子和物品");
                live.setCustomName(net.minecraft.network.chat.Component.literal("AfterPostLoad"));
                var after = imsng.player_to_player.group.ChunkState.snapshot(level, proxy);
                if (!after.getList("block_entities", 10).getCompound(0).getString("CustomName").contains("AfterPostLoad"))
                    throw new IllegalStateException("旧方块实体覆盖了已加载箱子的新内容");
                full.clearAllBlockEntities();
                if (!imsng.player_to_player.group.ChunkState.snapshot(level, full).getList("block_entities", 10).isEmpty())
                    throw new IllegalStateException("已移除的箱子在后续快照复活");
                System.out.println("SPLIT_PROBE_IMPOSTER_OK count=7 inhabited=98765 updated=true removed=true");
            }
            private static byte[] sectionBytes(net.minecraft.nbt.CompoundTag terrain) {
                var sections = new net.minecraft.nbt.CompoundTag();
                sections.put("sections", terrain.getList("sections", 10).copy());
                var bytes = new java.io.ByteArrayOutputStream();
                try {
                    net.minecraft.nbt.NbtIo.writeCompressed(sections, bytes);
                } catch (java.io.IOException failure) {
                    throw new IllegalStateException("区段对照编码失败", failure);
                }
                return bytes.toByteArray();
            }
            private static net.minecraft.nbt.CompoundTag imposterLightSection(net.minecraft.nbt.CompoundTag terrain) {
                var sections = terrain.getList("sections", 10);
                for (int i = 0; i < sections.size(); i++) {
                    if (sections.getCompound(i).getByte("Y") == 4) return sections.getCompound(i);
                }
                throw new IllegalStateException("命名箱子所在的区段缺失");
            }
            """;
}
