package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.registry.ChunkKey;
import imsng.player_to_player.util.Sha256;
import net.minecraft.nbt.CompoundTag;

import java.util.UUID;

/** 在验证玩家与区块授权之后的位置接入，供客户端测试直接经过正式应答逻辑。 */
public final class ReplicaTestCenter {
    private ReplicaTestCenter() { }

    public static ControlMessage respond(ControlMessage request, ChunkKey key, byte[] bytes, CompoundTag decoded) {
        var entry = new DurableChunkJournal.Entry(new UUID(0, 1), key, 1, 1, bytes, Sha256.hex(bytes));
        var response = new JsonObject();
        response.addProperty("dimension", key.dimension());
        response.addProperty("x", key.x());
        response.addProperty("z", key.z());
        response.addProperty("exists", true);
        return ChunkDataHandlers.replyFromJournal(request, response, entry, decoded);
    }
}
