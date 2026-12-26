package imsng.player_to_player.runtime;

/** 编入已有测试用服务端模组，在实际 1.20.4 玩家、槽位与 NBT 上验证交接后临时物品回收。 */
final class InventoryProbe {
    static final String SOURCE = """
            private void verifyInventoryRecovery(net.minecraft.server.MinecraftServer server) {
                var profile = new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "CarryProbe");
                var info = net.minecraft.server.level.ClientInformation.createDefault();
                var original = new net.minecraft.server.level.ServerPlayer(server, server.overworld(), profile, info);
                var inventory = original.getInventory();
                var grid = new net.minecraft.world.inventory.CraftingMenu(6, inventory);
                original.containerMenu = grid;
                var carried = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 3);
                carried.getOrCreateTag().putInt("proof", 4711);
                grid.setCarried(carried);
                grid.getSlot(1).set(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.EMERALD, 7));
                grid.getSlot(0).set(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.BEACON, 1));
                for (int i = 0; i < 36; ++i)
                    inventory.setItem(i, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE, 64));
                var nbt = new net.minecraft.nbt.CompoundTag();
                original.addAdditionalSaveData(nbt);
                imsng.player_to_player.group.InventoryEscrow.capture(original, nbt);
                if (nbt.getList("player_to_player:pending_items", 10).size() != 2
                        || grid.getCarried().getCount() != 3 || grid.getSlot(1).getItem().getCount() != 7)
                    throw new IllegalStateException("误复制预览结果或玩家背包，或采集改变了活动容器");
                var box = net.minecraft.world.inventory.ChestMenu.threeRows(9, inventory);
                box.getSlot(0).set(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.GOLD_INGOT, 19));
                box.setCarried(carried);
                original.containerMenu = box;
                var chestFrame = new net.minecraft.nbt.CompoundTag();
                imsng.player_to_player.group.InventoryEscrow.capture(original, chestFrame);
                if (chestFrame.getList("player_to_player:pending_items", 10).size() != 1)
                    throw new IllegalStateException("箱内物品只能由方块实体持有");
                var restored = new net.minecraft.server.level.ServerPlayer(server, server.overworld(), profile, info);
                restored.readAdditionalSaveData(nbt);
                var retained = new net.minecraft.nbt.CompoundTag();
                restored.addAdditionalSaveData(retained);
                if (retained.getList("player_to_player:pending_items", 10).size() != 2)
                    throw new IllegalStateException("背包满时临时物品在再次保存时丢失");
                var destination = restored.getInventory();
                destination.setItem(2, net.minecraft.world.item.ItemStack.EMPTY);
                destination.setItem(3, net.minecraft.world.item.ItemStack.EMPTY);
                var state = ((imsng.player_to_player.group.InventoryEscrow.Holder) restored).player_to_player$escrow();
                state.returnItems(restored);
                state.returnItems(restored);
                var after = new net.minecraft.nbt.CompoundTag();
                restored.addAdditionalSaveData(after);
                if (after.contains("player_to_player:pending_items")
                        || !destination.getItem(2).is(net.minecraft.world.item.Items.DIAMOND)
                        || destination.getItem(2).getCount() != 3 || destination.getItem(2).getTag().getInt("proof") != 4711
                        || !destination.getItem(3).is(net.minecraft.world.item.Items.EMERALD)
                        || destination.getItem(3).getCount() != 7)
                    throw new IllegalStateException("归还临时物品时数量、标签或顺序错误");
                System.out.println("P2P_INVENTORY_PROBE_OK cursor=3 grid=7 pending=0");
            }
            """;
}
