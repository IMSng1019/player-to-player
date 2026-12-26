package imsng.player_to_player.metadata;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.MobCategory;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 按维度、原版自然生成类别分摊上限。所有数字为绝对上限，不是下次最多可以额外新增多少。
 * 已生成的实体不会因为上限变小被删除。尚未消费的名额保留到原组交还，防止不同组重复支出。
 */
final class SpawnLedger {
    static final long LEASE_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final long STALE_NANOS = TimeUnit.SECONDS.toNanos(4);
    private static final int MAX_DIMENSIONS = 256;
    private static final int MAX_COUNT = 4_194_304;
    private static final MobCategory[] CATEGORIES = MobCategory.values();
    private static final Sample EMPTY = new Sample(0, Map.of());
    private record Sampled(long time, Map<String, Sample> levels, Grant issued) { }
    private final Map<UUID, Sampled> entries = new HashMap<>();
    private long term;
    private Set<UUID> topology = Set.of();

    record Sample(int chunks, Map<MobCategory, Integer> mobs) {
        Sample {
            if (chunks < 0 || chunks > MAX_COUNT) throw new IllegalArgumentException("生成区块数异常");
            var copy = new EnumMap<MobCategory, Integer>(MobCategory.class);
            mobs.forEach((category, count) -> {
                if (count < 0 || count > MAX_COUNT) throw new IllegalArgumentException("实体计数异常");
                if (count > 0 && category != MobCategory.MISC) copy.put(category, count);
            });
            mobs = Map.copyOf(copy);
        }
        int get(MobCategory category) { return mobs.getOrDefault(category, 0); }
    }

    record Grant(boolean coordinated, Map<String, Sample> levels) {
        static final Grant WAIT = new Grant(true, Map.of());
        static final Grant VANILLA = new Grant(false, Map.of());
        Grant { levels = Map.copyOf(levels); }
        int limit(String dimension, MobCategory category) { return levels.getOrDefault(dimension, EMPTY).get(category); }
        boolean allows(String dimension, MobCategory category, int count) {
            return !coordinated || category == MobCategory.MISC || count < limit(dimension, category);
        }
        CompoundTag encode() {
            CompoundTag tag = new CompoundTag();
            tag.putBoolean("coordinated", coordinated);
            tag.put("dimensions", write(levels));
            return tag;
        }
        static Grant decode(CompoundTag tag) {
            if (!tag.contains("coordinated", Tag.TAG_BYTE) || !tag.contains("dimensions", Tag.TAG_COMPOUND))
                throw new IllegalArgumentException("缺少自然生成授权字段");
            return new Grant(tag.getBoolean("coordinated"), read(tag.getCompound("dimensions")));
        }
    }

    static int localLimit(int chunks, MobCategory category) {
        // 与目标版本 SpawnState 一样，按 17 × 17 的生成范围取整。
        return (int) ((long) chunks * Math.max(0, category.getMaxInstancesPerChunk()) / 289);
    }

    /**
     * 只在中心主线程执行。收到新样本代表该组已停止使用上份额度。每次换任期或拓扑变化均
     * 要求全员上报一次，包含尚无生成区块的组。控制延迟不能让同一名额发放给两个组。
     */
    Grant allocate(UUID group, Set<UUID> active, long epoch, long now, Map<String, Sample> levels) {
        if (!active.contains(group)) throw new IllegalArgumentException("上报组已经离开");
        if (epoch < term) return Grant.WAIT;
        if (epoch != term || !active.equals(topology)) {
            entries.clear();
            topology = Set.copyOf(active);
            term = epoch;
        }
        if (active.size() == 1) return Grant.VANILLA;
        entries.put(group, new Sampled(now, Map.copyOf(levels), Grant.WAIT));
        if (entries.size() != active.size()) return Grant.WAIT;
        for (var other : entries.values()) if (now - other.time() > STALE_NANOS) return Grant.WAIT;

        Map<String, Sample> result = new HashMap<>();
        for (var level : levels.entrySet()) {
            String dim = level.getKey();
            Sample local = level.getValue();
            var caps = new EnumMap<MobCategory, Integer>(MobCategory.class);
            for (var category : CATEGORIES) {
                int maximum = category.getMaxInstancesPerChunk();
                if (maximum <= 0) continue;
                long chunks = 0, living = 0, reservedElsewhere = 0, demand = 0;
                for (var entry : entries.entrySet()) {
                    Sampled row = entry.getValue();
                    Sample sample = row.levels().getOrDefault(dim, EMPTY);
                    int known = sample.get(category);
                    chunks += sample.chunks();
                    living += known;
                    demand += Math.max(0, localLimit(sample.chunks(), category) - known);
                    if (!entry.getKey().equals(group))
                        reservedElsewhere += Math.max(known, row.issued().limit(dim, category));
                }
                long total = chunks * maximum / 289;
                int localCap = localLimit(local.chunks(), category);
                int localCount = local.get(category);
                int missing = Math.max(0, localCap - localCount);
                // 按各组距原版上限的差额分配。向上取整后再以实际剩余名额封顶，
                // 这样只剩一个名额时仍有组能生成，且总分配量不超预算。
                long spare = Math.min(demand, Math.max(0, total - living));
                long share = demand == 0 ? 0 : (spare * missing + demand - 1) / demand;
                long limit = Math.min(localCap, Math.min(localCount + share, total - reservedElsewhere));
                caps.put(category, (int) Math.max(0, limit));
            }
            result.put(dim, new Sample(local.chunks(), caps));
        }
        var issued = new Grant(true, result);
        entries.put(group, new Sampled(now, Map.copyOf(levels), issued));
        return issued;
    }

    /** 只传汇总数字，不把实体列表或玩家坐标复制到中心。 */
    static CompoundTag write(Map<String, Sample> samples) {
        if (samples.size() > MAX_DIMENSIONS) throw new IllegalArgumentException("自然生成维度过多");
        var tag = new CompoundTag();
        samples.forEach((dimension, sample) -> {
            var row = new CompoundTag();
            row.putInt("chunks", sample.chunks());
            sample.mobs().forEach((kind, count) -> row.putInt(kind.name(), count));
            tag.put(dimension, row);
        });
        return tag;
    }

    static Map<String, Sample> read(CompoundTag tag) {
        if (tag.size() > MAX_DIMENSIONS) throw new IllegalArgumentException("自然生成维度过多");
        var result = new HashMap<String, Sample>();
        for (var dim : tag.getAllKeys()) {
            if (dim.length() > 256 || !dim.equals(new ResourceLocation(dim).toString()))
                throw new IllegalArgumentException("自然生成维度非法");
            var row = tag.getCompound(dim);
            if (!row.contains("chunks", Tag.TAG_INT)) throw new IllegalArgumentException("缺少自然生成区块数");
            var counts = new EnumMap<MobCategory, Integer>(MobCategory.class);
            for (var key : row.getAllKeys()) {
                if ("chunks".equals(key)) continue;
                if (!row.contains(key, Tag.TAG_INT)) throw new IllegalArgumentException("自然生成计数类型错误");
                counts.put(MobCategory.valueOf(key), row.getInt(key));
            }
            result.put(dim, new Sample(row.getInt("chunks"), counts));
        }
        return Map.copyOf(result);
    }
}
