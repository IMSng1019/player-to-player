package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.CommandRelayClient.TeleportTarget;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 转发 TP 在认领、生成及切组窗口都必须能安全重问，不把未完成加载当成已执行。 */
class CommandRelayClientTest {
    private static final UUID PLAYER = UUID.randomUUID();
    private static final ChunkKey CHUNK = new ChunkKey("minecraft:the_nether", -1, 8);

    /** 断网恢复后同一 tick 可能收齐一批命令。首条没有收到回执，也要按原序排完剩余请求。 */
    @Test
    void backlogEnqueuesInOrderWithoutWaitingForResponses() {
        List<String> commands = new CopyOnWriteArrayList<>();
        List<Thread> callers = new CopyOnWriteArrayList<>();
        ControlConnection connection = new ControlConnection() {
            @Override public CompletableFuture<ControlMessage> request(ControlMessage message) {
                assertEquals(MessageType.COMMAND_RELAY, message.type());
                commands.add(message.json().get("command").getAsString());
                callers.add(Thread.currentThread());
                return new CompletableFuture<>(); // 挂起所有应答，模拟上行出现等待。
            }
            @Override public void send(ControlMessage message) { fail("指令需要关联回执"); }
            @Override public SocketAddress remoteAddress() { return null; }
            @Override public UUID peerId() { return null; }
            @Override public void setPeerId(UUID peerId) { }
            @Override public boolean isOpen() { return true; }
            @Override public void close() { }
        };
        List<String> batch = List.of("say B_0", "say B_1", "say B_2", "say B_3");
        for (String command : batch) {
            JsonObject json = new JsonObject();
            json.addProperty("command", command);
            CommandRelayClient.uplink(connection, PLAYER, json);
        }
        assertEquals(batch, commands);
        assertEquals(java.util.Collections.nCopies(batch.size(), Thread.currentThread()), callers);
    }

    private static JsonObject fields() {
        JsonObject json = new JsonObject();
        json.addProperty("dimension", CHUNK.dimension());
        json.addProperty("teleportChunk", CHUNK.asString());
        json.addProperty("teleportPlayer", PLAYER.toString());
        return json;
    }

    @Test
    void optionalFieldsMustTravelTogether() {
        assertNull(TeleportTarget.parse(new JsonObject()));
        assertEquals(new TeleportTarget(PLAYER, CHUNK), TeleportTarget.parse(fields()));
        for (String key : new String[]{"dimension", "teleportPlayer", "teleportChunk"}) {
            JsonObject json = fields();
            json.remove(key);
            assertThrows(IllegalArgumentException.class, () -> TeleportTarget.parse(json));
        }
    }

    @Test
    void rejectsMalformedOrMismatchedDestination() {
        JsonObject json = fields();
        json.addProperty("teleportPlayer", "1-2-3-4-5");
        assertThrows(IllegalArgumentException.class, () -> TeleportTarget.parse(json));
        for (String chunk : new String[]{"minecraft:overworld;-1;8", "bad", "minecraft:the_nether;-1;08",
                "minecraft:the_nether;-1875001;8", "minecraft:the_nether;0;1875000"}) {
            JsonObject invalid = fields();
            invalid.addProperty("teleportChunk", chunk);
            assertThrows(IllegalArgumentException.class, () -> TeleportTarget.parse(invalid));
        }
    }

    @Test
    void waitsWithoutRequestingTerrainDuringTransferOrWhenPlayerIsAbsent() {
        for (boolean active : new boolean[]{false, true}) {
            assertFalse(CommandRelayClient.prepareTeleport(active, !active,
                    () -> fail("切换期间不应查询认领"), () -> fail("切换期间不应查询目标列"),
                    () -> fail("切换期间不应申请票据")));
        }
    }

    @Test
    void requestsMissingTerrainAndReturnsReadyOnlyWhenBothConditionsHold() {
        AtomicInteger tickets = new AtomicInteger();
        for (boolean claimed : new boolean[]{false, true}) {
            for (boolean full : new boolean[]{false, true}) {
                boolean ready = CommandRelayClient.prepareTeleport(true, true,
                        () -> claimed, () -> full, tickets::incrementAndGet);
                assertEquals(claimed && full, ready);
            }
        }
        assertEquals(3, tickets.get());
    }

    @Test
    void pendingIsAnUnexecutedReplyWithOriginalRequestId() {
        JsonObject request = fields();
        request.addProperty(Protocol.RID_FIELD, 24);
        ControlMessage pending = CommandRelayClient.pendingTeleport(
                ControlMessage.of(MessageType.COMMAND_RELAY, request));
        assertEquals(MessageType.COMMAND_RELAY, pending.type());
        assertEquals(24, pending.rid());
        assertFalse(pending.json().get("executed").getAsBoolean());
        assertTrue(pending.json().get("teleportPending").getAsBoolean());
        assertEquals("switching", pending.json().get("teleportWait").getAsString());
    }
}
