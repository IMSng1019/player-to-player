package imsng.player_to_player.group;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 只在旧服已交还写权、原版停服保存指定维度时使用。原版地形与实体各有独立 IOWorker。
 * 地形的 synchronize(true) 在原位置立即提交，仅将主线程等待这个 future 的位置移至该维度
 * 返回前，使实体存档与地形的磁盘刷新重叠。所有世界读取、卸载和回调仍在原线程完成。
 */
public final class RetiredFlush implements AutoCloseable {
    private static final ThreadLocal<RetiredFlush> ACTIVE = new ThreadLocal<>();
    private final Object storage;
    private final RetiredFlush parent;
    private final boolean allowOverlap;
    private int serialized;
    private boolean terrain;
    private Runnable waitForTerrain;

    private RetiredFlush(Object storage, boolean allowOverlap) {
        this.storage = storage;
        this.allowOverlap = allowOverlap;
        parent = ACTIVE.get();
        ACTIVE.set(this);
    }

    /** 只在正式退休分支创建。资源关闭语义确保实体保存抛出时也等待地形，保留附加异常。 */
    public static void dimension(Object storage, Runnable save) {
        try (var scope = new RetiredFlush(storage, true)) { save.run(); }
    }

    /**
     * 原版停服先从存储移除关闭票据，在最后一次区块维护中卸载并保存部分列。
     * 这一阶段只标记编码的作用域，所有刷新在原位置完成。返回实际调用原版写入器的列数。
     */
    public static int drain(Object storage, Runnable unload) {
        try (var scope = new RetiredFlush(storage, false)) {
            unload.run();
            return scope.serialized;
        }
    }

    /**
     * 只让已停算且交权的维度使用单值区段优化。作用域由原版同步保存建立，
     * 不跨线程传播，也不接管其他 ChunkMap。原版 write 及其所有后续步骤仍执行一次。
     */
    public static <R> R serialize(Object storage, Supplier<R> write) {
        var scope = ACTIVE.get();
        if (scope == null || scope.storage != storage) return write.get();
        R written = UniformSectionPacking.capture(write);
        scope.serialized++;
        return written;
    }

    /** 只标记 ChunkMap.saveAllChunks 最后一次原版强制刷盘，其他入口仍同步等待。 */
    public static void terrain(Object storage, Runnable flush) {
        var scope = ACTIVE.get();
        if (scope == null || !scope.allowOverlap || scope.storage != storage || scope.terrain) {
            flush.run();
            return;
        }
        scope.terrain = true;
        try { flush.run(); }
        finally { scope.terrain = false; }
    }

    /** 不替换真实 future，不伪造 ACK。已完成的结果和已经失败的异常都在原调用点直接处理。 */
    public static boolean defer(Object storage, CompletableFuture<?> pending, Runnable join) {
        var scope = ACTIVE.get();
        if (scope == null || !scope.terrain || scope.storage != storage
                || scope.waitForTerrain != null || pending.isDone()) return false;
        scope.waitForTerrain = join;
        return true;
    }

    @Override public void close() {
        try {
            if (waitForTerrain != null) waitForTerrain.run();
        } finally {
            if (parent == null) ACTIVE.remove();
            else ACTIVE.set(parent);
        }
    }
}
