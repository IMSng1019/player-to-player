package imsng.player_to_player.server;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * 只处理中心提交后的游戏连接。调用方持有 MergeCoordinator 的锁，并且已经核对了事务、
 * 参与者原连接和当前控制连接。这里不改变写权，不决定预同步是否成功，也不授予游戏权限。
 *
 * <p>旧主关服只会影响还连在它身上的副端。副端已经主动断开后，旧服就能保存并关闭，
 * 同时让副端继续在新服完成原版握手。下一次迁移则仍需等旧主及所有在线副端完成落地。
 * 两个集合不能共用，尤其要覆盖旧主比某个慢副端更早完成登录的情况。</p>
 */
final class MergeRedirects {
    enum Step { WAIT, RELEASE_SOURCE, COMPLETE, INCOMPLETE }

    private final UUID source;
    private final Set<UUID> leaving;
    private final Set<UUID> landing;
    private boolean released;
    private boolean sourceLanded;

    MergeRedirects(UUID source, Set<UUID> moving) {
        this.source = source;
        leaving = new HashSet<>(moving);
        leaving.remove(source);
        landing = new HashSet<>(leaving);
    }

    /** 只有本次名单中的本人可以确认自己。旧客户端只发最终回执，也足以证明已经离开旧服。 */
    boolean report(UUID member, String phase, boolean success) {
        if (!success) return false;
        if ("source_left".equals(phase)) return leaving.remove(member);
        if (!"redirected".equals(phase)) return false;
        if (source.equals(member)) {
            if (!released || sourceLanded) return false;
            sourceLanded = true;
            return true;
        }
        if (!landing.remove(member)) return false;
        leaving.remove(member);
        return true;
    }

    /** 断开的控制连接不再参与这次重定向。重新登录也不能借用其旧成员身份代发回执。 */
    void discardFollower(UUID member) {
        leaving.remove(member);
        landing.remove(member);
    }

    int pendingFollowers() { return landing.size(); }
    boolean released() { return released; }

    /** 延续两个有界等待阶段。第一次超时仍允许已交权旧主收尾，第二次超时只结束等待。 */
    Step next(boolean sourceOnline, boolean forced) {
        if (sourceLanded && landing.isEmpty()) return Step.COMPLETE;
        if (!forced && !leaving.isEmpty()) return Step.WAIT;
        if (!released && sourceOnline) {
            released = true;
            return Step.RELEASE_SOURCE;
        }
        if (forced || !sourceOnline && landing.isEmpty()) return Step.INCOMPLETE;
        return Step.WAIT;
    }
}
