package imsng.player_to_player.util;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.AccessDeniedException;
import java.util.concurrent.TimeUnit;

/**
 * Windows 上即使读者不写文件，短时持有不共享删除的句柄也会导致重命名被拒绝。
 * 仅给后台安装任务使用。调用方必须能重新确认源和目标仍然允许移动。不会修改权限、
 * 删除目标、把移动降级成复制，也不对磁盘故障等其他 IOException 进行重试。
 */
public final class FileMoveRetry {
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(2);
    private static final long DELAY = TimeUnit.MILLISECONDS.toNanos(50);

    @FunctionalInterface public interface Move { void run() throws IOException; }
    @FunctionalInterface public interface Check { boolean unchanged() throws IOException; }

    private FileMoveRetry() { }

    public static void run(Move move, Check check) throws IOException {
        long deadline = System.nanoTime() + WINDOW;
        while (true) {
            try {
                move.run();
                return;
            } catch (AccessDeniedException denied) {
                if (!System.getProperty("os.name", "").startsWith("Windows") || !check.unchanged()) throw denied;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw denied;
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(DELAY, remaining));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    var failure = new InterruptedIOException("等待安装路径解除短暂占用时被中断");
                    failure.initCause(interrupted);
                    failure.addSuppressed(denied);
                    throw failure;
                }
                // 等待期间可以发生取消、换服或外部替换。第一次检查不能代替临近重试的核对。
                if (System.nanoTime() >= deadline || !check.unchanged()) throw denied;
            }
        }
    }
}
