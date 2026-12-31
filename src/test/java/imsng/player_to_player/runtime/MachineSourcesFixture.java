package imsng.player_to_player.runtime;

/** 与临时计算服一起编译的场景。只布置及拆除测试设备，不主动声明任何依赖。 */
final class MachineSourcesFixture {
    static final String SOURCE = """
                    private final net.minecraft.core.BlockPos lamp = new net.minecraft.core.BlockPos(2,112,2);
                    private final net.minecraft.core.BlockPos fluid = new net.minecraft.core.BlockPos(6,112,6);
                    private net.minecraft.world.entity.decoration.ArmorStand vehicle, passenger;
                    private net.minecraft.world.entity.animal.Bee bee;

                    private net.minecraft.world.entity.decoration.ArmorStand mobile(net.minecraft.server.level.ServerLevel level) {
                        var stand = new net.minecraft.world.entity.decoration.ArmorStand(level, 9.5, 112.0, 9.5);
                        stand.setNoGravity(true);
                        stand.addTag("lab_device");
                        if (!level.addFreshEntity(stand)) throw new IllegalStateException("设备实体创建失败");
                        return stand;
                    }

                    private void installScheduledDevices(net.minecraft.server.level.ServerLevel level) {
                        var light = net.minecraft.world.level.block.Blocks.REDSTONE_LAMP;
                        level.setBlockAndUpdate(lamp, light.defaultBlockState());
                        level.scheduleTick(lamp, light, 1);
                        for (var side : net.minecraft.core.Direction.values()) {
                            if (side != net.minecraft.core.Direction.UP)
                                level.setBlockAndUpdate(fluid.relative(side), net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
                        }
                        level.setBlockAndUpdate(fluid, net.minecraft.world.level.block.Blocks.WATER.defaultBlockState());
                        level.scheduleTick(fluid, net.minecraft.world.level.material.Fluids.WATER, 1);
                        level.setBlockAndUpdate(new net.minecraft.core.BlockPos(33, 112, 5),
                                net.minecraft.world.level.block.Blocks.BEEHIVE.defaultBlockState());
                        bee = new net.minecraft.world.entity.animal.Bee(net.minecraft.world.entity.EntityType.BEE, level);
                        bee.setPos(11.5, 112, 5.5);
                        bee.setNoGravity(true);
                        bee.setNoAi(true);
                        bee.addTag("lab_bee");
                        if (!level.addFreshEntity(bee)) throw new IllegalStateException("蜜蜂创建失败");
                        vehicle = mobile(level);
                        passenger = mobile(level);
                        if (!passenger.startRiding(vehicle, true)) throw new IllegalStateException("设备乘客建立失败");
                    }

                    private void removeScheduledDevices(net.minecraft.server.level.ServerLevel level) {
                        if (!bee.getTags().contains("lab_bee_valid")) throw new AssertionError("蜜蜂未验证过蜂巢");
                        bee.discard();
                        passenger.discard();
                        vehicle.discard();
                        level.removeBlock(lamp, false);
                        level.setBlockAndUpdate(fluid, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                    }
                    """;
}
