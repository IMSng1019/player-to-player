package imsng.player_to_player.group;

import com.google.gson.JsonObject;
import imsng.player_to_player.group.CommandRelayClient.TeleportTarget;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.registry.ChunkKey;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 转发 TP 在认领、生成及切组窗口都必须能安全重问，不把未完成加载当成已执行。 */
class CommandRelayClientTest {
    private static final UUID PLAYER = UUID.randomUUID();
    private static final ChunkKey CHUNK = new ChunkKey("minecraft:the_nether", -1, 8);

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
    }
}
