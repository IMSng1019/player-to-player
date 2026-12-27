package imsng.player_to_player.saveddata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 用完全独立的副本验证冲突处理，避免两个候选共用引用导致测试假通过。 */
class DocumentMergeTest {
    private static CompoundTag tag(String snbt) throws Exception { return TagParser.parseTag(snbt); }

    @Test void independentStorageKeysMergeButNestedBusinessValuesStayAtomic() throws Exception {
        var before = tag("{contents:{a:{x:1,y:1},b:{x:2}}}");
        var first = tag("{contents:{a:{x:8,y:1},b:{x:2}}}");
        var other = tag("{contents:{a:{x:1,y:1},c:{x:3}}}");
        var result = DocumentMerge.merge("command_storage_demo", before, first, other);
        assertEquals(tag("{contents:{a:{x:8,y:1},c:{x:3}}}"), result);
        assertEquals(result, DocumentMerge.merge("command_storage_demo", before, first, result));
        assertThrows(DocumentMerge.Conflict.class, () -> DocumentMerge.merge("command_storage_demo", before, first,
                tag("{contents:{a:{x:1,y:2},b:{x:2}}}")));
        assertEquals(1, before.getCompound("contents").getCompound("a").getInt("x"));
    }

    @Test void scoresAreIdentifiedByObjectiveAndHolderAndTeamDoubleMembershipIsRejected() throws Exception {
        var before = tag("{Objectives:[{Name:points}],PlayerScores:[],Teams:[]}");
        var a = before.copy();
        a.getList("PlayerScores", 10).add(tag("{Objective:points,Name:alpha,Score:2}"));
        var b = before.copy();
        b.getList("PlayerScores", 10).add(tag("{Objective:points,Name:beta,Score:4}"));
        var result = DocumentMerge.merge("scoreboard", before, a, b);
        assertEquals(2, result.getList("PlayerScores", 10).size());
        assertThrows(DocumentMerge.Conflict.class, () -> DocumentMerge.merge("scoreboard", before,
                tag("{Objectives:[],PlayerScores:[],Teams:[]}"), b));
        assertThrows(DocumentMerge.Conflict.class, () -> DocumentMerge.merge("scoreboard", before,
                tag("{Objectives:[{Name:points}],Teams:[{Name:red,Players:[one]}]}"),
                tag("{Objectives:[{Name:points}],Teams:[{Name:blue,Players:[one]}]}")));
        var duplicate = a.copy();
        duplicate.getList("PlayerScores", 10).add(tag("{Objective:points,Name:alpha,Score:1}"));
        assertThrows(IllegalArgumentException.class, () -> DocumentMerge.canonical("scoreboard", duplicate));
    }

    @Test void disjointPixelsCanConvergeButConflictingExplorationIsNotInvented() {
        var base = new CompoundTag();
        base.putByteArray("colors", new byte[128 * 128]);
        var first = base.copy();
        first.getByteArray("colors")[0] = 5;
        var second = base.copy();
        second.getByteArray("colors")[1] = 8;
        var merged = DocumentMerge.merge("map_1", base, first, second);
        assertEquals(5, merged.getByteArray("colors")[0]);
        assertEquals(8, merged.getByteArray("colors")[1]);
        second.getByteArray("colors")[0] = 9;
        assertThrows(DocumentMerge.Conflict.class, () -> DocumentMerge.merge("map_1", base, first, second));
        var resized = base.copy();
        resized.putByteArray("colors", new byte[2]);
        assertThrows(IllegalArgumentException.class, () -> DocumentMerge.canonical("map_1", resized));
    }

    @Test void unrecognizedDocumentsNeverMergeByFieldName() throws Exception {
        var old = tag("{x:0,y:0}");
        assertThrows(DocumentMerge.Conflict.class, () -> DocumentMerge.merge("mod:data", old,
                tag("{x:1,y:0}"), tag("{x:0,y:1}")));
        assertThrows(IllegalArgumentException.class, () -> DocumentMerge.canonical("command_storage_../evil", old));
        assertThrows(IllegalArgumentException.class, () -> DocumentMerge.canonical("map_001", old));
        assertThrows(IllegalArgumentException.class, () -> DocumentMerge.canonical("idcounts", old));
    }
}
