package imsng.player_to_player.group;

import java.util.ArrayDeque;
import java.util.Objects;

/**
 * 分离、换主所用的控制连接比一次 Minecraft 游戏连接活得更久。1.20.4 在关闭旧世界时
 * 会清空主线程待办，还会在清理资源包和切换画面时重入任务循环。不能把唯一一份角色通知
 * 交给这个循环，也不能在 prepareSplit 还没返回时用掉收到的角色。
 *
 * <p>网络线程按接收顺序投递，原版主线程任务只负责唤醒。正常客户端刻也会检查。
 * 仅由渲染线程调用 drain，所有游戏和网络回调都在锁外执行，断线不能与关服相互等待。
 * 连接按对象身份比较，即使重入同一地址也不共享任务。</p>
 */
public final class HandoffInbox<T> {
    public enum Offer { WAKE, QUEUED, STALE, FULL }
    // 只收少量控制事件，不缓存区块和世界快照。队列异常积压时由调用方中止这条控制连接。
    static final int LIMIT = 32;
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    private T connection;
    private boolean closed;
    private boolean draining;

    /** 与控制连接同时发布或撤销。游戏 JOIN 和普通分离本身不会清除同一控制会话。 */
    public synchronized void bind(T owner) {
        pending.clear();
        connection = owner;
        closed = false;
    }

    public synchronized Offer offer(T owner, Runnable action) {
        if (owner == null || owner != connection || closed) return Offer.STALE;
        if (pending.size() >= LIMIT) return Offer.FULL;
        boolean wake = pending.isEmpty() && !draining;
        pending.addLast(Objects.requireNonNull(action));
        return wake ? Offer.WAKE : Offer.QUEUED;
    }

    /** 断线通知有独立的终止语义。它取代尚未执行的切换指令，不受正常队列上限影响。 */
    public synchronized boolean disconnected(T owner, Runnable action) {
        if (owner == null || owner != connection || closed) return false;
        closed = true;
        pending.clear();
        pending.addLast(Objects.requireNonNull(action));
        return true;
    }

    public void drain() {
        T owner;
        synchronized (this) {
            if (draining || pending.isEmpty()) return;
            draining = true;
            owner = connection;
        }
        try {
            for (int i = 0; i < LIMIT; i++) {
                Runnable next;
                synchronized (this) {
                    if (connection != owner) return;
                    next = pending.pollFirst();
                    if (next == null) return;
                }
                next.run();
            }
        } finally {
            synchronized (this) { draining = false; }
        }
    }
}
