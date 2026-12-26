package imsng.player_to_player.group;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 中心控制连接与游戏隧道可能按相反顺序断开。只有已完成 JOIN 的那条游戏连接才可
 * 暂时保留控制会话，等待中心确认主端确实失联。用户主动离开、切服或超时即撤销。
 * 此处不读 Minecraft 客户端类，网络回调和渲染线程都只做内存操作。
 */
public final class SecondaryRecoveryWindow<C> {
    private static final long GRACE = TimeUnit.SECONDS.toNanos(32);
    private final LongSupplier clock;
    private C control;
    private Object game;
    private UUID group;
    private boolean waiting;
    private long lostAt;

    public SecondaryRecoveryWindow(LongSupplier clock) { this.clock = clock; }

    public synchronized void joined(C control, Object game, UUID group) {
        this.control = control;
        this.game = game;
        this.group = group;
        waiting = false;
    }

    public synchronized boolean lost(Object closed) {
        if (closed == null || closed != game || control == null) return false;
        if (!waiting) {
            waiting = true;
            lostAt = clock.getAsLong();
        }
        return !expired();
    }

    public synchronized boolean eligible(C owner, UUID source) {
        return owner != null && owner == control && source != null && source.equals(group) && !expired();
    }

    public synchronized boolean waiting() { return waiting; }

    /** 返回待关闭的原控制会话；调用方按连接对象身份二次核验，不能关闭刚加入的新服务器。 */
    public synchronized C dismiss(boolean leftScreen) {
        if (!waiting || (!leftScreen && !expired())) return null;
        C previous = control;
        clear();
        return previous;
    }

    public synchronized void clear() {
        control = null;
        game = null;
        group = null;
        waiting = false;
    }

    private boolean expired() { return waiting && clock.getAsLong() - lostAt >= GRACE; }
}
