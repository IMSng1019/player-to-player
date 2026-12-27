package imsng.player_to_player.group;

import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 1.20.4 在 pack 中也会为单值区段创建完整索引数组并重建哈希调色板。
 * 单值区段的原版保存格式只有一项 palette，没有 data。这里只优化这一种表示。
 * 不缓存区段和世界对象，不根据空气计数、脏标记或上次快照推断当前内容。
 */
public final class UniformSectionPacking {
    private static final ThreadLocal<Boolean> CAPTURING = new ThreadLocal<>();

    private UniformSectionPacking() { }

    /** 仅限计算服主线程创建独立快照或交权停服后保存原维度。普通存盘和网络封包不改变。 */
    static <R> R capture(Supplier<R> writer) {
        if (CAPTURING.get() != null) return writer.get();
        CAPTURING.set(Boolean.TRUE);
        try {
            return writer.get();
        } finally {
            CAPTURING.remove();
        }
    }

    /** 返回 null 表示必须走原实现，包含自定义容器、不同策略、多个值和不能证明大小的情形。 */
    public static <T> PalettedContainerRO.PackedData<T> tryPack(PalettedContainerRO<T> input,
                                                                PalettedContainer.Strategy strategy) {
        if (CAPTURING.get() == null || input.getClass() != PalettedContainer.class
                || (strategy != PalettedContainer.Strategy.SECTION_STATES
                && strategy != PalettedContainer.Strategy.SECTION_BIOMES)) return null;

        PalettedContainer<T> section = (PalettedContainer<T>) input;
        // 沿用原版 pack 的并发检测范围。混合区段在 release 之后再正常调用原版 pack。
        section.acquire();
        try {
            T first = section.get(0, 0, 0);
            // 调色板按对象身份索引。存在其他值时不能直接数所有格子，交给原版一次打包即可。
            if (first == null || section.maybeHas(value -> value != first)) return null;
            // 不能只信 maybeHas。原版 count 对单值调色板有常数时间分支，
            // 还需要验证唯一条目、对象身份和完整体积（方块 4096，生物群系 64）。
            var proof = new Proof<>(first, strategy.size());
            section.count(proof);
            if (!proof.complete || proof.invalid) return null;
            return new PalettedContainerRO.PackedData<>(List.of(first), Optional.empty());
        } finally {
            section.release();
        }
    }

    private static final class Proof<T> implements PalettedContainer.CountConsumer<T> {
        private final T expected;
        private final int volume;
        private boolean complete;
        private boolean invalid;

        private Proof(T expected, int volume) {
            this.expected = expected;
            this.volume = volume;
        }

        @Override public void accept(T value, int count) {
            if (complete || value != expected || count != volume) invalid = true;
            complete = true;
        }
    }
}
