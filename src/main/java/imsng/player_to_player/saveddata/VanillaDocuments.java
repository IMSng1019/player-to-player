package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.ScoreboardSaveData;

import java.util.*;

/**
 * 原版所有维度统一从主世界分配地图、计分板和命令存储。
 * 只有这里持有 Minecraft 对象，网络/文件线程只接收复制后的 NBT，不触碰原版缓存。
 */
final class VanillaDocuments {
    private final MinecraftServer server;
    private final ServerLevel world;
    private final SavedDataView storage;
    private final DocumentSnapshots samples = new DocumentSnapshots();

    VanillaDocuments(MinecraftServer server) {
        this.server = server;
        world = server.overworld();
        storage = SavedDataView.of(world.getDataStorage());
    }

    private void requireThread() {
        if (!server.isSameThread()) throw new IllegalStateException("世界文档只能在服务器主线程操作");
    }

    SavedDataView storage() { return storage; }

    /** 捕获已加载对象，不主动从磁盘加载成千上万份未使用的地图。 */
    Map<String, CompoundTag> capture(boolean force) {
        requireThread();
        var state = new TreeMap<String, CompoundTag>();
        for (var entry : storage.player_to_player$values().entrySet()) {
            String id = entry.getKey();
            SavedData record = entry.getValue();
            if (record == null || !DocumentMerge.supported(id)) continue;
            if (id.startsWith("map_") && !(record instanceof MapItemSavedData)) continue;
            state.put(id, samples.read(id, record, server.getTickCount(), force));
        }
        state.computeIfAbsent(DocumentMerge.BOARD, ignored -> board(server.getScoreboard()));
        return state;
    }

    /** 单项确认只核对该项，不为每个响应重复遍历世界上所有已经加载的地图。 */
    CompoundTag current(String key) {
        requireThread();
        var record = storage.player_to_player$values().get(key);
        if (record != null) return samples.read(key, record, server.getTickCount(), true);
        return key.equals(DocumentMerge.BOARD) ? board(server.getScoreboard()) : null;
    }

    static CompoundTag board(Scoreboard target) {
        return DocumentMerge.canonical(DocumentMerge.BOARD, new ScoreboardSaveData(target).save(new CompoundTag()));
    }

    /** 先在临时计分板验证原版能读回完整状态，再改变在线玩家正在查看的计分板。 */
    static void verify(String id, CompoundTag data) {
        if (id.equals(DocumentMerge.BOARD)) {
            var isolated = new Scoreboard();
            new ScoreboardSaveData(isolated).load(data.copy());
            if (!board(isolated).equals(data)) throw new IllegalArgumentException("计分板数据不能无损还原");
        } else if (id.startsWith("map_")) {
            var decoded = MapItemSavedData.load(data.copy());
            if (!decoded.save(new CompoundTag()).equals(data)) throw new IllegalArgumentException("地图数据不能无损还原");
        }
    }

    /**
     * 计分项是最频繁的变更。如果目标、队伍和显示槽都不变，保留对象和追踪者，只通知受影响的分数。
     * 结构改变时通过原版删除接口清空旧引用，重新绑定目标、分数、队伍及显示槽。
     */
    static void replaceBoard(Scoreboard target, CompoundTag after) {
        CompoundTag original = board(target);
        if (original.equals(after)) return;
        if (List.of("Objectives", "Teams", "DisplaySlots").stream()
                .allMatch(name -> Objects.equals(original.get(name), after.get(name)))) {
            var before = DocumentMerge.index(original, "PlayerScores");
            var next = DocumentMerge.index(after, "PlayerScores");
            for (var entry : before.entrySet()) {
                if (next.containsKey(entry.getKey())) continue;
                CompoundTag row = entry.getValue();
                target.resetSinglePlayerScore(ScoreHolder.forNameOnly(row.getString("Name")),
                        target.getObjective(row.getString("Objective")));
            }
            // ScoreboardSaveData.load 用于冷启动。它直接替换 PlayerScores 内的值，绕过了
            // ServerScoreboard 的发包和标脏监听器。在线变更应走 ScoreAccess，保留已有引用。
            next.forEach((key, row) -> {
                if (row.equals(before.get(key))) return;
                var player = ScoreHolder.forNameOnly(row.getString("Name"));
                var objective = target.getObjective(row.getString("Objective"));
                var desired = Score.read(row);
                var score = target.getOrCreatePlayerScore(player, objective, true);
                score.set(desired.value());
                if (score.locked() != desired.isLocked()) {
                    if (desired.isLocked()) score.lock();
                    else score.unlock();
                }
                if (!Objects.equals(score.display(), desired.display())) score.display(desired.display());
                score.numberFormatOverride(desired.numberFormat());
            });
        } else {
            for (var team : List.copyOf(target.getPlayerTeams())) target.removePlayerTeam(team);
            for (var objective : List.copyOf(target.getObjectives())) target.removeObjective(objective);
            new ScoreboardSaveData(target).load(after.copy());
        }
    }

    void install(String id, CompoundTag data) {
        requireThread();
        if (id.equals(DocumentMerge.BOARD)) {
            replaceBoard(server.getScoreboard(), data);
            var record = storage.player_to_player$values().get(id);
            if (record != null) record.setDirty();
        } else if (id.startsWith(DocumentMerge.STORAGE)) {
            String namespace = id.substring(DocumentMerge.STORAGE.length());
            var commands = server.getCommandStorage();
            // 主动初始化命名空间，使删除同样作用于尚未被命令访问的旧档。
            commands.get(new ResourceLocation(namespace, "player_to_player_probe"));
            var contents = data.getCompound("contents");
            for (var key : commands.keys().filter(key -> key.getNamespace().equals(namespace)).toList()) {
                if (!contents.contains(key.getPath())) commands.set(key, new CompoundTag());
            }
            for (String key : contents.getAllKeys()) {
                var location = new ResourceLocation(namespace, key);
                var value = contents.getCompound(key);
                if (!value.equals(commands.get(location))) commands.set(location, value.copy());
            }
        } else if (id.startsWith("map_")) {
            var map = MapItemSavedData.load(data.copy());
            world.setMapData(id, map);
            map.setDirty();
        } else throw new IllegalArgumentException("未知的原版持久状态");
    }

    /** 中心写盘时从真实对象重新取值，保留其它模组在原版保存入口附加的字段。 */
    CompoundTag stored(String id, CompoundTag fallback) {
        requireThread();
        var record = storage.player_to_player$values().get(id);
        if (record == null) return fallback.copy();
        return record.save(new CompoundTag()).copy();
    }
}
