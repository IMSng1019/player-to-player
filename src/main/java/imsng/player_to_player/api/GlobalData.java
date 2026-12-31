package imsng.player_to_player.api;

import imsng.player_to_player.metadata.GlobalTransactions;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 多个独立计算服共享的模组数据。每个标识是一份可原子替换的 NBT 文档，例如同一公会的成员与余额。
 * 首次注册由模组在中心与计算端的公共初始化阶段进行。只在受管计算服主线程发起提交，
 * 等待结果必须使用异步回调，禁止在主线程上 join。快照随世界元数据订阅，可能短暂落后。
 *
 * <p>网络结果未知时，使用同一 operationId、旧版本号和相同目标值重试。CONFLICT 需要基于
 * 返回的新状态重算并使用新操作号。回执不包含其他命令、实体、文件或第三方数据库的事务。</p>
 */
public final class GlobalData {
    private GlobalData() { }

    /** 删除保留修订号，确保删除并重建后旧请求也不能覆盖新内容。空文档与没有文档含义不同。 */
    public record Snapshot(long revision, int schema, Optional<CompoundTag> value) {
        public Snapshot {
            if (revision < 0 || schema < 0) throw new IllegalArgumentException("全局数据版本无效");
            value = Objects.requireNonNull(value).map(CompoundTag::copy);
        }

        @Override public Optional<CompoundTag> value() { return value.map(CompoundTag::copy); }
    }

    /** 批量更新的一项，期望的是此文档自身修订号。Optional.empty() 表示删除并保留修订号。 */
    public record Update(long expectedRevision, Optional<CompoundTag> value) {
        public Update {
            if (expectedRevision < 0 || expectedRevision == Long.MAX_VALUE)
                throw new IllegalArgumentException("全局文档预期版本无效");
            value = Objects.requireNonNull(value).map(CompoundTag::copy);
        }

        @Override public Optional<CompoundTag> value() { return value.map(CompoundTag::copy); }
    }

    public enum Status { COMMITTED, REPLAYED, CONFLICT }

    /** 冲突时带回本次涉及的全部权威版本，便于在同一时点的快照上重算。 */
    public record BatchResult(Status status, Map<ResourceLocation, Snapshot> snapshots) {
        public BatchResult {
            Objects.requireNonNull(status);
            snapshots = Map.copyOf(snapshots);
        }
    }

    /** 重放返回原提交时的回执。读取最新值请使用 snapshot 或在冲突后使用该次返回的权威快照。 */
    public record Result(Status status, Snapshot snapshot) { }

    /**
     * 中心服上的纯校验函数。group 是中心核对的真实写入组，不能把传入的 NBT 当作玩家身份证明。
     * 可以检查余额守恒、字段类型、资源归属等，不可等待网络或在校验时产生副作用。
     */
    @FunctionalInterface
    public interface Validator {
        boolean allow(UUID group, Snapshot current, Optional<CompoundTag> replacement);
    }

    public static void register(ResourceLocation id, int schema, Validator validator) {
        GlobalTransactions.registerChannel(id, schema, validator);
    }

    public static Snapshot snapshot(MinecraftServer server, ResourceLocation id) {
        return GlobalTransactions.current(server, id);
    }

    /**
     * 供受管服主线程在每刻读取一组相关文档。下线、切换任期或暂停演算时返回空 Optional，
     * 调用方应留到下一刻重试。返回的 Map 中即使文档尚未创建也有对应的零修订号快照。
     * 读取成功不代表后续提交一定有效，写入时仍独立校验版本和组归属。
     */
    public static Optional<Map<ResourceLocation, Snapshot>> snapshotsIfReady(
            MinecraftServer server, Set<ResourceLocation> ids) {
        return GlobalTransactions.snapshotsIfReady(server, ids);
    }

    /**
     * 一次提交 1 至 16 份已注册文档。只要一份修订号冲突，整批不写。
     * 各通道校验依然生效。跨字段的业务约束应由同一份文档的校验器统一检查。
     */
    public static CompletableFuture<BatchResult> compareAndSetAll(MinecraftServer server, UUID operationId,
                                                                    Map<ResourceLocation, Update> updates) {
        return GlobalTransactions.submitAll(server, operationId, updates);
    }

    public static CompletableFuture<Result> compareAndSet(MinecraftServer server, ResourceLocation id,
                                                          long expected, UUID operationId,
                                                          Optional<CompoundTag> next) {
        return GlobalTransactions.submit(server, id, expected, operationId, next);
    }
}
