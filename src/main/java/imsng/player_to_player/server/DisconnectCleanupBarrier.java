package imsng.player_to_player.server;

import imsng.player_to_player.group.ExitManifest;
import imsng.player_to_player.registry.ChunkRegistry;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 同一客户端旧连接清理与新会话操作之间的生命周期屏障。
 *
 * <p>断连处理在 HELLO 会话锁内发布 future；EXIT_BEGIN/ROLE_REQUEST 在读取组表和
 * ownership 前调用 {@link #await(UUID)}。重叠清理使用 allOf 合并，后发布的 future
 * 不能覆盖仍在释放 ownership 的旧任务。</p>
 */
final class DisconnectCleanupBarrier {

    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> pending =
            new ConcurrentHashMap<>();

    // 断主时先短暂保留唯一写者的冻结。只有真实的 EXIT_BEGIN 且两份清单都吻合，才可以
    // 把这次冻结交给正常退出事务。HELLO 本身不延长等待，也不解冻或重新分配任何区块。
    private record ExitWindow(Set<UUID> members, CompletableFuture<Boolean> decision) { }
    private final ConcurrentHashMap<UUID, ExitWindow> windows = new ConcurrentHashMap<>();

    CompletableFuture<Boolean> openExitWindow(UUID primary, Set<UUID> members) {
        var window = new ExitWindow(Set.copyOf(members), new CompletableFuture<>());
        if (windows.putIfAbsent(primary, window) != null) throw new IllegalStateException("断主交接窗口重复");
        window.decision().whenComplete((ignored, error) -> windows.remove(primary, window));
        return window.decision();
    }

    /**
     * 只在已校验当前连接的 BEGIN 处理线程调用。完成 decision 和定时关闭之间只有一个赢家。
     * 逾期时继续等原清理和接替决议，之后由注册表核对孤儿凭证，不恢复已撤销的旧写权。
     */
    boolean awaitForExit(ExitManifest request, GroupTable groups, ChunkRegistry registry) {
        UUID primary = request.clientId();
        var window = windows.get(primary);
        var connection = HelloHandler.connectionOf(primary);
        boolean retained = window != null && connection != null && connection.isOpen() && connection.isExitOnly()
                && primary.equals(request.groupId()) && primary.equals(groups.primaryOf(primary))
                && registry.isExitFrozen(primary) && window.members().equals(request.playerIds())
                && window.members().equals(groups.membersOf(primary))
                && request.chunks().equals(Set.copyOf(registry.claimsOf(primary)))
                && window.decision().complete(true);
        await(primary);
        return retained;
    }

    /** 发布一次清理；返回值会在全部先行清理和本次清理完成后自动移除。 */
    CompletableFuture<Void> publish(UUID clientId, CompletableFuture<Void> cleanup) {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(cleanup, "cleanup");
        CompletableFuture<Void> tracked = pending.compute(clientId,
                (ignored, previous) -> previous == null
                        ? cleanup : CompletableFuture.allOf(previous, cleanup));
        tracked.whenComplete((ignored, failure) -> pending.remove(clientId, tracked));
        return tracked;
    }

    /** 等待调用时已经发布以及等待期间串接进来的全部清理。 */
    void await(UUID clientId) {
        if (clientId == null) {
            return;
        }
        while (true) {
            CompletableFuture<Void> cleanup = pending.get(clientId);
            if (cleanup == null) {
                return;
            }
            cleanup.join();
            pending.remove(clientId, cleanup);
        }
    }

    boolean hasPending(UUID clientId) {
        return clientId != null && pending.containsKey(clientId);
    }
}
