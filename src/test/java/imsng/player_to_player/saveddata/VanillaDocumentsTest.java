package imsng.player_to_player.saveddata;

import net.minecraft.network.chat.Component;
import net.minecraft.world.scores.*;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VanillaDocumentsTest {
    @BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static class Observed extends Scoreboard {
        int notified;
        @Override protected void onScoreChanged(ScoreHolder holder, Objective objective, Score score) {
            super.onScoreChanged(holder, objective, score);
            notified++;
        }
    }

    /** 加载磁盘快照的原版方法会绕过 onScoreChanged，直接用于增量同步会漏通知，也会缓存旧值。 */
    @Test void runningScoreboardRetainsExistingObjectiveAndFiresPlayerUpdates() {
        var holder = ScoreHolder.forNameOnly("Alex");
        var server = new Scoreboard();
        var objective = server.addObjective("points", ObjectiveCriteria.DUMMY, Component.literal("points"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        server.setDisplayObjective(DisplaySlot.SIDEBAR, objective);
        server.getOrCreatePlayerScore(holder, objective).set(11);
        var client = new Observed();
        VanillaDocuments.replaceBoard(client, VanillaDocuments.board(server));
        Objective existing = client.getObjective("points");
        assertEquals(11, client.getPlayerScoreInfo(holder, existing).value());
        client.notified = 0;
        var score = server.getOrCreatePlayerScore(holder, objective);
        score.set(12);
        score.unlock();
        score.display(Component.literal("new"));
        VanillaDocuments.replaceBoard(client, VanillaDocuments.board(server));
        assertSame(existing, client.getObjective("points"));
        assertTrue(client.notified > 0);
        assertEquals(VanillaDocuments.board(server), VanillaDocuments.board(client));
        int count = client.notified;
        VanillaDocuments.replaceBoard(client, VanillaDocuments.board(server));
        assertEquals(count, client.notified, "相同镜像不能重复通知");
        server.resetSinglePlayerScore(holder, objective);
        VanillaDocuments.replaceBoard(client, VanillaDocuments.board(server));
        assertNull(client.getPlayerScoreInfo(holder, existing));
    }
}
