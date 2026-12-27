package imsng.player_to_player.group;

import imsng.player_to_player.mixin.RedstoneTorchAccess;
import imsng.player_to_player.mixin.TorchToggleAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock.Toggle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 原版火把烧毁是维度内按位置统计的滑动窗口，未写在方块、方块实体或计划刻里。
 * 交权只搬运已发生的熄灭记录，是否烧毁、何时安排重新点亮均由原版自行决定。
 * 即使原位置的火把被打掉或刚换成壁挂火把，该位置的历史在原版中依然有效。
 */
final class RedstoneTorchHistory {
    private static final String POSITIONS = "torches";
    private static final String AGES = "ages";
    private static final String ELAPSE = "ageWhileUnloaded";
    private static final int WINDOW = RedstoneTorchBlock.RECENT_TOGGLE_TIMER;

    // 原版只从头移除过期项、在尾部追加。批量交接时通过首尾身份和长度复用分列结果，
    // 避免严格模式每个区块都扫描整座红石工厂。自行合并记录后显式失效。
    private final Map<Long, List<Toggle>> columns = new HashMap<>();
    private Toggle first;
    private Toggle last;
    private int count;

    private static BlockPos pos(Toggle toggle) {
        return ((TorchToggleAccess) toggle).player_to_player$position();
    }

    private static long when(Toggle toggle) {
        return ((TorchToggleAccess) toggle).player_to_player$when();
    }

    private void invalidate() {
        columns.clear();
        count = 0;
        first = last = null;
    }

    private List<Toggle> column(List<Toggle> all, long key) {
        if (all == null || all.isEmpty()) {
            if (count != 0) invalidate();
            return null;
        }
        if (count != all.size() || first != all.get(0) || last != all.get(count - 1)) {
            invalidate();
            count = all.size();
            first = all.get(0);
            last = all.get(count - 1);
            for (var toggle : all)
                columns.computeIfAbsent(ChunkPos.asLong(pos(toggle)), ignored -> new ArrayList<>()).add(toggle);
        }
        return columns.get(key);
    }

    void capture(ServerLevel level, ChunkPos chunk, CompoundTag info, boolean continuous) {
        var changes = column(RedstoneTorchAccess.player_to_player$toggles().get(level), chunk.toLong());
        if (changes == null) return;
        long now = level.getGameTime();
        int start = 0;
        // 原版在下一次火把 tick 才清理过期项，捕获时不能为此修改正在使用的原列表。
        while (start < changes.size() && now - when(changes.get(start)) > WINDOW) ++start;
        if (start == changes.size()) return;
        long[] positions = new long[changes.size() - start];
        byte[] ages = new byte[positions.length];
        for (int i = 0; i < positions.length; ++i) {
            var change = changes.get(start + i);
            positions[i] = pos(change).asLong();
            ages[i] = (byte) Math.max(0, now - when(change));
        }
        info.putLongArray(POSITIONS, positions);
        info.putByteArray(AGES, ages);
        if (!continuous) markUnloaded(info);
    }

    static void markUnloaded(CompoundTag info) {
        info.putBoolean(ELAPSE, true);
    }

    static boolean hasRecords(CompoundTag info) {
        return info.contains(POSITIONS, Tag.TAG_LONG_ARRAY);
    }

    static CompoundTag deferred(CompoundTag info) {
        if (!info.contains(POSITIONS)) return null;
        var history = new CompoundTag();
        history.putLongArray(POSITIONS, info.getLongArray(POSITIONS));
        history.putByteArray(AGES, info.getByteArray(AGES));
        return history;
    }

    static void validate(ChunkPos chunk, CompoundTag info) {
        if (!info.contains(POSITIONS) && !info.contains(AGES) && !info.contains(ELAPSE)) return;
        if (!info.contains(POSITIONS, Tag.TAG_LONG_ARRAY) || !info.contains(AGES, Tag.TAG_BYTE_ARRAY)
                || info.contains(ELAPSE) && (!info.contains(ELAPSE, Tag.TAG_BYTE) || info.getByte(ELAPSE) != 1
                || info.getBoolean("live")))
            throw new IllegalArgumentException("红石火把历史字段不完整");
        long[] positions = info.getLongArray(POSITIONS);
        byte[] ages = info.getByteArray(AGES);
        if (positions.length != ages.length || ages.length == 0)
            throw new IllegalArgumentException("红石火把历史长度不一致");
        int previous = WINDOW;
        for (int i = 0; i < ages.length; ++i) {
            if (ages[i] < 0 || ages[i] > previous || ChunkPos.asLong(BlockPos.of(positions[i])) != chunk.toLong())
                throw new IllegalArgumentException("红石火把历史顺序错误或越界");
            previous = ages[i];
        }
    }

    /** 普通卸载不暂停火把的 60 刻窗口。跨主端时 LastUpdate 已换算到当前时钟域。 */
    static long elapsed(long now, long saved) {
        if (now <= saved) return 0;
        long difference = now - saved;
        return difference < 0 || difference > WINDOW ? WINDOW + 1L : difference;
    }

    void restore(ServerLevel level, ChunkPos chunk, CompoundTag info, long saved, long now) {
        forget(level, chunk.toLong());
        if (!info.contains(POSITIONS)) return;
        long passed = info.getBoolean(ELAPSE) ? elapsed(now, saved) : 0;
        long[] positions = info.getLongArray(POSITIONS);
        byte[] ages = info.getByteArray(AGES);
        if (ages[ages.length - 1] + passed > WINDOW) return;
        var history = RedstoneTorchAccess.player_to_player$toggles().computeIfAbsent(level, ignored -> new ArrayList<>());
        for (int i = 0; i < positions.length; ++i) {
            long age = ages[i] + passed;
            if (age <= WINDOW) history.add(new Toggle(BlockPos.of(positions[i]), now - age));
        }
        // 原版只检查表头是否过期。后到的列可能包含更老的记录，直接追加会延长烧毁窗口。
        history.sort(Comparator.comparingLong(RedstoneTorchHistory::when));
        invalidate();
    }

    void forget(ServerLevel level, long key) {
        var history = RedstoneTorchAccess.player_to_player$toggles().get(level);
        if (column(history, key) == null) return;
        history.removeIf(toggle -> ChunkPos.asLong(pos(toggle)) == key);
        invalidate();
    }
}
