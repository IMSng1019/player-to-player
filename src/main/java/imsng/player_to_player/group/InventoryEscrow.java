package imsng.player_to_player.group;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.BeaconMenu;
import net.minecraft.world.inventory.CartographyTableMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.inventory.GrindstoneMenu;
import net.minecraft.world.inventory.LoomMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.SmithingMenu;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.ItemStack;

/**
 * 断主时原版菜单没有机会执行 removed。将本来应退回给玩家的物品随严格时间帧保存，
 * 安装中心玩家存档后在原版玩家线程归还。既不操作活动菜单，也不向未授权的世界扔掉落物。
 * 一份对象只随一个 ServerPlayer 存活，普通保存只记录重连后仍未入包的部分。
 */
public final class InventoryEscrow {
    public interface Holder {
        InventoryEscrow player_to_player$escrow();
    }

    private ListTag pending = new ListTag();
    private boolean notified;

    /** 在 saveWithoutId 得到的独立对象上追加。本机原版正常关菜单仍按原逻辑退回或掉落。 */
    public static void capture(ServerPlayer player, CompoundTag tag) {
        var menu = player.containerMenu;
        var collected = tag.getList(PlayerStateNbt.PENDING_ITEMS, Tag.TAG_COMPOUND).copy();
        append(collected, menu.getCarried());
        var crafting = player.inventoryMenu.getCraftSlots();
        for (int i = 0; i < crafting.getContainerSize(); ++i) append(collected, crafting.getItem(i));

        // 1.20.4 原版临时输入槽。物品栏合成格已经单独读取，工作台的 0 号是预览结果。
        // 只认原版精确类型，避免把模组菜单、箱子或熔炉的共享库存复制给每一个浏览者。
        var type = menu.getClass();
        int first = type == CraftingMenu.class ? 1 : 0;
        int count = 0;
        if (type == CraftingMenu.class) count = 9;
        else if (type == SmithingMenu.class || type == LoomMenu.class) count = 3;
        else if (type == AnvilMenu.class || type == GrindstoneMenu.class || type == MerchantMenu.class
                || type == CartographyTableMenu.class || type == EnchantmentMenu.class) count = 2;
        else if (type == StonecutterMenu.class || type == BeaconMenu.class) count = 1;
        for (int i = first; i < first + count; ++i) {
            var slot = menu.getSlot(i);
            if (slot.container != player.getInventory()) append(collected, slot.getItem());
        }
        if (!collected.isEmpty()) tag.put(PlayerStateNbt.PENDING_ITEMS, collected);
    }

    private static void append(ListTag list, ItemStack stack) {
        if (!stack.isEmpty()) list.add(stack.save(new CompoundTag()).copy());
    }

    public void load(CompoundTag tag) {
        pending = tag.getList(PlayerStateNbt.PENDING_ITEMS, Tag.TAG_COMPOUND).copy();
        notified = false;
    }

    public void save(CompoundTag tag) {
        if (!pending.isEmpty()) tag.put(PlayerStateNbt.PENDING_ITEMS, pending.copy());
    }

    /** 原版重生有时会替换玩家对象。移交未发放的部分，旧对象不再持有第二份。 */
    public void takeFrom(InventoryEscrow previous) {
        if (previous == this || previous.pending.isEmpty()) return;
        pending = previous.pending;
        previous.pending = new ListTag();
        notified = false;
    }

    public boolean hasPending() { return !pending.isEmpty(); }

    /** 仅使用空的主物品栏槽位，避免创造模式下 add 在背包已满时直接消费输入堆。 */
    public void returnItems(ServerPlayer player) {
        var inventory = player.getInventory();
        int before = pending.size();
        for (int i = 0; i < pending.size();) {
            int slot = inventory.getFreeSlot();
            if (slot < 0) break;
            var saved = pending.getCompound(i);
            var stack = ItemStack.of(saved.copy());
            if (stack.isEmpty() || stack.getCount() != saved.getByte("Count")) {
                // 暂时缺少对应物品的模组或自定义格式不受支持，保留原始 NBT 等待后续恢复。
                ++i;
                continue;
            }
            inventory.setItem(slot, stack);
            pending.remove(i);
        }
        if (before != pending.size()) inventory.setChanged();
        if (!pending.isEmpty() && !notified && player.connection != null) {
            player.sendSystemMessage(Component.literal("还有 " + pending.size()
                    + " 组交接物品暂存中，请腾出背包空位。若仍未归还，请检查模组环境。"));
            notified = true;
        }
    }
}
