package imsng.player_to_player.runtime;

/** 由分离测试注入真正的工作服，确保矿车的两条原版运动路径经过了 Mixin。 */
final class MinecartBoundaryProbe {
    private MinecartBoundaryProbe() {
    }

    // 在建筑高度以上给原版方法传入轨道状态，避免真实放置轨道触发邻块更新。
    // 探针车不加入实体列表，不参与后续的矿车交接和区块卸载。
    static final String SOURCE = """
            private void verifyMinecartBoundary(net.minecraft.server.level.ServerLevel level) {
                var chunks = level.getChunkSource();
                int east = INITIAL_X;
                while (chunks.getChunkNow(east + 1, INITIAL_Z) != null) east++;
                double x = east * 16.0 + 15.4, y = level.getMaxBuildHeight() + 5, z = INITIAL_Z * 16.0 + 8.5;
                var cart = new net.minecraft.world.entity.vehicle.Minecart(level, x, y, z);
                var rail = net.minecraft.world.level.block.Blocks.RAIL.defaultBlockState();
                var straight = rail.setValue(net.minecraft.world.level.block.RailBlock.SHAPE,
                        net.minecraft.world.level.block.state.properties.RailShape.EAST_WEST);
                var bend = rail.setValue(net.minecraft.world.level.block.RailBlock.SHAPE,
                        net.minecraft.world.level.block.state.properties.RailShape.SOUTH_EAST);
                try {
                    var along = net.minecraft.world.entity.vehicle.AbstractMinecart.class.getDeclaredMethod(
                            "moveAlongTrack", net.minecraft.core.BlockPos.class, net.minecraft.world.level.block.state.BlockState.class);
                    along.setAccessible(true);
                    cart.setDeltaMovement(0.4, 0, 0);
                    for (int i = 0; i < 3; i++) along.invoke(cart, cart.blockPosition(), straight);
                    if (cart.getX() != x || cart.getZ() != z || cart.getDeltaMovement().x != 0.4)
                        throw new IllegalStateException("直轨等待时越界或丢失速度 " + cart.position());

                    cart.setPos(x, y, z - 0.2);
                    cart.setDeltaMovement(0, 0, 0);
                    along.invoke(cart, cart.blockPosition(), bend);
                    if (cart.getX() != x || cart.getZ() != z - 0.2)
                        throw new IllegalStateException("静止矿车被弯轨对齐到未就绪邻块 " + cart.position());

                    cart.setPos(x, y, z);
                    cart.setDeltaMovement(0.4, -0.2, 0);
                    cart.tick();
                    if (cart.getX() != x || !(cart.getY() < y) || chunks.getChunkNow(east + 1, INITIAL_Z) != null)
                        throw new IllegalStateException("脱轨矿车越界、停止下落或触发邻块加载 " + cart.position());

                    // 两种运输矿车继承相同位移。边界等待期间不能因容器阻力消耗水平速度或修改库存。
                    for (var carrier : new net.minecraft.world.entity.vehicle.AbstractMinecartContainer[] {
                            new net.minecraft.world.entity.vehicle.MinecartChest(level, x, y, z),
                            new net.minecraft.world.entity.vehicle.MinecartHopper(level, x, y, z)}) {
                        carrier.setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 7));
                        carrier.setDeltaMovement(0.4, 0, 0);
                        along.invoke(carrier, carrier.blockPosition(), straight);
                        if (carrier.getX() != x || carrier.getDeltaMovement().x != 0.4 || carrier.getItem(0).getCount() != 7)
                            throw new IllegalStateException("运输矿车越界、丢失速度或库存变化 " + carrier.getType());
                    }
                    // 优先穿过两个已就绪的区块。如果视距仍在生成，至少验证起始区块内的位移和自然减速。
                    double start = INITIAL_X * 16.0 + (east > INITIAL_X ? 15.8 : 8.5);
                    cart.setPos(start, y, z);
                    cart.setDeltaMovement(0.4, 0, 0);
                    along.invoke(cart, cart.blockPosition(), straight);
                    if (Math.abs(cart.getX() - start - 0.4) > 1.0e-7 || Math.abs(cart.getDeltaMovement().x - 0.384) > 1.0e-7)
                        throw new IllegalStateException("已就绪直轨的位移或速度偏离原版 " + cart.position() + " " + cart.getDeltaMovement());
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException("工作服矿车边界探针失败", failure);
                }
            }
            """;
}
