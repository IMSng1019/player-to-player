package imsng.player_to_player.metadata;

/** 在 Loom 的独立服务端中编译加载，通过公开存储 API 操作和采样，计算服与中心使用同一份测试模组。 */
final class SavedDataProbe {
    private SavedDataProbe() { }

    static final String SOURCE = """
            package metadatafixture;

            import com.google.gson.JsonObject;
            import com.mojang.serialization.Codec;
            import net.fabricmc.api.ModInitializer;
            import net.fabricmc.fabric.api.attachment.v1.*;
            import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
            import net.fabricmc.loader.api.FabricLoader;
            import net.minecraft.nbt.CompoundTag;
            import net.minecraft.resources.ResourceLocation;
            import net.minecraft.server.MinecraftServer;
            import net.minecraft.server.level.ServerLevel;
            import net.minecraft.world.level.Level;
            import net.minecraft.world.level.saveddata.SavedData;
            import java.nio.file.*;

            /** 仅在隔离世界运行的模组。主世界和下界独立读写，所有读值来自服务器线程。 */
            public final class MetadataObserver extends SavedData implements ModInitializer {
                private static final ResourceLocation KEY = new ResourceLocation("audit", "value");
                private static AttachmentType<Integer> attachment;
                private static AttachmentType<Integer> transientValue;
                private static final SavedData.Factory<MetadataObserver> FACTORY =
                    new SavedData.Factory<>(MetadataObserver::new, MetadataObserver::load, null);
                private static MetadataObserver load(CompoundTag tag) {
                    var value = new MetadataObserver();
                    value.progress = tag.getInt("progress");
                    value.side = tag.getInt("side");
                    return value;
                }
                private int progress, side;
                private int seq, allocated = -1;
                private int mapQuery = -1;
                private int lateRead = -1;
                private boolean ready;

                @Override public CompoundTag save(CompoundTag tag) {
                    tag.putInt("progress", progress);
                    tag.putInt("side", side);
                    return tag;
                }
                private static MetadataObserver state(ServerLevel world, String id) {
                    return world.getDataStorage().computeIfAbsent(FACTORY, id);
                }
                private static void put(ServerLevel world, String id, int target) {
                    var state = state(world, id);
                    state.progress = target;
                    state.setDirty();
                }
                private static void update(ServerLevel world, int value) {
                    put(world, "data", value);
                    put(world, "map_widgets", value);
                    put(world, "standalone", value);
                    ((AttachmentTarget) world).setAttached(attachment, value);
                    world.getDataStorage().save();
                }
                // 真实 PlayerList 加载和全量存盘，模拟中心准入玩家被 save-all 或断开连接保存。
                // 测试玩家未开始游戏，计算专属扩展在中心没有对应的保存回调。
                private void saveLobby(MinecraftServer server) throws Exception {
                    var profile = new com.mojang.authlib.GameProfile(
                            java.util.UUID.nameUUIDFromBytes("legacy-lobby".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                            "LegacyLobby");
                    var player = new net.minecraft.server.level.ServerPlayer(server, server.overworld(), profile,
                            net.minecraft.server.level.ClientInformation.createDefault());
                    var list = server.getPlayerList();
                    var loaded = list.load(player);
                    if (loaded == null || loaded.getInt("worker_only:level") != 91)
                        throw new IllegalStateException("尚未加载旧档");
                    player.setPos(5, 70, 6);
                    list.getPlayers().add(player);
                    try { list.saveAll(); }
                    finally { list.getPlayers().remove(player); }
                }

                private void tick(MinecraftServer server) throws Exception {
                    var root = FabricLoader.getInstance().getGameDir();
                    var over = server.overworld();
                    var nether = server.getLevel(Level.NETHER);
                    if (nether == null) return;
                    if (!ready) {
                        ready = true;
                        // 另一个模组只把运行中的对象挂在世界上。热更新持久附件不能抹掉这些引用。
                        ((AttachmentTarget) over).setAttached(transientValue, 707);
                        ((AttachmentTarget) nether).setAttached(transientValue, 808);
                        if (imsng.player_to_player.core.NodeContext.get().isServer()
                                && !Files.exists(root.resolve("world/data/data.dat"))) {
                            update(over, 10);
                            update(nether, 110);
                        }
                    }
                    var input = root.resolve("audit.request");
                    if (Files.isRegularFile(input)) {
                        int command = Integer.parseInt(Files.readString(input).trim());
                        Files.delete(input);
                        if (command > 0) {
                            // 1000 以上只操作原版共享文档，避免顺带改动另一个组独占的模组文件。
                            boolean vanillaOnly = command >= 1000;
                            if (vanillaOnly) command -= 1000;
                            allocated = over.getFreeMapId();
                            var map = net.minecraft.world.level.saveddata.maps.MapItemSavedData.createFresh(
                                    128.0 * command, 0, (byte) 0, true, false, over.dimension());
                            over.setMapData(net.minecraft.world.item.MapItem.makeKey(allocated), map);
                            var board = server.getScoreboard();
                            var objective = board.getObjective("audit");
                            if (objective == null) objective = board.addObjective("audit",
                                    net.minecraft.world.scores.criteria.ObjectiveCriteria.DUMMY,
                                    net.minecraft.network.chat.Component.literal("audit"),
                                    net.minecraft.world.scores.criteria.ObjectiveCriteria.RenderType.INTEGER, false, null);
                            board.getOrCreatePlayerScore(net.minecraft.world.scores.ScoreHolder.forNameOnly("value"), objective).set(command);
                            var value = new CompoundTag();
                            value.putInt("progress", command);
                            server.getCommandStorage().set(KEY, value);
                            if (vanillaOnly) over.getDataStorage().save();
                            else {
                                put(over, "remote_counter", command);
                                update(over, command);
                                update(nether, command + 100);
                            }
                        } else if (command == -4) {
                            saveLobby(server);
                        } else if (command == -3) {
                            lateRead = state(over, "last_minute").progress;
                        } else if (command == -2) {
                            put(over, "last_minute", 77);
                            var board = server.getScoreboard();
                            board.getOrCreatePlayerScore(net.minecraft.world.scores.ScoreHolder.forNameOnly("value"),
                                    board.getObjective("audit")).set(77);
                        } else {
                            if (command < 0) {
                                // 模拟中心模组在同一已加载对象中改动另一个字段，绝不人为重写进度字段。
                                var old = state(over, "data");
                                old.side++;
                                old.setDirty();
                            }
                            server.saveEverything(true, true, true);
                        }
                        seq++;
                    }
                    var status = new JsonObject();
                    status.addProperty("controlPort", imsng.player_to_player.server.PortSyncServer.publishedControlPort());
                    status.addProperty("seq", seq);
                    status.addProperty("lateRead", lateRead);
                    status.addProperty("data", state(over, "data").progress);
                    if (imsng.player_to_player.runtime.WorkerBootstrap.isWorker())
                        status.addProperty("remoteCounter", state(over, "remote_counter").progress);
                    status.addProperty("side", state(over, "data").side);
                    status.addProperty("nether", state(nether, "data").progress);
                    status.addProperty("map_widgets", state(over, "map_widgets").progress);
                    status.addProperty("standalone", state(over, "standalone").progress);
                    status.addProperty("fabric", ((AttachmentTarget) over).getAttachedOrElse(attachment, -1));
                    status.addProperty("netherFabric", ((AttachmentTarget) nether).getAttachedOrElse(attachment, -1));
                    status.addProperty("session", ((AttachmentTarget) over).getAttachedOrElse(transientValue, -1));
                    status.addProperty("netherSession", ((AttachmentTarget) nether).getAttachedOrElse(transientValue, -1));
                    status.addProperty("mapId", allocated);
                    Path query = root.resolve("map.request");
                    if (Files.isRegularFile(query)) {
                        mapQuery = Integer.parseInt(Files.readString(query));
                        Files.delete(query);
                    }
                    if (mapQuery >= 0) {
                        var requested = over.getMapData(net.minecraft.world.item.MapItem.makeKey(mapQuery));
                        status.addProperty("mapQuery", mapQuery);
                        status.addProperty("mapCenter", requested == null ? -1 : requested.centerX);
                    }
                    var objective = server.getScoreboard().getObjective("audit");
                    var score = objective == null ? null : server.getScoreboard().getPlayerScoreInfo(
                            net.minecraft.world.scores.ScoreHolder.forNameOnly("value"),objective);
                    status.addProperty("score",score == null ? -1 : score.value());
                    status.addProperty("storage", server.getCommandStorage().get(KEY).getInt("progress"));
                    var tmp = root.resolve("metadata-smoke-status.tmp");
                    Files.writeString(tmp, status.toString());
                    try {
                        Files.move(tmp, root.resolve("metadata-smoke-status.json"),
                                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AccessDeniedException reader) { /* 下一刻重试 */ }
                }
                @Override public void onInitialize() {
                    attachment = AttachmentRegistry.createPersistent(KEY, Codec.INT);
                    transientValue = AttachmentRegistry.create(new ResourceLocation("other", "session"));
                    ServerTickEvents.END_SERVER_TICK.register(server -> {
                        try { tick(server); }
                        catch (Exception error) { throw new IllegalStateException("audit", error); }
                    });
                }
            }
            """;
}
