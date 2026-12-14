package imsng.player_to_player.client.group;

import com.mojang.blaze3d.platform.InputConstants;
import imsng.player_to_player.core.NodeContext;
import imsng.player_to_player.group.PlayerDirectory.Entry;
import imsng.player_to_player.group.PlayerDirectory.Snapshot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 只绘制中心的不可变快照，不向原版网络处理器注入其他组的玩家或计分板数据。 */
public final class GroupTabList {
    private static final int TOP = 10;
    private static final int HEADER = 16;
    private static final int ROW = 12;
    private static final int GAP = 4;
    private static final int AQUA = 0x80F0EF;
    private static final int MUTED = 0xBBC6D6;

    private final Map<UUID, String> labels = new HashMap<>();
    private Snapshot snapshot;
    private List<Entry> local;
    private int page;
    private int lastDirection;

    public boolean render(GuiGraphics graphics, int screenWidth, Snapshot next) {
        Minecraft client = Minecraft.getInstance();
        long window = client.getWindow().getWindow();
        // 允许随时查看组服原始延迟、计分板和其他模组的 Tab 扩展。
        if (InputConstants.isKeyDown(window, InputConstants.KEY_END)) return false;
        if (next != snapshot) {
            snapshot = next;
            local = snapshot.groupPlayers();
            labels.clear();
            // 快照已按组 UUID 排序。所有端使用同一编号，翻页也不会改变组标识。
            for (Entry entry : snapshot.players()) {
                labels.computeIfAbsent(entry.groupId(), ignored -> "G" + (labels.size() + 1));
            }
        }
        if (local.isEmpty()) return false;

        // 顶部留出标题栏，底部避开快捷栏和血量。按键上升沿只翻一页，人数减少后钳回有效页。
        int rows = Math.max(1, (graphics.guiHeight() - TOP - HEADER - 64) / ROW);
        int pages = (snapshot.players().size() + rows - 1) / rows;
        int direction = InputConstants.isKeyDown(window, InputConstants.KEY_PAGEUP) ? -1
                : InputConstants.isKeyDown(window, InputConstants.KEY_PAGEDOWN) ? 1 : 0;
        if (direction != lastDirection) page += direction;
        lastDirection = direction;
        page = Math.max(0, Math.min(page, pages - 1));

        int width = Math.min(148, (screenWidth - GAP - 10) / 2);
        int right = (screenWidth + GAP) / 2;
        int left = right - GAP - width;
        int bottom = TOP + HEADER + Math.min(rows, snapshot.players().size()) * ROW;
        Font font = client.font;
        column(graphics, font, left, width, bottom, rows, local, false);
        column(graphics, font, right, width, bottom, rows, snapshot.players(), true);
        String paging = pages > 1 ? "PgUp / PgDn 翻页  " + (page + 1) + "/" + pages + "     " : "";
        graphics.fill(left, bottom + 1, right + width, bottom + 15, 0xBA101820);
        graphics.drawCenteredString(font, paging + "按住 End 查看原版列表", screenWidth / 2, bottom + 4, MUTED);
        return true;
    }

    private void column(GuiGraphics graphics, Font font, int x, int width, int bottom, int rows,
                        List<Entry> players, boolean global) {
        String title = global ? "全服在线" : "当前组  " + labels.get(snapshot.groupId());
        String count = players.size() + " 人";
        graphics.fill(x, TOP, x + width, TOP + HEADER - 1, 0xEA182938);
        graphics.drawString(font, title, x + 6, TOP + 4, global ? 0xFFFFFF : AQUA);
        graphics.drawString(font, count, x + width - font.width(count) - 6, TOP + 4, MUTED);
        graphics.fill(x, TOP + HEADER, x + width, bottom, 0xCA0B111A);

        // 本组人数较少时保留最后一页，浏览右栏的其余组时仍能看到左栏成员。
        int start = Math.min(page, (players.size() - 1) / rows) * rows;
        int labelWidth = global ? font.width("G" + labels.size()) + 5 : 0;
        for (int i = 0; i < rows && start + i < players.size(); i++) {
            Entry entry = players.get(start + i);
            int y = TOP + HEADER + i * ROW;
            if (entry.playerId().equals(NodeContext.get().clientId())) {
                graphics.fill(x, y, x + width, y + ROW, 0x66437788);
            }
            if (global) {
                int color = entry.groupId().equals(snapshot.groupId()) ? AQUA : MUTED;
                graphics.drawString(font, labels.get(entry.groupId()), x + 6, y + 2, color);
            }
            if (entry.primary()) {
                graphics.drawString(font, "主", x + 6 + labelWidth, y + 2, 0xFFCF60);
            }
            int nameX = x + 6 + labelWidth + font.width("主") + 4;
            String name = font.plainSubstrByWidth(entry.name(), Math.max(0, x + width - nameX - 4));
            graphics.drawString(font, name, nameX, y + 2, 0xFFFFFF);
        }
    }
}
