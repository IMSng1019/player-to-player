package imsng.player_to_player.runtime;

/** 在隔离工作服使用真实监听器和原版重生流程，手动推进无图形端的连接。 */
final class RespawnProbe {
    static final String SOURCE = """
            private boolean requestedRespawn;
            private boolean checkedRespawn;
            private void verifyRespawn(net.minecraft.server.MinecraftServer server) {
                // 模拟 26.12.14 现场的最后一次位置快照，让两人分处两维超过候选门槛。
                if (checkedRespawn || System.currentTimeMillis() - created < 13500) return;
                var listener = departing.connection;
                if (!requestedRespawn) {
                    requestedRespawn = true;
                    verifyInventoryRecovery(server);
                    // 换维入口必须在原版发送 Respawn、移除玩家和同步创建末地平台之前拦截。
                    var end = server.getLevel(net.minecraft.world.level.Level.END);
                    if (imsng.player_to_player.group.PresyncSender.preparePlayers(server))
                        throw new IllegalStateException("存活玩家脚下没有 FULL 区块时不应进入预同步");
                    // 上一次 ABORT 或迟到的解冻都不能穿过当前接管屏障。
                    var first = java.util.UUID.randomUUID().toString();
                    var second = java.util.UUID.randomUUID().toString();
                    imsng.player_to_player.group.GroupRuntime.freezeTransfer(server, first);
                    imsng.player_to_player.group.GroupRuntime.resumeTransfer(second);
                    if (!imsng.player_to_player.group.GroupRuntime.isTickFrozen())
                        throw new IllegalStateException("其他事务解除了当前冻结");
                    imsng.player_to_player.group.GroupRuntime.resumeTransfer(first);
                    if (imsng.player_to_player.group.GroupRuntime.isTickFrozen())
                        throw new IllegalStateException("本轮撤销未解冻");
                    imsng.player_to_player.group.GroupRuntime.setTickFrozen(true);
                    try {
                        if (host.changeDimension(end) != null || host.serverLevel() != server.overworld()
                                || host.isChangingDimension() || host.isRemoved())
                            throw new IllegalStateException("冻结期间提前切换维度");
                    } finally {
                        imsng.player_to_player.group.GroupRuntime.setTickFrozen(false);
                    }
                    departing.setHealth(0);
                    // 让点击恰好落入一次可回滚冻结，恢复后无需玩家再次点击。
                    imsng.player_to_player.group.GroupRuntime.setTickFrozen(true);
                    listener.handleClientCommand(new net.minecraft.network.protocol.game.ServerboundClientCommandPacket(
                            net.minecraft.network.protocol.game.ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
                    if (listener.player != departing)
                        throw new IllegalStateException("未申领主世界出生点就提前替换了玩家");
                    imsng.player_to_player.group.GroupRuntime.setTickFrozen(false);
                    listener.tick();
                    var snapshot = departing.saveWithoutId(new net.minecraft.nbt.CompoundTag());
                    // 模拟接管时的玩家存档读写。落点尚未获准，检查点必须仍然指向原末地列。
                    if (!snapshot.getString("Dimension").equals("minecraft:the_end")
                            || !snapshot.getBoolean("player_to_player:respawn_requested"))
                        throw new IllegalStateException("重生请求或死亡维度丢失");
                    // 模拟切到另一个组的首次登录。只恢复 playerdata，死亡区块不随玩家迁移。
                    server.getPlayerList().getPlayers().remove(departing);
                    var profile = departing.getGameProfile();
                    try {
                        var directory = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR);
                        java.nio.file.Files.createDirectories(directory);
                        net.minecraft.nbt.NbtIo.writeCompressed(snapshot, directory.resolve(profile.getId() + ".dat"));
                    } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
                    var information = departing.clientInformation();
                    departing = new net.minecraft.server.level.ServerPlayer(server, server.overworld(), profile, information);
                    var connection = new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.SERVERBOUND);
                    var channel = new io.netty.channel.embedded.EmbeddedChannel(connection);
                    probeChannels.add(channel);
                    channel.attr(net.minecraft.network.Connection.ATTRIBUTE_SERVERBOUND_PROTOCOL).set(
                            net.minecraft.network.ConnectionProtocol.PLAY.codec(net.minecraft.network.protocol.PacketFlow.SERVERBOUND));
                    channel.attr(net.minecraft.network.Connection.ATTRIBUTE_CLIENTBOUND_PROTOCOL).set(
                            net.minecraft.network.ConnectionProtocol.PLAY.codec(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND));
                    server.getPlayerList().placeNewPlayer(connection, departing,
                            new net.minecraft.server.network.CommonListenerCookie(profile, 0, information));
                    probePlayers.add(departing);
                    if (end.players().contains(departing) || end.getEntity(departing.getUUID()) != null)
                        throw new IllegalStateException("接管登录错误地在死亡区块创建了实体或玩家票");
                    var request = (imsng.player_to_player.group.RespawnGate.Request) departing;
                    if (!request.player_to_player$waitingForRespawn())
                        throw new IllegalStateException("读取玩家检查点时丢失已点击的重生请求");
                    // 通关流程和死亡共用 PERFORM_RESPAWN，但通关要走保留背包的分支。
                    var credits = snapshot.copy();
                    credits.putFloat("Health", 20);
                    credits.putBoolean("seenCredits", true);
                    credits.putBoolean("player_to_player:end_return", true);
                    credits.remove("player_to_player:respawn_requested");
                    var returning = new net.minecraft.server.level.ServerPlayer(server, server.overworld(), profile, information);
                    returning.load(credits);
                    if (!returning.wonGame || !((imsng.player_to_player.group.RespawnGate.Request) returning)
                            .player_to_player$waitingForRespawn()
                            || !returning.saveWithoutId(new net.minecraft.nbt.CompoundTag()).getBoolean("player_to_player:end_return"))
                        throw new IllegalStateException("通关返回状态无法跨两次接管保留");
                    return;
                }
                listener.tick();
                // 冷世界的真实地形生成可能超过心跳时限。图形端缺席时由探针答复保活包。
                var channel = probeChannels.get(2);
                Object packet;
                while ((packet = channel.readOutbound()) != null) {
                    if (packet instanceof net.minecraft.network.protocol.common.ClientboundKeepAlivePacket ping)
                        listener.handleKeepAlive(new net.minecraft.network.protocol.common.ServerboundKeepAlivePacket(ping.getId()));
                    io.netty.util.ReferenceCountUtil.release(packet);
                }
                var next = listener.player;
                if (next == departing) return;
                var pos = next.chunkPosition();
                var key = new imsng.player_to_player.registry.ChunkKey("minecraft:overworld", pos.x, pos.z);
                if (!next.isAlive() || next.serverLevel() != server.overworld()
                        || next.saveWithoutId(new net.minecraft.nbt.CompoundTag()).getBoolean("player_to_player:respawn_requested")
                        || next.getY() < server.overworld().getMinBuildHeight()
                        || next.getDeltaMovement().y < -1
                        || !imsng.player_to_player.group.GroupRuntime.claims().isClaimed(key)
                        || server.overworld().getChunkSource().getChunkNow(pos.x, pos.z) == null)
                    throw new IllegalStateException("重生玩家没有落到获准且已加载的主世界区块");
                checkedRespawn = true;
                probePlayers.add(next);
                try {
                    var dir = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
                    java.nio.file.Files.createFile(dir.resolve("respawn-ok"));
                } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
            }
            """;
}
