package imsng.player_to_player.metadata;

import com.google.gson.JsonObject;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.nbt.CompoundTag;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/**
 * 生成哈希只能证明地形配方相同。实例标识区分同配方的新世界，恢复代次隔离同一世界的不同进度。
 * 两个值在整个运行期不可变，参与快照、补齐、写入和 ACK 校验，不计入原版的生成哈希。
 */
public record MetadataLineage(UUID instanceId, UUID recoveryId) {
    static final String INSTANCE = "__p2pInstanceId";
    static final String RECOVERY = "__p2pRecoveryId";

    public MetadataLineage {
        Objects.requireNonNull(instanceId);
        Objects.requireNonNull(recoveryId);
    }

    public static MetadataLineage require(CompoundTag data) throws IOException {
        try {
            UUID instance = UUID.fromString(data.getString(INSTANCE));
            UUID recovery = UUID.fromString(data.getString(RECOVERY));
            if (instance.toString().equals(data.getString(INSTANCE))
                    && recovery.toString().equals(data.getString(RECOVERY))) {
                return new MetadataLineage(instance, recovery);
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("世界实例或恢复代次缺失或损坏", invalid);
        }
        throw new IOException("世界实例或恢复代次格式错误");
    }

    public void putInto(CompoundTag data) {
        data.putString(INSTANCE, instanceId.toString());
        data.putString(RECOVERY, recoveryId.toString());
    }

    public void putInto(JsonObject header) {
        header.addProperty("instanceId", instanceId.toString());
        header.addProperty("recoveryId", recoveryId.toString());
    }

    public boolean matches(JsonObject header) {
        return instanceId.toString().equals(JsonUtil.getString(header, "instanceId", ""))
                && recoveryId.toString().equals(JsonUtil.getString(header, "recoveryId", ""));
    }
}
