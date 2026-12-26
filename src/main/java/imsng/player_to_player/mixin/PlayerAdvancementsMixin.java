package imsng.player_to_player.mixin;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import imsng.player_to_player.group.PlayerProgress;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 沿用原版进度 Codec、完成时间与未完成条件。只取有进展的项，与 PlayerAdvancements.asData
 * 的语义一致。常规授予、撤销和重载使快照失效，无需每刻遍历全部配方进度。
 */
@Mixin(PlayerAdvancements.class)
public abstract class PlayerAdvancementsMixin implements PlayerProgress.Advancements {
    @Shadow @Final private Map<AdvancementHolder, AdvancementProgress> progress;
    @Unique private byte[] player_to_player$encoded;

    @Inject(method = {"award", "revoke"}, at = @At("RETURN"))
    private void player_to_player$changed(CallbackInfoReturnable<Boolean> result) {
        if (result.getReturnValueZ()) player_to_player$encoded = null;
    }

    @Inject(method = "reload", at = @At("HEAD"))
    private void player_to_player$reloaded(CallbackInfo ci) {
        player_to_player$encoded = null;
    }

    @Override public byte[] player_to_player$advancements() {
        if (player_to_player$encoded == null) {
            var snapshot = new JsonObject();
            progress.forEach((holder, value) -> {
                if (!value.hasProgress()) return;
                var entry = AdvancementProgress.CODEC.encodeStart(JsonOps.INSTANCE, value).result()
                        .orElseThrow(() -> new IllegalStateException("无法编码原版进度"));
                snapshot.add(holder.id().toString(), entry);
            });
            snapshot.addProperty("DataVersion", SharedConstants.getCurrentVersion().getDataVersion().getVersion());
            player_to_player$encoded = snapshot.toString().getBytes(StandardCharsets.UTF_8);
        }
        return player_to_player$encoded.clone();
    }
}
