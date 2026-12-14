package imsng.player_to_player.client.mixin;

import imsng.player_to_player.client.group.GroupTabList;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.PlayerDirectory;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.PlayerTabOverlay;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 沿用原版玩家列表按键和 HUD 可见性判定，只在已进入对应 P2P 组世界后换用双栏绘制。 */
@Mixin(PlayerTabOverlay.class)
public abstract class PlayerTabOverlayMixin {
    @Unique private GroupTabList player_to_player$tab;

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void player_to_player$renderGroups(GuiGraphics graphics, int width, Scoreboard scoreboard,
                                               Objective objective, CallbackInfo ci) {
        var snapshot = PlayerDirectory.SESSION.snapshot();
        if (snapshot == null || !snapshot.groupId().equals(NodeContext.get().groupId())) return;
        if (player_to_player$tab == null) player_to_player$tab = new GroupTabList();
        if (player_to_player$tab.render(graphics, width, snapshot)) ci.cancel();
    }

    /** 松开按键即丢弃渲染快照，换服时也不会保留上一服的名单和页码。 */
    @Inject(method = "setVisible", at = @At("HEAD"))
    private void player_to_player$clearGroups(boolean visible, CallbackInfo ci) {
        if (!visible) player_to_player$tab = null;
    }
}
