package imsng.player_to_player.server;

import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.registry.ChunkRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DisconnectCleanupQueueTest {
    private final ChunkRegistry registry = new ChunkRegistry(null, null);
    private final GroupTable groups = new GroupTable();
    private final DisconnectCleanupBarrier barriers = new DisconnectCleanupBarrier();

    private UUID primary(int index) {
        UUID id = UUID.randomUUID();
        groups.createGroup(id);
        assertTrue(registry.tryClaim(key(index), id).granted());
        return id;
    }

    private static ChunkKey key(int index) {
        return new ChunkKey("minecraft:overworld", -3 * index, 0);
    }

    @Test
    void burstSharesFlushButNotWithDisconnectsAfterFlushStarted() throws Exception {
        var started = new CountDownLatch(1);
        var proceed = new CompletableFuture<Void>();
        var flushes = new AtomicInteger();
        var players = new ArrayList<UUID>();
        try (var queue = new DisconnectCleanupQueue(registry, groups, barriers, () -> {
            if (flushes.incrementAndGet() == 1) {
                started.countDown();
                proceed.orTimeout(10, TimeUnit.SECONDS).join();
            }
        })) {
            try {
                var first = primary(0);
                players.add(first);
                queue.prepare(first).run();
                assertTrue(started.await(5, TimeUnit.SECONDS));
                for (int i = 1; i <= 128; i++) {
                    UUID id = primary(i);
                    players.add(id);
                    queue.prepare(id).run();
                    // 只握手又断线，新的清理不得覆盖已经发布的冻结或插队。
                    queue.prepare(id).run();
                    assertTrue(registry.isExitFrozen(id));
                    assertEquals(id, registry.ownerOf(key(i)));
                    assertTrue(barriers.hasPending(id));
                    assertFalse(registry.tryClaim(key(i), id).granted());
                }
                assertEquals(1, flushes.get());
            } finally {
                proceed.complete(null);
            }
            CompletableFuture.runAsync(() -> players.forEach(barriers::await)).get(10, TimeUnit.SECONDS);
            assertEquals(2, flushes.get(), "刷写开始后才冻结的主端共享下一次刷写");
            for (int i = 0; i < players.size(); i++) {
                assertFalse(groups.exists(players.get(i)));
                assertFalse(registry.isExitFrozen(players.get(i)));
                assertNull(registry.ownerOf(key(i)));
            }
        }
    }

    @Test
    void queuedClaimCannotReacquireDuringReleaseNotification() throws Exception {
        UUID id = primary(0);
        var authority = groups.primaryAuthority(id);
        var granted = new CompletableFuture<Boolean>();
        // 释放通知在注册表锁外触发。把旧请求精确插在开放区块和清理线程返回之间。
        registry.setOwnershipChangeListener(previous ->
                granted.complete(registry.tryClaim(key(0), id, authority).granted()));
        try (var queue = new DisconnectCleanupQueue(registry, groups, barriers, () -> { })) {
            queue.prepare(id).run();
            assertFalse(granted.get(5, TimeUnit.SECONDS), "解除冻结前必须撤销旧组的排队授权");
        }
        assertNull(registry.ownerOf(key(0)));
        assertFalse(groups.exists(id));
    }

    @Test
    void failedFlushKeepsOwnershipAndMembershipUntilSuccessfulRetry() throws Exception {
        var failed = new CountDownLatch(1);
        var allowRetry = new CompletableFuture<Void>();
        var flushes = new AtomicInteger();
        UUID owner = primary(0);
        UUID member = UUID.randomUUID();
        groups.addSecondary(owner, member);
        try (var queue = new DisconnectCleanupQueue(registry, groups, barriers, () -> {
            if (flushes.incrementAndGet() == 1) {
                failed.countDown();
                throw new IllegalStateException("模拟一次刷盘失败");
            }
            allowRetry.orTimeout(5, TimeUnit.SECONDS).join();
        })) {
            queue.prepare(owner).run();
            try {
                assertTrue(failed.await(5, TimeUnit.SECONDS));
                assertEquals(owner, registry.ownerOf(key(0)));
                assertTrue(barriers.hasPending(owner));
                assertTrue(registry.isExitFrozen(owner));
            } finally {
                allowRetry.complete(null);
            }
            CompletableFuture.runAsync(() -> barriers.await(owner)).get(5, TimeUnit.SECONDS);
            assertEquals(2, flushes.get());
            assertEquals(Set.of(key(0)), registry.freezeOrRecoverForExit(
                    owner, Set.of(key(0)), Set.of(owner, member), true));
        }
    }

    @Test
    void secondaryOrUnassignedDisconnectNeedsNoWorldFlush() {
        var flushes = new AtomicInteger();
        var owner = primary(0);
        try (var queue = new DisconnectCleanupQueue(registry, groups, barriers, flushes::incrementAndGet)) {
            for (int i = 0; i < 128; i++) {
                UUID member = UUID.randomUUID();
                assertTrue(groups.addSecondary(owner, member));
                queue.prepare(member).run();
                assertNull(groups.groupOf(member));
                assertFalse(barriers.hasPending(member));
                queue.prepare(member).run();
            }
            assertEquals(Set.of(owner), groups.membersOf(owner));
            assertEquals(owner, registry.ownerOf(key(0)));
        }
        assertEquals(0, flushes.get());
    }
}
