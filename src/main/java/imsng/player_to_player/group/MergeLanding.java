package imsng.player_to_player.group;

/**
 * 一次已提交合并的登录确认。每个事务独占一份，只有渲染线程访问。
 * 预建隧道监听成功时旧世界可能还可见，必须见到同一端口的新 JOIN 和目标地形。
 */
public final class MergeLanding {
    private int port;
    private boolean joined;

    private boolean started;
    private long firstAttempt;

    public void listen(int port) {
        listen(port, System.nanoTime());
    }

    void listen(int port, long now) {
        if (!started) {
            started = true;
            firstAttempt = now;
        }
        if (port <= 0) throw new IllegalArgumentException("目标端口无效");
        this.port = port;
        joined = false;
    }

    public void joined(int port) {
        if (this.port == port && port > 0) joined = true;
    }

    public boolean confirm(int port, boolean terrainReady) {
        if (!joined || this.port != port || !terrainReady) return false;
        this.port = 0;
        joined = false;
        return true;
    }

    public void cancel() {
        port = 0;
        joined = false;
    }

    /** 失败和重试共用一个时限，在中心回收该阶段之前清理本地接管状态。 */
    public boolean expired(long now) {
        return started && now - firstAttempt >= java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
    }

    public boolean pending() { return port > 0; }
}
