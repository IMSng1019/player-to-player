package imsng.player_to_player.group;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChunkTimestampsTest {
    private static CompoundTag entry(String id) {
        var tag = new CompoundTag();
        tag.putString("id", id);
        return tag;
    }

    private static ListTag list(CompoundTag... values) {
        var list = new ListTag();
        for (var value : values) list.add(value);
        return list;
    }

    private static CompoundTag villager() {
        var entity = entry("minecraft:villager");
        entity.putLong("LastRestock", 99900);
        entity.putLong("LastGossipDecay", 99100);
        var brain = new CompoundTag();
        var memories = new CompoundTag();
        var slept = new CompoundTag();
        slept.putLong("value", 99600);
        slept.putLong("ttl", 60);
        memories.put("minecraft:last_slept", slept);
        memories.put("mod:timer", slept.copy());
        brain.put("memories", memories);
        entity.put("Brain", brain);
        return entity;
    }

    @Test
    void transferViaCenterPreservesAgeAndDoesNotChangeCachedEntityOrRelativeTicks() {
        var mount = entry("minecraft:boat");
        mount.put("Passengers", list(villager()));
        var sleeping = new CompoundTag();
        sleeping.put("Entities", list(mount));
        var cached = sleeping.copy();
        var terrain = new CompoundTag();
        terrain.putLong("LastUpdate", 100000);
        terrain.putLong("InhabitedTime", 1111);
        terrain.put(ChunkState.KEY, ChunkState.columns(sleeping, null));
        var tick = new CompoundTag();
        tick.putInt("t", 3);
        terrain.put("block_ticks", list(tick));
        var before = terrain.copy();

        // A=100000，中心=110000，B=80000。中心存储的原版实体文件也必须使用中心时钟。
        ChunkTimestamps.shift(terrain, 10000);
        assertEquals(cached, sleeping);
        assertEquals(110000, terrain.getLong("LastUpdate"));
        assertEquals(109900, passenger(terrain).getLong("LastRestock"));
        var wal = terrain.copy();
        ChunkTimestamps.shift(terrain, -30000);
        var villager = passenger(terrain);
        assertEquals(79900, villager.getLong("LastRestock"));
        assertEquals(79100, villager.getLong("LastGossipDecay"));
        var memories = villager.getCompound("Brain").getCompound("memories");
        assertEquals(79600, memories.getCompound("minecraft:last_slept").getLong("value"));
        assertEquals(60, memories.getCompound("minecraft:last_slept").getLong("ttl"));
        assertEquals(99600, memories.getCompound("mod:timer").getLong("value"));
        assertEquals(1111, terrain.getLong("InhabitedTime"));
        assertEquals(before.get("block_ticks"), terrain.get("block_ticks"));

        // B 反复卸载、加载不应重复累加偏移，中心无人接管直接消费 WAL。
        for (int i = 0; i < 5; ++i) {
            ChunkTimestamps.shift(terrain, 30000);
            assertEquals(wal, terrain);
            ChunkTimestamps.shift(terrain, 0);
            assertEquals(wal, terrain);
            ChunkTimestamps.shift(terrain, -30000);
        }
        ChunkTimestamps.shift(terrain, 20000);
        assertEquals(before, terrain);
    }

    private static CompoundTag passenger(CompoundTag terrain) {
        return terrain.getCompound(ChunkState.KEY).getCompound("entities").getList("Entities", 10)
                .getCompound(0).getList("Passengers", 10).getCompound(0);
    }

    @Test
    void onlyKnownAbsoluteFieldsMoveIncludingDeferredListsAndPlayerMount() {
        var legacy = villager();
        legacy.putLong("LastGossipDecay", 0); // 原版以 0 表示未开始计时
        var mod = entry("mod:villager");
        mod.putLong("LastRestock", 666);
        var command = entry("minecraft:command_block");
        command.putLong("LastExecution", 1000);
        var spawner = entry("minecraft:trial_spawner");
        spawner.putLong("cooldown_ends_at", 1500);
        spawner.putLong("next_mob_spawns_at", 0);
        var terrain = new CompoundTag();
        var legacyList = list(legacy, mod);
        var blockList = list(command, spawner);
        terrain.put("entities", legacyList);
        terrain.put("block_entities", blockList);
        ChunkTimestamps.shift(terrain, -200);
        assertEquals(99700, terrain.getList("entities", 10).getCompound(0).getLong("LastRestock"));
        assertEquals(99900, legacy.getLong("LastRestock"));
        assertSame(legacy, legacyList.get(0));
        assertSame(command, blockList.get(0));
        assertEquals(0, terrain.getList("entities", 10).getCompound(0).getLong("LastGossipDecay"));
        assertEquals(mod, terrain.getList("entities", 10).getCompound(1));
        assertEquals(800, terrain.getList("block_entities", 10).getCompound(0).getLong("LastExecution"));
        assertEquals(1300, terrain.getList("block_entities", 10).getCompound(1).getLong("cooldown_ends_at"));
        assertEquals(0, terrain.getList("block_entities", 10).getCompound(1).getLong("next_mob_spawns_at"));
        assertEquals(1000, command.getLong("LastExecution"));
        assertFalse(terrain.contains("LastUpdate"));
        assertFalse(terrain.contains(ChunkState.KEY));

        var camel = entry("minecraft:camel");
        camel.putLong("LastPoseTick", -1000); // 骆驼以符号表示姿态
        var player = new CompoundTag();
        var root = new CompoundTag();
        root.put("Entity", camel);
        player.put("RootVehicle", root);
        ChunkTimestamps.shiftVehicle(player, 200);
        assertEquals(-1200, player.getCompound("RootVehicle").getCompound("Entity").getLong("LastPoseTick"));
        ChunkTimestamps.shiftVehicle(player, -200);
        assertEquals(-1000, player.getCompound("RootVehicle").getCompound("Entity").getLong("LastPoseTick"));
    }

    @Test
    void unrelatedPlayersAndPlainVanillaEntitiesStayUntouched() {
        var pedestrian = new CompoundTag();
        pedestrian.putLong("LastRestock", 31);
        var other = pedestrian.copy();
        ChunkTimestamps.shiftVehicle(pedestrian, 500);
        ChunkTimestamps.shiftVehicle(null, 500);
        assertEquals(other, pedestrian);

        var minecart = entry("minecraft:command_block_minecart");
        minecart.putLong("LastExecution", 750);
        var root = new CompoundTag();
        root.put("Entity", minecart);
        var rider = new CompoundTag();
        rider.put("RootVehicle", root);
        ChunkTimestamps.shiftVehicle(rider, 500);
        assertEquals(1250, minecart.getLong("LastExecution"));
        assertEquals(other, pedestrian);
        var untouched = entry("minecraft:item");
        untouched.putShort("Age", (short) 300);
        var stored = new CompoundTag();
        stored.put("Entities", list(untouched));
        var terrain = new CompoundTag();
        terrain.put(ChunkState.KEY, ChunkState.columns(stored, null));
        ChunkTimestamps.shift(terrain, -500);
        assertSame(stored, terrain.getCompound(ChunkState.KEY).get("entities"));
        assertEquals(300, untouched.getShort("Age"));
    }
}
