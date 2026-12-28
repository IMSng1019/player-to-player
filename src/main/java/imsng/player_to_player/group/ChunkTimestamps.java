package imsng.player_to_player.group;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

/**
 * 预同步、退出、区块 WAL 和中心的三份 MCA 统一使用中心 Time。只有计算组生成独立
 * 快照时向中心换算，及持有者从权威快照恢复时反向换算；转发、重试、中心无人接管均不动。
 * 只处理 1.20.4 明确使用绝对 gameTime 的字段。方块和流体计划刻的 t、Brain 的 ttl、
 * 居住时长、年龄等均是相对量，不按键名猜测模组字段的含义。
 */
public final class ChunkTimestamps {
    private ChunkTimestamps() { }

    /** terrain 是本次独占的地形根标签，但内部列表可能仍引用休眠实体缓存或延迟加载数据。 */
    static void shift(CompoundTag terrain, long offset) {
        if (offset == 0) return;
        move(terrain, "LastUpdate", offset);
        shiftList(terrain, "entities", offset, false, null);
        shiftList(terrain, "block_entities", offset, true, null);
        if (!terrain.contains(ChunkState.KEY, Tag.TAG_COMPOUND)) return;
        var state = terrain.getCompound(ChunkState.KEY);
        if (state.contains("entities", Tag.TAG_COMPOUND)) {
            var column = state.getCompound("entities");
            // 没有活跃实体时 mergeEntities 会直接返回 EntityStorage 缓存列，不能改写该列。
            if (column.get("Entities") instanceof ListTag entities && entities.stream()
                    .anyMatch(value -> value instanceof CompoundTag tag && needsEntityShift(tag))) {
                var copy = column.copy();
                for (Tag raw : copy.getList("Entities", Tag.TAG_COMPOUND)) entity((CompoundTag) raw, offset);
                state.put("entities", copy);
            }
        }
    }

    private static boolean needsEntityShift(CompoundTag entity) {
        return switch (entity.getString("id")) {
            case "minecraft:villager", "minecraft:camel", "minecraft:command_block_minecart" -> true;
            default -> entity.contains("Passengers", Tag.TAG_LIST);
        };
    }

    /**
     * 候选必须在下一次感测体演算时可选。中心时钟采样和冻结时刻可能不同，
     * 故在线交接已经发生的候选至迟属于接管前一刻。真正的传播剩余时间 event_delay 不变。
     */
    static void alignLiveVibrations(CompoundTag terrain, long lastCompletedTick) {
        shiftList(terrain, "block_entities", 0, true, lastCompletedTick);
    }

    private static boolean pendingVibration(String id, CompoundTag block) {
        if (!id.equals("minecraft:sculk_sensor") && !id.equals("minecraft:calibrated_sculk_sensor")
                && !id.equals("minecraft:sculk_shrieker")) return false;
        var selector = block.getCompound("listener").getCompound("selector");
        return selector.contains("event", Tag.TAG_COMPOUND) && selector.contains("tick", Tag.TAG_LONG);
    }

    private static void shiftList(CompoundTag terrain, String key, long offset, boolean blocks, Long ceiling) {
        if (!(terrain.get(key) instanceof ListTag list)) return;
        ListTag shifted = null;
        for (int index = 0; index < list.size(); index++) {
            if (!(list.get(index) instanceof CompoundTag original)) continue;
            String id = original.getString("id");
            boolean vibration = blocks && pendingVibration(id, original);
            if (ceiling != null && (!vibration
                    || original.getCompound("listener").getCompound("selector").getLong("tick") <= ceiling)) continue;
            if (blocks && !vibration && !id.equals("minecraft:command_block") && !id.equals("minecraft:trial_spawner")) continue;
            if (!blocks && !needsEntityShift(original)) continue;
            // ProtoChunk 仍可能持有列表及其元素。只复制被改动的条目，避免复制整列箱子内容。
            if (shifted == null) {
                shifted = new ListTag();
                shifted.addAll(list);
            }
            var copy = original.copy();
            if (!blocks) entity(copy, offset);
            else if (vibration) {
                var selector = copy.getCompound("listener").getCompound("selector");
                if (ceiling == null) move(selector, "tick", offset);
                else selector.putLong("tick", ceiling);
            }
            else if (id.equals("minecraft:command_block")) move(copy, "LastExecution", offset);
            else {
                if (copy.getLong("cooldown_ends_at") != 0) move(copy, "cooldown_ends_at", offset);
                if (copy.getLong("next_mob_spawns_at") != 0) move(copy, "next_mob_spawns_at", offset);
            }
            shifted.set(index, copy);
        }
        if (shifted != null) terrain.put(key, shifted);
    }

    /** 有玩家骑乘的载具随玩家文件落盘，独立于普通实体列。调用方传入原版刚刚生成或加载的标签。 */
    public static void shiftVehicle(CompoundTag player, long offset) {
        if (offset == 0 || player == null || !player.contains("RootVehicle", Tag.TAG_COMPOUND)) return;
        var root = player.getCompound("RootVehicle");
        if (root.contains("Entity", Tag.TAG_COMPOUND)) entity(root.getCompound("Entity"), offset);
    }

    private static void entity(CompoundTag tag, long offset) {
        switch (tag.getString("id")) {
            case "minecraft:villager" -> {
                move(tag, "LastRestock", offset);
                // Villager.maybeDecayGossip 将零视作未开始计时。
                if (tag.getLong("LastGossipDecay") != 0) move(tag, "LastGossipDecay", offset);
                var memories = tag.getCompound("Brain").getCompound("memories");
                move(memories.getCompound("minecraft:last_slept"), "value", offset);
                move(memories.getCompound("minecraft:last_woken"), "value", offset);
                move(memories.getCompound("minecraft:last_worked_at_poi"), "value", offset);
            }
            case "minecraft:command_block_minecart" -> move(tag, "LastExecution", offset);
            case "minecraft:camel" -> {
                // 正负号区分站立和坐下，不能把负值当普通时间戳相加。新时钟太小时保持姿态。
                long tick = tag.getLong("LastPoseTick");
                if (tick != 0 && tick != Long.MIN_VALUE && tag.contains("LastPoseTick", Tag.TAG_LONG)) {
                    long moved = Math.max(1L, Math.addExact(Math.abs(tick), offset));
                    tag.putLong("LastPoseTick", tick < 0 ? -moved : moved);
                }
            }
        }
        if (tag.contains("Passengers", Tag.TAG_LIST)) {
            for (Tag child : tag.getList("Passengers", Tag.TAG_COMPOUND)) entity((CompoundTag) child, offset);
        }
    }

    private static void move(CompoundTag tag, String key, long offset) {
        if (tag.contains(key, Tag.TAG_LONG)) tag.putLong(key, Math.addExact(tag.getLong(key), offset));
    }
}
