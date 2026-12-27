package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 文档合并只承认原版已知的独立记录。比较共同基线、提议和当前值，删除也参与比较。
 * 未知模组字段、同一计分项、同一命令存储键以及队伍的内容都是不可拆分的值。
 */
final class DocumentMerge {
    static final String BOARD = "scoreboard";
    static final String STORAGE = "command_storage_";
    static final int MAX_SIZE = 2 << 20;
    private static final Pattern COMMAND = Pattern.compile("command_storage_[a-z0-9_.-]{1,160}");
    private static final Pattern MAP = Pattern.compile("map_(?:0|[1-9][0-9]{0,9})");
    private static final List<String> ROWS = List.of("Objectives", "PlayerScores", "Teams");
    static final class Conflict extends IllegalStateException {
        Conflict(String key) { super("并发修改同一项或记录引用失效: " + key); }
    }

    private DocumentMerge() { }

    static boolean supported(String key) {
        if (BOARD.equals(key)) return true;
        if (COMMAND.matcher(key).matches()) return !key.endsWith(".");
        if (!MAP.matcher(key).matches()) return false;
        return Long.parseLong(key.substring(4)) <= Integer.MAX_VALUE;
    }

    static CompoundTag canonical(String id, CompoundTag source) {
        if (!supported(id) || source.sizeInBytes() < 0 || source.sizeInBytes() > MAX_SIZE)
            throw new IllegalArgumentException("世界记录名称或大小无效");
        if (id.equals(BOARD)) {
            CompoundTag board = new CompoundTag();
            for (String name : ROWS) {
                if (source.contains(name) && !(source.get(name) instanceof ListTag))
                    throw new IllegalArgumentException("计分板列表类型错误");
                var ordered = new ListTag();
                index(source, name).values().forEach(row -> ordered.add(row.copy()));
                board.put(name, ordered);
            }
            if (source.contains("DisplaySlots")) {
                if (!source.contains("DisplaySlots", Tag.TAG_COMPOUND))
                    throw new IllegalArgumentException("显示槽类型无效");
                if (!source.getCompound("DisplaySlots").isEmpty())
                    board.put("DisplaySlots", source.getCompound("DisplaySlots").copy());
            }
            validateBoard(board);
            return board;
        }
        if (id.startsWith(STORAGE)) {
            CompoundTag entries = source.getCompound("contents");
            if (!source.contains("contents", Tag.TAG_COMPOUND) || source.size() != 1)
                throw new IllegalArgumentException("命令存储缺少内容");
            for (String name : entries.getAllKeys())
                if (!entries.contains(name, Tag.TAG_COMPOUND) || name.length() > 1024
                        || !net.minecraft.resources.ResourceLocation.isValidPath(name))
                    throw new IllegalArgumentException("命令存储键或类型无效");
        } else if (source.getByteArray("colors").length != 128 * 128) {
            throw new IllegalArgumentException("地图像素数量错误");
        }
        return source.copy();
    }

    static CompoundTag merge(String id, CompoundTag base, CompoundTag proposed, CompoundTag current) {
        if (Objects.equals(current, base) || Objects.equals(current, proposed)) return proposed;
        if (Objects.equals(proposed, base)) return current;
        if (!supported(id) || proposed == null || current == null) throw new Conflict(id);
        if (base == null) {
            if (id.startsWith(STORAGE)) base = new CompoundTag();
            else throw new Conflict(id);
        }
        if (id.startsWith(STORAGE)) {
            CompoundTag result = new CompoundTag();
            result.put("contents", mergeKeys(base.getCompound("contents"), proposed.getCompound("contents"),
                    current.getCompound("contents")));
            return canonical(id, result);
        }
        if (id.equals(BOARD)) {
            CompoundTag board = new CompoundTag();
            for (String name : ROWS) {
                var old = index(base, name);
                var next = index(proposed, name);
                var live = index(current, name);
                var output = new ListTag();
                for (String key : keys(old.keySet(), next.keySet(), live.keySet())) {
                    CompoundTag row = select(key, old.get(key), next.get(key), live.get(key));
                    if (row != null) output.add(row.copy());
                }
                board.put(name, output);
            }
            board.put("DisplaySlots", mergeKeys(base.getCompound("DisplaySlots"), proposed.getCompound("DisplaySlots"),
                    current.getCompound("DisplaySlots")));
            return canonical(id, board);
        }
        // 地图可在不同组同时探索。只合并互不覆盖的像素，旗帜等列表保守地按整个字段比较。
        CompoundTag result = new CompoundTag();
        for (String key : keys(base.getAllKeys(), proposed.getAllKeys(), current.getAllKeys())) {
            if (key.equals("colors")) {
                byte[] a = base.getByteArray(key), b = proposed.getByteArray(key), c = current.getByteArray(key);
                if (a.length != 16384 || b.length != a.length || c.length != a.length)
                    throw new IllegalArgumentException("地图像素数量错误");
                byte[] pixels = c.clone();
                for (int i = 0; i < pixels.length; i++) {
                    if (b[i] == a[i]) continue;
                    if (c[i] != a[i] && c[i] != b[i]) throw new Conflict(id);
                    pixels[i] = b[i];
                }
                result.putByteArray(key, pixels);
            } else {
                Tag selected = select(key, base.get(key), proposed.get(key), current.get(key));
                if (selected != null) result.put(key, selected.copy());
            }
        }
        return result;
    }

    private static Set<String> keys(Set<String> base, Set<String> proposed, Set<String> current) {
        var keys = new TreeSet<>(base);
        keys.addAll(proposed);
        keys.addAll(current);
        return keys;
    }

    private static <T> T select(String key, T before, T next, T actual) {
        if (Objects.equals(before, next) || Objects.equals(actual, next)) return actual;
        if (Objects.equals(before, actual)) return next;
        throw new Conflict(key);
    }

    private static CompoundTag mergeKeys(CompoundTag before, CompoundTag next, CompoundTag actual) {
        var result = new CompoundTag();
        for (String key : keys(before.getAllKeys(), next.getAllKeys(), actual.getAllKeys())) {
            Tag value = select(key, before.get(key), next.get(key), actual.get(key));
            if (value != null) result.put(key, value.copy());
        }
        return result;
    }

    private static String text(CompoundTag row, String field) {
        String value = row.getString(field);
        if (value.isEmpty() || value.length() > 1024 || value.indexOf(0) >= 0)
            throw new IllegalArgumentException("计分板缺少有效名称 " + field);
        return value;
    }

    static Map<String, CompoundTag> index(CompoundTag data, String list) {
        var byName = new TreeMap<String, CompoundTag>();
        if (!(data.get(list) instanceof ListTag rows)) return byName;
        for (Tag entry : rows) {
            if (!(entry instanceof CompoundTag row)) throw new IllegalArgumentException("计分板行类型无效");
            String key = text(row, "Name");
            if (list.equals("PlayerScores")) key = text(row, "Objective") + '\0' + key;
            if (list.equals("Teams") && row.get("Players") instanceof ListTag players) {
                var names = new TreeSet<String>();
                for (Tag member : players) {
                    if (!(member instanceof StringTag) || !names.add(member.getAsString()))
                        throw new IllegalArgumentException("队伍成员重复或类型无效");
                }
                row = row.copy();
                var sorted = new ListTag();
                names.forEach(name -> sorted.add(StringTag.valueOf(name)));
                row.put("Players", sorted);
            }
            if (byName.put(key, row) != null) throw new IllegalArgumentException("重复的计分板记录");
        }
        return byName;
    }

    private static void validateBoard(CompoundTag board) {
        var objectives = index(board, "Objectives");
        for (var score : index(board, "PlayerScores").values()) {
            if (!objectives.containsKey(score.getString("Objective"))) throw new Conflict("PlayerScores");
        }
        CompoundTag display = board.getCompound("DisplaySlots");
        for (String key : display.getAllKeys())
            if (!objectives.containsKey(display.getString(key))) throw new Conflict("DisplaySlots");
        var members = new HashSet<String>();
        for (var team : index(board, "Teams").values()) {
            for (var player : team.getList("Players", Tag.TAG_STRING))
                if (!members.add(player.getAsString())) throw new Conflict("Teams");
        }
    }
}
