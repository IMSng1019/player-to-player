package imsng.player_to_player.group;

import imsng.player_to_player.mixin.EntityManagerAccess;
import imsng.player_to_player.mixin.LevelStateAccess;
import imsng.player_to_player.mixin.PoiManagerAccess;
import imsng.player_to_player.mixin.SectionStorageAccess;
import imsng.player_to_player.metadata.MetadataClient;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 1.20.4 地形、实体和兴趣点分别保存。网络和 WAL 在同一个区块 NBT 内携带三者，
 * 落到中心存档时仍写三个原版目录。没有扩展标签表示旧存档，扩展标签中的空列表示
 * 最后一只实体或最后一个工作站也已移除，不能再从上次缓存把它找回来。
 */
public final class ChunkState {
    public static final String KEY = "player_to_player:state";
    private static final String ENTITIES = "entities";
    private static final String POI = "poi";
    private static final String EVENTS = "events";

    private ChunkState() { }

    private static EntityColumnCache entityCache(ServerLevel level) {
        var manager = ((LevelStateAccess) level).player_to_player$entityManager();
        return (EntityColumnCache) ((EntityManagerAccess) manager).player_to_player$storage();
    }

    private static SectionStorageAccess poi(ServerLevel level) {
        return (SectionStorageAccess) level.getPoiManager();
    }

    public static CompoundTag snapshot(ServerLevel level, ChunkAccess chunk) {
        return snapshot(level, chunk, true);
    }

    /**
     * 失去原版票据的真实卸载。计划刻仍由原版逐列保存相对延迟，重载时由 unpack
     * 重新分配负序号。仅在冻结交权或制作可接管的检查点时保留连续模拟的内存状态。
     * 维度队列中的方块事件在原版卸载后仍然存在，两条路径都要交还给中心。
     */
    public static CompoundTag unloadSnapshot(ServerLevel level, ChunkAccess chunk) {
        return snapshot(level, chunk, false);
    }

    private static CompoundTag snapshot(ServerLevel level, ChunkAccess chunk, boolean continuous) {
        // 结构起点的 holder 也可能读到了 FULL 存档。包装类只转发部分方法，直接写它
        // 会丢失居住时间、方块实体位置及待后处理位置。解包不会把这列提升为活动区块。
        if (chunk instanceof ImposterProtoChunk imposter) chunk = imposter.getWrapped();
        if (chunk instanceof LevelChunk full && full.getLevel() != level) {
            throw new IllegalArgumentException("保存区块与所属世界不一致");
        }
        ChunkAccess current = chunk;
        CompoundTag terrain = GroupRuntime.isManagedLevel(level) && level.getServer().isSameThread()
                ? UniformSectionPacking.capture(() -> ChunkSerializer.write(level, current))
                : ChunkSerializer.write(level, current);
        return attach(level, current.getPos(), terrain, continuous);
    }

    /**
     * 1.20.4 的原版回调本来就持有这两个 ListTag。复用相同引用，等创建独立快照时
     * 才复制内容，避免给每一列都额外缓存一份完整 NBT。回调的生命周期由原版掌管。
     */
    private record DeferredPostLoad(LevelChunk.PostLoadProcessor original, ListTag blocks,
                                    ListTag legacyEntities, BitSet lights, CompoundTag timing)
            implements LevelChunk.PostLoadProcessor {
        @Override
        public void run(LevelChunk chunk) {
            // 纯光照列的原版回调为空。仍使用相同的 postLoad 生命周期释放区段位图。
            if (original != null) original.run(chunk);
            if (timing != null) RedstoneBlockEntities.restore(chunk, timing);
        }
    }

    public static LevelChunk.PostLoadProcessor retainPostLoad(LevelChunk.PostLoadProcessor original,
                                                              CompoundTag tag) {
        var blocks = tag.getList("block_entities", Tag.TAG_COMPOUND);
        var legacy = tag.getList("entities", Tag.TAG_COMPOUND);
        BitSet lights = tag.getBoolean("isLightOn") ? lightLayers(tag) : null;
        if (blocks.isEmpty() && legacy.isEmpty() && lights == null) return original;
        return new DeferredPostLoad(original, blocks, legacy, lights, RedstoneOrder.deferred(tag));
    }

    /** 未消费的旧版地形内嵌实体仍归原版 postLoad 处理，不能混入独立 entities 区域文件。 */
    public static void restorePostLoad(LevelChunk.PostLoadProcessor processor, CompoundTag tag) {
        if (!(processor instanceof DeferredPostLoad pending)) return;
        restoreDeferredList(tag, "block_entities", pending.blocks(), true);
        restoreDeferredList(tag, "entities", pending.legacyEntities(), false);
        if (pending.timing() != null) RedstoneOrder.retain(tag, pending.timing());
        if (pending.lights() != null && tag.getBoolean("isLightOn")) {
            // queueSectionData 异步排队，刚刚读到的光层有可能还无法从光照引擎取回。
            // 快照缺层时撤掉完成标记，由下次原版 LIGHT 阶段重算。绝不覆盖较新的光照。
            BitSet actual = lightLayers(tag);
            BitSet missing = (BitSet) pending.lights().clone();
            if (actual != null) missing.andNot(actual);
            if (!missing.isEmpty()) tag.remove("isLightOn");
        }
    }

    /** 按原版区段的有符号字节 Y 分配两个位，最多 64 字节，不持有任何亮度数组。 */
    private static BitSet lightLayers(CompoundTag terrain) {
        BitSet result = null;
        for (Tag raw : terrain.getList("sections", Tag.TAG_COMPOUND)) {
            var section = (CompoundTag) raw;
            boolean block = section.contains("BlockLight", Tag.TAG_BYTE_ARRAY);
            boolean sky = section.contains("SkyLight", Tag.TAG_BYTE_ARRAY);
            if (!block && !sky) continue;
            if (result == null) result = new BitSet();
            int index = (section.getByte("Y") - Byte.MIN_VALUE) * 2;
            if (block) result.set(index);
            if (sky) result.set(index + 1);
        }
        return result;
    }

    private static void restoreDeferredList(CompoundTag tag, String key, ListTag pending, boolean blocks) {
        if (pending.isEmpty()) return;
        var saved = tag.getList(key, Tag.TAG_COMPOUND);
        if (saved.isEmpty()) {
            tag.put(key, pending.copy());
            return;
        }
        // 原版一般只走上面的空表路径。若模组在 postLoad 之前已经写入部分记录，
        // 保留它们的最新内容，避免同一位置的箱子或同一 UUID 的实体被写两遍。
        var positions = new HashSet<BlockPos>();
        var identities = new HashSet<UUID>();
        for (Tag value : saved) {
            var entry = (CompoundTag) value;
            if (blocks) positions.add(blockEntityPosition(entry));
            else addIdentities(entry, identities);
        }
        for (Tag value : pending) {
            var entry = (CompoundTag) value;
            if (blocks ? positions.contains(blockEntityPosition(entry))
                    : entry.hasUUID("UUID") && identities.contains(entry.getUUID("UUID"))) continue;
            saved.add(entry.copy());
        }
    }

    // 方块实体存档用小写 x/y/z，和 NbtUtils.readBlockPos 的大写坐标不同。
    private static BlockPos blockEntityPosition(CompoundTag entry) {
        return new BlockPos(entry.getInt("x"), entry.getInt("y"), entry.getInt("z"));
    }

    /** 调用者传入独立的地形标签，避免将网络扩展写入 Worker 本地原版存档。 */
    public static CompoundTag attach(ServerLevel level, ChunkPos pos, CompoundTag terrain) {
        return attach(level, pos, terrain, true);
    }

    private static CompoundTag attach(ServerLevel level, ChunkPos pos, CompoundTag terrain, boolean continuous) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("只能在维度主线程捕获状态");
        CompoundTag state = columns(captureEntities(level, pos), capturePoi(level, pos));
        var events = new ListTag();
        var order = new ArrayList<Integer>();
        var timeline = RedstoneOrder.timeline(level);
        int ordinal = 0;
        for (BlockEventData event : ((LevelStateAccess) level).player_to_player$blockEvents()) {
            int rank = timeline.rank(event, ordinal++);
            if (!inside(pos, event.pos())) continue;
            order.add(rank);
            CompoundTag encoded = new CompoundTag();
            encoded.putLong("pos", event.pos().asLong());
            encoded.putString("block", BuiltInRegistries.BLOCK.getKey(event.block()).toString());
            encoded.putInt("a", event.paramA());
            encoded.putInt("b", event.paramB());
            events.add(encoded);
        }
        if (!events.isEmpty()) state.put(EVENTS, events);
        ChunkTickets.capture(level, pos, state);
        if (GroupRuntime.isManagedLevel(level)) IdleTicketClient.preserve(level, pos, state);
        ChunkDataRegistry.INSTANCE.save(level, pos, state);
        RedstoneOrder.attach(level, pos, terrain, state, order.stream().mapToInt(Integer::intValue).toArray(),
                continuous && IdleTicketClient.continues(level, pos));
        terrain.put(KEY, state);
        if (GroupRuntime.isManagedLevel(level)) {
            PendingLights.of(level).protect(pos, terrain);
            ChunkTimestamps.shift(terrain, MetadataClient.centerTimeOffset());
        }
        return terrain;
    }

    static CompoundTag columns(CompoundTag entities, CompoundTag poi) {
        CompoundTag state = new CompoundTag();
        state.putInt("version", 1);
        if (entities != null) state.put(ENTITIES, entities);
        if (poi != null) state.put(POI, poi);
        return state;
    }

    private static boolean inside(ChunkPos pos, BlockPos point) {
        return (point.getX() >> 4) == pos.x && (point.getZ() >> 4) == pos.z;
    }

    private static CompoundTag captureEntities(ServerLevel level, ChunkPos pos) {
        var manager = ((LevelStateAccess) level).player_to_player$entityManager();
        var sections = ((EntityManagerAccess) manager).player_to_player$sections();
        // 已经从 loadingInbox 加入世界的实体只认内存。否则还要合并尚未唤醒的列与世界生成
        // 产生的新实体；直接按 getAllEntities() 枚举会漏掉隐藏分区和未完成加载的实体。
        CompoundTag sleeping = manager.areEntitiesLoaded(pos.toLong())
                ? null : entityCache(level).player_to_player$column(pos.toLong());
        ListTag live = new ListTag();
        sections.getExistingSectionsInChunk(pos.toLong())
                .flatMap(section -> section.getEntities()).filter(Entity::shouldBeSaved)
                .forEach(entity -> {
                    CompoundTag tag = new CompoundTag();
                    // 与 EntityStorage 的写入条件一致。乘客跟随根载具，单玩家骑乘的载具跟随玩家。
                    if (entity.save(tag)) live.add(tag);
                });
        return mergeEntities(pos, live, sleeping);
    }

    static CompoundTag mergeEntities(ChunkPos pos, ListTag live, CompoundTag sleeping) {
        if (live.isEmpty()) return sleeping;
        if (sleeping != null) {
            var known = new HashSet<UUID>();
            for (Tag raw : live) addIdentities((CompoundTag) raw, known);
            var retained = EntityColumnIndex.filter(sleeping, id -> !known.contains(id));
            if (retained != null) live.addAll(retained.getList("Entities", Tag.TAG_COMPOUND));
        }
        CompoundTag column = NbtUtils.addCurrentDataVersion(new CompoundTag());
        column.putIntArray("Position", new int[]{pos.x, pos.z});
        column.put("Entities", live);
        return column;
    }

    private static void addIdentities(CompoundTag tag, HashSet<UUID> ids) {
        if (tag.hasUUID("UUID") && !ids.add(tag.getUUID("UUID"))) {
            throw new IllegalArgumentException("同一实体在一列内重复出现");
        }
        for (Tag child : tag.getList("Passengers", Tag.TAG_COMPOUND)) {
            addIdentities((CompoundTag) child, ids);
        }
    }

    private static CompoundTag capturePoi(ServerLevel level, ChunkPos pos) {
        // 直接调用 SectionStorage.writeColumn 会移除原版脏标记。只读遍历已驻留分区，
        // 用原版 PoiSection 编解码器保留 Valid、记录类型以及床位和工作站的剩余票数。
        var storage = poi(level).player_to_player$storage();
        CompoundTag sections = new CompoundTag();
        for (int y = level.getMinSection(); y < level.getMaxSection(); y++) {
            var value = storage.get(SectionPos.asLong(pos.x, y, pos.z));
            if (value == null || value.isEmpty()) continue;
            var ops = RegistryOps.create(NbtOps.INSTANCE, level.registryAccess());
            var encoded = PoiSection.codec(() -> {}).encodeStart(ops, value.get());
            sections.put(Integer.toString(y), encoded.result().orElseThrow(
                    () -> new IllegalStateException("无法序列化兴趣点 " + pos)));
        }
        if (sections.isEmpty()) return null;
        CompoundTag column = NbtUtils.addCurrentDataVersion(new CompoundTag());
        column.put("Sections", sections);
        return column;
    }

    /** 校验发生在覆盖本地状态之前。错误的列、未知的格式不能降级成空列。 */
    public static void validate(ChunkPos pos, CompoundTag terrain) {
        if (!terrain.contains(KEY)) return;
        CompoundTag state = terrain.getCompound(KEY);
        if (state.getInt("version") != 1) throw new IllegalArgumentException("未知区块附属状态版本");
        ChunkDataRegistry.validate(state);
        RedstoneOrder.validate(pos, terrain, state);
        ChunkTickets.read(pos, state);
        if (state.contains(ENTITIES)) {
            CompoundTag column = state.getCompound(ENTITIES);
            int[] coords = column.getIntArray("Position");
            if (coords.length != 2 || coords[0] != pos.x || coords[1] != pos.z) {
                throw new IllegalArgumentException("实体列坐标与地形不一致");
            }
            var ids = new HashSet<UUID>();
            for (Tag raw : list(column, "Entities")) {
                CompoundTag root = (CompoundTag) raw;
                // 只有根实体按区块存储。骑乘者可能实际坐在相邻块，必须跟随载具整棵恢复。
                ListTag xyz = root.getList("Pos", Tag.TAG_DOUBLE);
                if (xyz.size() != 3 || !Double.isFinite(xyz.getDouble(1))
                        || Math.floor(xyz.getDouble(0) / 16.0) != pos.x
                        || Math.floor(xyz.getDouble(2) / 16.0) != pos.z
                        || ResourceLocation.tryParse(root.getString("id")) == null) {
                    throw new IllegalArgumentException("根实体位置或类型与区块不符");
                }
                addIdentities(root, ids);
            }
        }
        if (state.contains(POI)) {
            CompoundTag column = state.getCompound(POI);
            if (!column.contains("Sections", Tag.TAG_COMPOUND)) throw new IllegalArgumentException("兴趣点列缺失");
            var sections = column.getCompound("Sections");
            for (String y : sections.getAllKeys()) {
                int section = Integer.parseInt(y);
                for (Tag raw : list(sections.getCompound(y), "Records")) {
                    int[] coords = ((CompoundTag) raw).getIntArray("pos");
                    if (coords.length != 3 || (coords[0] >> 4) != pos.x
                            || (coords[1] >> 4) != section || (coords[2] >> 4) != pos.z) {
                        throw new IllegalArgumentException("兴趣点超出所属分区");
                    }
                }
            }
        }
        if (state.contains(EVENTS)) for (Tag raw : list(state, EVENTS)) {
            CompoundTag event = (CompoundTag) raw;
            if (!event.contains("pos", Tag.TAG_LONG) || !inside(pos, BlockPos.of(event.getLong("pos")))
                    || ResourceLocation.tryParse(event.getString("block")) == null
                    || !event.contains("a", Tag.TAG_INT) || !event.contains("b", Tag.TAG_INT)) {
                throw new IllegalArgumentException("方块事件字段不完整或超出区块");
            }
        }
    }

    private static ListTag list(CompoundTag tag, String key) {
        if (!(tag.get(key) instanceof ListTag list)
                || (!list.isEmpty() && list.getElementType() != Tag.TAG_COMPOUND)) {
            throw new IllegalArgumentException("无效区块列表 " + key);
        }
        return list;
    }

    /** 由 ChunkMap 的主线程执行器调用，在原版扫描兴趣点和加载实体之前安装本次授权的列。 */
    public static void install(ServerLevel level, ChunkPos pos, Optional<CompoundTag> terrain) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("只能在维度主线程安装状态");
        terrain.ifPresent(tag -> validate(pos, tag));
        if (GroupRuntime.isManagedLevel(level)) {
            terrain.ifPresent(tag -> ChunkTimestamps.shift(tag, -MetadataClient.centerTimeOffset()));
        }
        CompoundTag state = terrain.map(tag -> tag.getCompound(KEY)).orElseGet(CompoundTag::new);
        var pending = new ArrayList<BlockEventData>();
        for (Tag raw : state.getList(EVENTS, Tag.TAG_COMPOUND)) {
            CompoundTag tag = (CompoundTag) raw;
            var block = BuiltInRegistries.BLOCK.getOptional(new ResourceLocation(tag.getString("block")))
                    .orElseThrow(() -> new IllegalStateException("方块事件引用未安装的方块"));
            pending.add(new BlockEventData(BlockPos.of(tag.getLong("pos")), block,
                    tag.getInt("a"), tag.getInt("b")));
        }

        var access = poi(level);
        ((PoiManagerAccess) level.getPoiManager()).player_to_player$validated().remove(pos.toLong());
        var previous = new ArrayList<Long>();
        for (int y = level.getMinSection(); y < level.getMaxSection(); y++) {
            long section = SectionPos.asLong(pos.x, y, pos.z);
            var old = access.player_to_player$storage().get(section);
            if (old != null && old.isPresent()) previous.add(section);
            access.player_to_player$dirty().remove(section);
        }
        access.player_to_player$readColumn(pos, RegistryOps.create(NbtOps.INSTANCE, level.registryAccess()),
                state.get(POI));
        // readColumn 只为非空分区触发回调。旧村庄变成空列也要撤掉原有的距离源。
        previous.forEach(access::player_to_player$refreshDistance);
        entityCache(level).player_to_player$install(pos.toLong(), (CompoundTag) state.get(ENTITIES),
                terrain.map(tag -> tag.getLong("LastUpdate")).orElse(0L));
        var events = ((LevelStateAccess) level).player_to_player$blockEvents();
        RedstoneOrder.install(level, pos, terrain.orElse(null), state, events, pending);
        if (GroupRuntime.isManagedLevel(level)) IdleTicketClient.install(level, pos, state);
        ChunkDataRegistry.INSTANCE.load(level, pos, state);
        terrain.ifPresent(tag -> tag.remove(KEY));
    }

    /** 原版解码失败时列从未交给 holder，不能留下可被后续 tick 读取的缓存与方块事件。 */
    public static void discardFailedInstall(ServerLevel level, ChunkPos pos) {
        forget(level, pos.toLong());
        ((LevelStateAccess) level).player_to_player$blockEvents().removeIf(event -> inside(pos, event.pos()));
        var access = poi(level);
        ((PoiManagerAccess) level.getPoiManager()).player_to_player$validated().remove(pos.toLong());
        for (int y = level.getMinSection(); y < level.getMaxSection(); y++) {
            long section = SectionPos.asLong(pos.x, y, pos.z);
            access.player_to_player$dirty().remove(section);
            if (access.player_to_player$storage().remove(section) != null) {
                access.player_to_player$refreshDistance(section);
            }
        }
    }

    public static void forget(ServerLevel level, long key) {
        RedstoneOrder.forget(level, key);
        ChunkDataRegistry.INSTANCE.forget(level, key);
        entityCache(level).player_to_player$forget(key);
        if (GroupRuntime.isManagedLevel(level)) IdleTicketClient.forget(level, key);
    }

    /** 旧版 WAL 或原版世界没有扩展标签，第一次下发时从同一维度的两条 I/O 队列补齐。 */
    public static CompletableFuture<Optional<CompoundTag>> readColumns(
            ServerLevel level, ChunkPos pos, Optional<CompoundTag> terrain) {
        if (terrain.isEmpty() || terrain.get().contains(KEY)) return CompletableFuture.completedFuture(terrain);
        return entityCache(level).player_to_player$entityWorker().loadAsync(pos)
                .thenCombine(poi(level).player_to_player$worker().loadAsync(pos), (entities, interests) -> {
                    var tag = terrain.get().copy();
                    tag.put(KEY, columns(entities.orElse(null), interests.orElse(null)));
                    validate(pos, tag);
                    return Optional.of(tag);
                });
    }

    /** 从新提交的 WAL 生成原版可单独打开的 region、poi 和 entities 三份文件。 */
    public static void writeColumns(ServerLevel level, ChunkPos pos, CompoundTag terrain) {
        if (!terrain.contains(KEY)) return;
        CompoundTag state = terrain.getCompound(KEY);
        CompletableFuture.allOf(
                entityCache(level).player_to_player$entityWorker().store(pos, (CompoundTag) state.get(ENTITIES)),
                poi(level).player_to_player$worker().store(pos, (CompoundTag) state.get(POI))
        ).whenComplete((ignored, failure) -> {
            if (failure != null) org.slf4j.LoggerFactory.getLogger(ChunkState.class)
                    .error("实体或兴趣点写入失败，保留中心日志供恢复 {}", pos, failure);
        });
        terrain.remove(KEY);
    }

    /** 只在原有的阻塞刷盘路径中调用。常规上行继续依赖 WAL 与三个原版异步队列。 */
    public static void flush(ServerLevel level) {
        CompletableFuture.allOf(
                entityCache(level).player_to_player$entityWorker().synchronize(true),
                poi(level).player_to_player$worker().synchronize(true)).join();
    }
}
