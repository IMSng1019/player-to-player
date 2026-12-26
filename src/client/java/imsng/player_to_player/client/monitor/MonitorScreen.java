package imsng.player_to_player.client.monitor;

import imsng.player_to_player.monitor.MonitorCamera;
import imsng.player_to_player.monitor.MonitorSnapshot;
import imsng.player_to_player.monitor.MonitorSnapshot.Group;
import imsng.player_to_player.monitor.MonitorSnapshot.Phase;
import imsng.player_to_player.monitor.MonitorSnapshot.Summary;
import imsng.player_to_player.monitor.MonitorSnapshot.View;
import imsng.player_to_player.netproto.ControlConnection;
import imsng.player_to_player.util.JsonUtil;
import imsng.player_to_player.util.ThreadPools;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 只读组世界监控。页面关闭立即停止轮询，每次只允许一条请求在途；相机在等待网络时
 * 仍可操作，刚完成的旧视窗绝不覆盖新视窗。缩放只影响查看范围，不触发任何区块申请。
 */
public class MonitorScreen extends Screen {
    private static final int TEXT = 0xFFEAF2F4, DETAIL = 0xFFACBCC9, MUTED = 0xFF8499AE;
    private static final int GOLD = 0xFFFFCC72, GOOD = 0xFF6DDFBE, RED = 0xFFFF7D76;
    private static final int PANEL = 0xFF152230, STRIPE = 0xFF192A3B, EDGE = 0xFF2B4053, CANVAS = 0xFF0C1722;
    private static final int[] COLORS = {0xFF5BDECB, 0xFFFFB767, 0xFF96A5FF, 0xFFE780AC, 0xFF85CE76,
            0xFF5DB4FF, 0xFFDE94FF, 0xFFDED475, 0xFFDD8778, 0xFF87CEDA};

    private record Area(int x, int y, int w, int h) {
        int right() { return x + w; }
        int bottom() { return y + h; }
        int cx() { return x + w / 2; }
        int cy() { return y + h / 2; }
        boolean has(double px, double py) { return x <= px && px < right() && y <= py && py < bottom(); }
    }
    private record Action(Area area, Runnable click) { }
    private final List<Action> actions = new ArrayList<>();
    private final ControlConnection connection;
    private final Supplier<View> origin;
    private final BooleanSupplier active;
    private final MonitorCamera camera;
    private MonitorSnapshot data;
    private long nextQuery;
    private long lastSent;
    private long received;
    private boolean pending, denied;
    private String failed;
    private String selected;
    private int scroll;
    private Area map, list, frame;
    private boolean small;
    private int rowHeight;
    private int visibleRows;
    private int mouseX, mouseY;
    private int startX, startY;
    private View drag;
    private String tooltip;

    MonitorScreen(ControlConnection connection, Supplier<View> origin, BooleanSupplier active) {
        super(Component.literal("金织 · 服务器监控"));
        this.connection = connection;
        this.origin = origin;
        this.active = active;
        View start = origin.get();
        camera = new MonitorCamera(start.dimension(), start.x(), start.z());
    }

    @Override protected void init() {
        int padding = width < 440 || height < 300 ? 5 : 12;
        int w = Math.min(694, width - padding * 2), h = Math.min(430, height - padding * 2);
        frame = new Area((width - w) / 2, (height - h) / 2, w, h);
        small = w < 475 || h < 298;
        int top = frame.y + (small ? 58 : 88);
        int bottom = frame.bottom() - (small ? 17 : 24);
        int left = small ? Math.min(126, w / 3) : Math.min(200, w * 30 / 100);
        int gap = small ? 4 : 7;
        int head = small ? 20 : 26;
        int legend = small ? 16 : 21;
        // 给小窗至少保留三行组列表。高度不足时仍可通过悬停查看完整采样。
        int detail = !small && bottom - top >= 215 ? 88 : bottom - top >= head + 62 + 3 * 25 ? 62 : 0;
        rowHeight = small ? 25 : 34;
        list = new Area(frame.x, top + head, left, bottom - top - head - detail);
        visibleRows = Math.max(1, list.h / rowHeight);
        int mx = frame.x + left + gap;
        map = new Area(mx, top + head, frame.right() - mx, bottom - top - head - legend);
        drag = null;
        actions.clear();
        keepSelectionVisible();
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void tick() {
        if (!active.getAsBoolean()) {
            onClose();
            return;
        }
        long now = System.nanoTime();
        if (pending || denied || drag != null || (nextQuery != 0 && now - nextQuery < 0)
                || lastSent != 0 && now - lastSent < TimeUnit.MILLISECONDS.toNanos(350)) return;
        View view = camera.view();
        pending = true;
        lastSent = now;
        var client = minecraft;
        try {
            connection.request(view.request()).copy().orTimeout(7, TimeUnit.SECONDS)
                    .thenApplyAsync(reply -> {
                        if (!JsonUtil.getBoolean(reply.json(), "accepted", false))
                            return JsonUtil.getString(reply.json(), "code", "unavailable");
                        return MonitorSnapshot.decode(reply);
                    }, ThreadPools.io()).whenComplete((value, error) -> client.execute(() -> {
                        if (client.screen != this || !active.getAsBoolean()) return;
                        pending = false;
                        if ("denied".equals(value)) {
                            data = null;
                            denied = true;
                            failed = "需要中心服管理员权限和本次登录确认";
                            return;
                        }
                        if (!view.equals(camera.view())) {
                            nextQuery = 0;
                            return;
                        }
                        nextQuery = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        if (error == null && value instanceof MonitorSnapshot snapshot
                                && view.equals(snapshot.summary().view())) {
                            boolean first = data == null;
                            data = snapshot;
                            failed = null;
                            received = System.nanoTime();
                            if (selectedIndex() < 0 && !rows().isEmpty()) selected = rows().get(0).name();
                            boundScroll();
                            if (first && small && snapshot.summary().markers().size() > 1) fitPlayers();
                        } else {
                            failed = "busy".equals(value) ? "稍后刷新" : "等待中心服响应";
                        }
                    }));
        } catch (RuntimeException unavailable) {
            pending = false;
            failed = "控制连接暂不可用";
            nextQuery = now + TimeUnit.SECONDS.toNanos(2);
        }
    }

    private List<Group> rows() { return data == null ? List.of() : data.summary().groups(); }

    private int selectedIndex() {
        var groups = rows();
        for (int i = 0; i < groups.size(); ++i) if (groups.get(i).name().equals(selected)) return i;
        return -1;
    }

    private void boundScroll() {
        scroll = Math.max(0, Math.min(scroll, rows().size() - visibleRows));
    }

    private void keepSelectionVisible() {
        int index = selectedIndex();
        if (index >= 0) scroll = Math.min(index, Math.max(scroll, index - visibleRows + 1));
        boundScroll();
    }

    private void select(int index) {
        if (index < 0 || index >= rows().size()) return;
        var group = rows().get(index);
        selected = group.name();
        if (group.dimension() != null) {
            camera.focus(group.dimension(), group.x(), group.z());
            nextQuery = 0;
        }
        keepSelectionVisible();
    }

    private void dimension(int step) {
        if (data == null) return;
        var names = data.summary().dimensions();
        int index = Math.floorMod(names.indexOf(camera.view().dimension()) + step, names.size());
        String next = names.get(index);
        var home = origin.get();
        var located = rows().stream().filter(row -> next.equals(row.dimension())).findFirst().orElse(null);
        if (next.equals(home.dimension())) camera.focus(next, home.x(), home.z());
        else camera.focus(next, located == null ? 0 : located.x(), located == null ? 0 : located.z());
        if (located != null) selected = located.name();
        keepSelectionVisible();
        nextQuery = 0;
    }

    private void fitPlayers() {
        if (data == null || !camera.view().dimension().equals(data.summary().view().dimension())) return;
        var markers = data.summary().markers();
        if (markers.isEmpty()) return;
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (var marker : markers) {
            minX = Math.min(minX, marker.x());
            minZ = Math.min(minZ, marker.z());
            maxX = Math.max(maxX, marker.x());
            maxZ = Math.max(maxZ, marker.z());
        }
        camera.fit(minX, minZ, maxX, maxZ, map.w, map.h);
        nextQuery = 0;
    }

    private void home() {
        View pos = origin.get();
        camera.focus(pos.dimension(), pos.x(), pos.z());
        nextQuery = 0;
    }

    private void zoom(int steps, int dx, int dz) {
        camera.zoomBy(steps, dx, dz);
        nextQuery = 0;
    }

    @Override public boolean mouseClicked(double x, double y, int button) {
        if (button == 0) {
            for (var action : actions) if (action.area().has(x, y)) {
                action.click().run();
                return true;
            }
            if (data != null && map.has(x, y)) {
                startX = (int) x;
                startY = (int) y;
                drag = camera.view();
                return true;
            }
        }
        return super.mouseClicked(x, y, button);
    }

    @Override public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
        if (button != 0 || drag == null) return super.mouseDragged(x, y, button, dx, dy);
        camera.dragFrom(drag, (int) x - startX, (int) y - startY);
        return true;
    }

    @Override public boolean mouseReleased(double x, double y, int button) {
        if (button == 0 && drag != null) {
            boolean click = Math.abs(startX - x) + Math.abs(startY - y) < 3;
            drag = null;
            if (click && visibleMap() && map.has(x, y)) {
                int index = mapIndex((int) x, (int) y);
                if (index >= 0 && data.ownerAt(index) > 0 && data.ownerAt(index) <= rows().size()) {
                    selected = rows().get(data.ownerAt(index) - 1).name();
                    keepSelectionVisible();
                }
            }
            nextQuery = 0;
            return true;
        }
        return super.mouseReleased(x, y, button);
    }

    @Override public boolean mouseScrolled(double x, double y, double horizontal, double amount) {
        if (amount == 0 || data == null) return false;
        int step = amount > 0 ? -1 : 1;
        if (list.has(x, y)) {
            scroll += step;
            boundScroll();
        } else if (map.has(x, y)) zoom(step, (int) x - map.cx(), (int) y - map.cy());
        else return false;
        return true;
    }

    @Override public boolean keyPressed(int key, int scan, int modifiers) {
        switch (key) {
            case GLFW.GLFW_KEY_R -> nextQuery = 0;
            case GLFW.GLFW_KEY_HOME -> home();
            case GLFW.GLFW_KEY_F -> fitPlayers();
            case GLFW.GLFW_KEY_TAB -> dimension(hasShiftDown() ? -1 : 1);
            case GLFW.GLFW_KEY_UP -> select(selectedIndex() - 1);
            case GLFW.GLFW_KEY_DOWN -> select(selectedIndex() + 1);
            case GLFW.GLFW_KEY_EQUAL, GLFW.GLFW_KEY_KP_ADD -> zoom(-1, 0, 0);
            case GLFW.GLFW_KEY_MINUS, GLFW.GLFW_KEY_KP_SUBTRACT -> zoom(1, 0, 0);
            default -> { return super.keyPressed(key, scan, modifiers); }
        }
        return true;
    }

    @Override public void render(GuiGraphics g, int x, int y, float delta) {
        mouseX = x;
        mouseY = y;
        actions.clear();
        tooltip = null;
        g.fillGradient(0, 0, width, height, 0xF00A111B, 0xF00A1420);
        int top = frame.y;
        int bar = small ? 23 : 34;
        int base = top + (bar - 9) / 2;
        logo(g, frame.x + 2, base - 3);
        text(g, "金织", frame.x + 23, base, GOLD);
        int afterLogo = frame.x + 23 + font.width("金织");
        g.fill(afterLogo + 7, base - 1, afterLogo + 8, base + 10, EDGE);
        text(g, "服务器监控", afterLogo + 15, base, TEXT);
        int right = frame.right();
        button(g, new Area(right - 19, base - 4, 19, 16), "x", "关闭  Esc", this::onClose);
        if (!denied) {
            button(g, new Area(right - 62, base - 4, 39, 16), "刷新", "刷新数据  R", () -> nextQuery = 0);
            String state = failed != null ? failed : data == null ? "连接中" : "实时";
            int stateX = right - 75 - font.width(state);
            if (stateX > afterLogo + 80) {
                int color = failed == null ? GOOD : GOLD;
                g.fill(stateX - 9, base + 2, stateX - 5, base + 6, color);
                text(g, state, stateX, base, color);
            }
        }
        if (data == null) {
            g.fill(frame.x, top + bar, right, frame.bottom(), PANEL);
            centered(g, failed == null ? "正在读取中心服状态" : failed, frame.cx(), frame.cy() - 9, denied ? GOLD : TEXT);
            centered(g, denied ? "按 Esc 返回游戏" : "等待区块和组信息", frame.cx(), frame.cy() + 9, MUTED);
        } else {
            metrics(g, top + bar, data.summary());
            groupList(g);
            worldMap(g);
            footer(g, data.summary());
        }
        if (tooltip != null && drag == null) g.renderComponentTooltip(font,
                tooltip.lines().<Component>map(Component::literal).toList(), x, y);
    }

    private void logo(GuiGraphics g, int x, int y) {
        // 交织的两条像素线分别连接一对节点，沿用模组名的金色和在线状态色。
        for (int i = 0; i < 12; ++i) {
            g.fill(x + 1 + i, y + i, x + 4 + i, y + i + 2, GOLD);
            g.fill(x + 1 + i, y + 11 - i, x + i + 4, y + 13 - i, GOOD);
        }
        for (int i = 0; i < 4; ++i) {
            int left = x + (i % 2) * 11, top = y + (i / 2) * 10;
            g.fill(left, top, left + 4, top + 4, i == 0 || i == 3 ? GOLD : GOOD);
        }
    }

    private void metrics(GuiGraphics g, int top, Summary s) {
        int h = small ? 30 : 47;
        var names = new String[]{"在线玩家", "运算组", "占用区块", "待写回", "直连 / 中转"};
        var readings = new String[]{number(s.players()), number(s.groupCount()), number(s.claimed()), number(s.pending()),
                s.direct() + " / " + s.relayed()};
        var tips = new String[]{"中心服已登记的在线玩家", "当前组数，交接中 " + s.transitions() + " 组",
                "所有维度的已授权区块", "主端上报的未确认区块总数", "各主端的直连与中转通道数"};
        g.fill(frame.x, top, frame.right(), top + h, PANEL);
        for (int i = 0; i < names.length; ++i) {
            int left = frame.x + frame.w * i / names.length;
            int right = frame.x + frame.w * (i + 1) / names.length;
            if (i != 0) g.fill(left, top + 6, left + 1, top + h - 6, EDGE);
            int x = left + (small ? 6 : 13);
            text(g, fit(names[i], right - x - 2), x, top + (small ? 4 : 8), DETAIL);
            int color = i == 3 && s.pending() > 0 ? GOLD : i == 4 ? GOOD : TEXT;
            String value = readings[i];
            float scale = !small && font.width(value) * 1.5f < right - x - 5 ? 1.5f : 1f;
            g.pose().pushPose();
            g.pose().translate(x, top + (small ? 17 : 23), 0);
            g.pose().scale(scale, scale, 1);
            text(g, fit(value, (int) ((right - x - 3) / scale)), 0, 0, color);
            g.pose().popPose();
            if (new Area(left, top, right - left, h).has(mouseX, mouseY)) tooltip = tips[i];
        }
    }

    private void groupList(GuiGraphics g) {
        int head = small ? 20 : 26;
        int left = list.x, right = list.right(), pad = small ? 6 : 10;
        int bottom = frame.bottom() - (small ? 17 : 24);
        g.fill(left, list.y - head, right, bottom, PANEL);
        text(g, "运算组", left + pad, list.y - head / 2 - 4, TEXT);
        right(g, "MSPT", right - pad, list.y - head / 2 - 4, MUTED);
        g.fill(left, list.y - 1, right, list.y, EDGE);
        int chosen = selectedIndex();
        for (int row = 0; row < visibleRows && row + scroll < rows().size(); row++) {
            int index = row + scroll;
            Group item = rows().get(index);
            var area = new Area(left, list.y + row * rowHeight, list.w, rowHeight);
            int color = groupColor(index + 1);
            boolean hover = area.has(mouseX, mouseY);
            if (chosen == index || hover)
                g.fill(left, area.y, right, area.bottom(), blend(color, hover ? 27 : 18));
            else if ((row & 1) == 1) g.fill(left, area.y, right, area.bottom(), STRIPE);
            if (chosen == index) g.fill(left, area.y, left + 2, area.bottom(), color);
            int line = area.y + (small ? 3 : 6);
            g.fill(left + pad, line + 1, left + pad + 6, line + 7, color);
            int start = left + pad + 11;
            String mspt = item.tickMicros() < 0 ? "--" : decimal(item.tickMicros() / 1000.0);
            int msptColor = item.tickMicros() < 0 ? MUTED : item.tickMicros() >= 50_000
                    ? RED : item.tickMicros() >= 40_000 ? GOLD : GOOD;
            int end = right - pad;
            right(g, mspt, end, line, msptColor);
            text(g, fit(item.name(), end - start - font.width(mspt) - 4), start, line, TEXT);
            String details = item.members() + " 人  " + number(item.claimed()) + " 块";
            int second = line + (small ? 11 : 14);
            String phase = phase(item.phase());
            int phaseW = font.width(phase);
            int available = end - start;
            if (available - phaseW > font.width(details) + 4) {
                right(g, phase, end, second, phaseColor(item.phase()));
                available -= phaseW + 4;
            } else if (item.phase() != Phase.ACTIVE) details = phase;
            text(g, fit(details, available), start, second, item.phase() == Phase.ACTIVE ? DETAIL : phaseColor(item.phase()));
            if (hover) tooltip = item.name() + "  " + phase + "  " + item.members() + " 人  " + item.claimed() + " 块"
                    + "\n调度分 " + item.score() + "    可用内存 " + memory(item)
                    + "\n控制延迟 " + latency(item) + "    待写回 " + item.pending()
                    + "\n直连 " + item.direct() + "    中转 " + item.relayed()
                    + "\n预热 " + item.warm() + " 台    副本 " + item.replicas() + " 块"
                    + frameTooltip(item);
            actions.add(new Action(area, () -> select(index)));
        }
        if (rows().isEmpty()) centered(g, "暂无组数据", list.cx(), list.cy(), MUTED);
        if (rows().size() > visibleRows) {
            int thumb = Math.max(5, list.h * visibleRows / rows().size());
            int at = list.y + (list.h - thumb) * scroll / (rows().size() - visibleRows);
            g.fill(right - 2, at, right, at + thumb, MUTED);
        }
        if (bottom - list.bottom() >= 62 && chosen >= 0) {
            var group = rows().get(chosen);
            int top = list.bottom();
            g.fill(left, top, right, top + 1, EDGE);
            int x = left + pad;
            String status = phase(group.phase());
            text(g, fit(group.name(), list.w - font.width(status) - 2 * pad - 5), x, top + 7,
                    groupColor(chosen + 1));
            right(g, status, right - pad, top + 7, phaseColor(group.phase()));
            boolean tall = bottom - top >= 88;
            var frames = group.frames();
            if (tall || frames == null) {
                detail(g, "可用内存", memory(group), x, top + 21, right);
                detail(g, "控制延迟", latency(group), x, top + 34, right);
            }
            int base = top + (tall || frames == null ? 47 : 21);
            // 紧凑布局保留单位，并给四位数的区块计数留足空间。
            detail(g, small ? "预热/副本" : "预热 / 副本", small
                    ? group.warm() + "台 / " + group.replicas() + "块"
                    : group.warm() + " 台 / " + group.replicas() + " 块", x, base, right);
            if (frames != null) {
                detail(g, "中心确认", sequence(frames.confirmed()), x, base + 13, right);
                detail(g, "副本采样", group.members() < 2 ? "无副端" : frames.replica() == 0
                        ? "暂无" : sequence(frames.replica()), x, base + 26, right);
            } else if (tall) {
                detail(g, "调度分", Long.toString(group.score()), x, base + 13, right);
                detail(g, "写回方式", "异步", x, base + 26, right);
            }
        }
    }

    private static String sequence(long number) {
        return number == 0 ? "等待中" : "#" + number;
    }

    private static String frameTooltip(Group group) {
        var state = group.frames();
        if (state == null) return "\n写回方式  异步";
        String age = state.ageMillis() < 0 ? "" : "    " + state.ageMillis() + " ms 前";
        String replica = group.members() < 2 ? "无副端" : state.replica() == 0 ? "暂无采样"
                : sequence(state.replica()) + (state.worker() ? "  预热进程" : "  客户端内存");
        return "\n中心确认 " + sequence(state.confirmed()) + age
                + "\n副本采样 " + replica + "\n副端约每 5 秒上报一次";
    }

    private void detail(GuiGraphics g, String label, String value, int x, int y, int right) {
        int pad = small ? 6 : 10;
        text(g, label, x, y, MUTED);
        right(g, fit(value, right - x - font.width(label) - pad - 3), right - pad, y, TEXT);
    }

    private boolean visibleMap() {
        return data != null && camera.view().span() == data.summary().view().span()
                && camera.view().dimension().equals(data.summary().view().dimension());
    }

    private int mapIndex(int x, int y) {
        return data.summary().view().index(camera.chunkX(x - map.cx()), camera.chunkZ(y - map.cy()));
    }

    private void worldMap(GuiGraphics g) {
        int head = small ? 20 : 26, y = map.y - head / 2 - 8;
        int bottom = frame.bottom() - (small ? 17 : 24);
        g.fill(map.x, map.y - head, map.right(), bottom, PANEL);
        int x = map.x + (small ? 5 : 9);
        if (!small) {
            text(g, "区块归属", x, y + 4, TEXT);
            x += font.width("区块归属") + 11;
        }
        int right = map.right() - 6;
        int w = Math.min(100, right - x - 124);
        button(g, new Area(x, y, w, 16), fit(dimensionName(camera.view().dimension()), w - 20) + "  >",
                "切换维度  Tab", () -> dimension(1));
        button(g, new Area(right - 119, y, 36, 16), "全览", "查看本维度全部玩家  F", this::fitPlayers);
        button(g, new Area(right - 79, y, 36, 16), "定位", "定位到自己  Home", this::home);
        button(g, new Area(right - 40, y, 18, 16), "-", "缩小地图", () -> zoom(1, 0, 0));
        button(g, new Area(right - 18, y, 18, 16), "+", "放大地图", () -> zoom(-1, 0, 0));
        g.fill(map.x, map.y, map.right(), map.bottom(), CANVAS);
        g.enableScissor(map.x, map.y, map.right(), map.bottom());
        if (visibleMap()) {
            drawOwnership(g);
            drawMarkers(g);
            if (map.has(mouseX, mouseY) && drag == null) {
                int at = mapIndex(mouseX, mouseY);
                g.fill(map.x, mouseY, map.right(), mouseY + 1, 0x55D2EBFF);
                g.fill(mouseX, map.y, mouseX + 1, map.bottom(), 0x55D2EBFF);
                if (at >= 0 && tooltip == null) {
                    int owner = data.ownerAt(at);
                    String name = owner == 0 ? "未占用" : owner == MonitorSnapshot.MIXED ? "多组范围"
                            : owner <= rows().size() ? rows().get(owner - 1).name() : "其他组";
                    int cx = camera.chunkX(mouseX - map.cx()), cz = camera.chunkZ(mouseY - map.cy());
                    tooltip = name + "   X " + cx + "   Z " + cz
                            + (data.conflictAt(at) ? "   申请冲突" : "") + (data.writingAt(at) ? "   待写回" : "");
                }
            }
        } else centered(g, "正在更新地图", map.cx(), map.cy() - 4, MUTED);
        g.disableScissor();
        int legendY = map.bottom() + (bottom - map.bottom() - 8) / 2;
        int start = map.x + (small ? 5 : 9);
        start = legend(g, start, legendY, TEXT, "玩家");
        start = legend(g, start, legendY, RED, "冲突");
        start = legend(g, start, legendY, GOLD, "待写回");
        if (!small && map.w > 312) start = legend(g, start, legendY, 0xFF94A9C2, "混合");
        String scale = "1 格 = " + camera.view().span() + " 块";
        if (start + font.width(scale) < right) right(g, scale, right, legendY, DETAIL);
    }

    private void drawOwnership(GuiGraphics g) {
        View snapshot = data.summary().view(), view = camera.view();
        int px = camera.pixels(), cols = MonitorSnapshot.WIDTH, rows = MonitorSnapshot.HEIGHT;
        int left = map.cx() - px / 2 + Math.floorDiv(snapshot.chunkX(0) - view.x(), view.span()) * px;
        int top = map.cy() - px / 2 + Math.floorDiv(snapshot.chunkZ(0) - view.z(), view.span()) * px;
        int chosen = selectedIndex() + 1;
        // 横向连续色块批量绘制。密集基地也不必逐块绘制背景方格。
        int first = Math.max(0, Math.floorDiv(map.x - left, px));
        int end = Math.min(cols, 1 + Math.floorDiv(map.right() - left, px));
        for (int row = Math.max(0, Math.floorDiv(map.y - top, px)); row < rows; row++) {
            int y = top + row * px;
            if (y >= map.bottom()) break;
            for (int col = first; col < end;) {
                int i = row * cols + col, owner = data.ownerAt(i);
                int until = col + 1;
                while (until < end && data.ownerAt(row * cols + until) == owner) ++until;
                if (owner != 0) {
                    int x = left + col * px, dx = left + until * px;
                    int color = groupColor(owner);
                    g.fill(x, y, dx, y + px, blend(color, owner == chosen ? 73 : 52));
                    g.fill(x, y, x + 1, y + px, color);
                    g.fill(dx - 1, y, dx, y + px, color);
                    for (int c = col; c < until; ++c) {
                        int cell = row * cols + c, edge = left + c * px;
                        if (row == 0 || data.ownerAt(cell - cols) != owner)
                            g.fill(edge, y, edge + px, y + 1, color);
                        if (row == rows - 1 || data.ownerAt(cell + cols) != owner)
                            g.fill(edge, y + px - 1, edge + px, y + px, color);
                    }
                }
                col = until;
            }
        }
        for (int col = first; col < end; col++) {
            int x = left + col * px;
            boolean major = Math.floorMod(Math.floorDiv(snapshot.chunkX(col), view.span()), 8) == 0;
            if (major || px >= 4) g.fill(x, map.y, x + 1, map.bottom(), major ? 0x3034485F : 0x28111F2D);
        }
        for (int row = Math.max(0, Math.floorDiv(map.y - top, px)); row < rows; ++row) {
            int y = top + row * px;
            if (y >= map.bottom()) break;
            boolean major = Math.floorMod(Math.floorDiv(snapshot.chunkZ(row), view.span()), 8) == 0;
            if (major || px >= 4) g.fill(map.x, y, map.right(), y + 1, major ? 0x3034485F : 0x28111F2D);
            for (int col = first; col < end; ++col) {
                int i = row * cols + col, x = left + col * px;
                if (data.conflictAt(i) || data.writingAt(i))
                    g.fill(x, y, x + px, y + px, data.conflictAt(i) ? RED : GOLD);
            }
        }
    }

    private void drawMarkers(GuiGraphics g) {
        View view = camera.view();
        var labels = new ArrayList<Area>();
        for (var marker : data.summary().markers()) {
            int x = map.cx() + Math.floorDiv(marker.x() - view.x(), view.span()) * camera.pixels();
            int y = map.cy() + Math.floorDiv(marker.z() - view.z(), view.span()) * camera.pixels();
            if (!map.has(x, y)) continue;
            int color = groupColor(marker.group());
            if (marker.primary()) {
                g.fill(x - 4, y - 4, x + 5, y + 5, CANVAS);
                g.fill(x - 3, y - 3, x + 4, y + 4, color);
                g.fill(x - 1, y - 1, x + 2, y + 2, TEXT);
                int w = font.width(marker.name()) + 10;
                Area tag = new Area(Math.max(map.x, Math.min(map.right() - w, x - w / 2)), y - 22, w, 13);
                if (tag.y >= map.y && labels.size() < 18 && labels.stream().noneMatch(area ->
                        area.x < tag.right() && tag.x < area.right() && area.y < tag.bottom() && tag.y < area.bottom())) {
                    labels.add(tag);
                    g.fill(tag.x, tag.y, tag.right(), tag.bottom(), 0xED0C1520);
                    g.fill(tag.x, tag.y, tag.x + 2, tag.bottom(), color);
                    centered(g, marker.name(), tag.cx() + 1, tag.y + 3, TEXT);
                }
            } else {
                g.fill(x - 2, y - 2, x + 3, y + 3, CANVAS);
                g.fill(x - 1, y - 1, x + 2, y + 2, TEXT);
            }
            if (Math.abs(x - mouseX) < 5 && Math.abs(y - mouseY) < 5)
                tooltip = marker.name() + (marker.primary() ? "  主端" : "  副端")
                        + "   X " + marker.x() + "   Z " + marker.z();
        }
        int x = map.x + 6, y = map.bottom() - 17;
        String position = "X " + view.x() + "   Z " + view.z();
        g.fill(x, y, x + font.width(position) + 8, y + 13, 0xDC0C1520);
        text(g, position, x + 4, y + 3, DETAIL);
    }

    private void footer(GuiGraphics g, Summary summary) {
        int y = frame.bottom() - (small ? 12 : 15);
        String info = small ? "日志段 " + summary.segments() + "   热区块 " + summary.hotChunks()
                : "日志段 " + summary.segments() + "  /  " + memorySize(summary.segmentBytes())
                + "     活动日志区块 " + number(summary.hotChunks()) + "     待完成事务 " + summary.protectedTransactions();
        String guide = small ? "滚轮缩放  拖动平移" : "点击组名定位    滚轮缩放    拖动平移    Tab 切换维度";
        if (failed != null && received > 0) guide = "上次更新 " + (System.nanoTime() - received) / 1_000_000_000L + " 秒前";
        text(g, fit(info, frame.w - font.width(guide) - 8), frame.x + 1, y, MUTED);
        right(g, guide, frame.right() - 1, y, failed != null ? GOLD : DETAIL);
    }

    private int legend(GuiGraphics g, int x, int y, int color, String label) {
        g.fill(x, y + 1, x + 5, y + 6, color);
        text(g, label, x + 8, y, DETAIL);
        return x + font.width(label) + (small ? 14 : 20);
    }

    private void button(GuiGraphics g, Area area, String label, String tip, Runnable click) {
        boolean hover = area.has(mouseX, mouseY);
        g.fill(area.x, area.y, area.right(), area.bottom(), hover ? GOLD : EDGE);
        g.fill(area.x + 1, area.y + 1, area.right() - 1, area.bottom() - 1, hover ? 0xFF38404A : STRIPE);
        centered(g, label, area.cx(), area.y + 4, hover ? GOLD : TEXT);
        if (hover) tooltip = tip;
        actions.add(new Action(area, click));
    }

    private void text(GuiGraphics g, String value, int x, int y, int color) {
        g.drawString(font, value, x, y, color, false);
    }
    private void right(GuiGraphics g, String value, int x, int y, int color) {
        text(g, value, x - font.width(value), y, color);
    }
    private void centered(GuiGraphics g, String value, int x, int y, int color) {
        text(g, value, x - font.width(value) / 2, y, color);
    }
    private String fit(String value, int width) {
        if (font.width(value) <= width) return value;
        if (width < 5) return "";
        return font.plainSubstrByWidth(value, width - font.width("..")) + "..";
    }

    private static String phase(Phase phase) {
        return switch (phase) {
            case ACTIVE -> "运行中";
            case CONNECTING -> "预连接";
            case MERGING -> "预同步";
            case SPLITTING -> "分离中";
            case REDIRECTING -> "重连中";
            case FROZEN -> "已冻结";
            case OFFLINE -> "失联";
        };
    }

    private static int phaseColor(Phase phase) {
        return switch (phase) {
            case ACTIVE -> GOOD;
            case FROZEN, OFFLINE -> RED;
            default -> GOLD;
        };
    }

    private static int groupColor(int id) {
        return id <= 0 || id > MonitorSnapshot.MAX_GROUPS ? 0xFF94A9C2 : COLORS[(id - 1) % COLORS.length];
    }

    private static int blend(int color, int percent) {
        int r = component(color, CANVAS, 16, percent);
        int g = component(color, CANVAS, 8, percent);
        int b = component(color, CANVAS, 0, percent);
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    private static int component(int a, int b, int shift, int percent) {
        return ((a >> shift & 255) * percent + (b >> shift & 255) * (100 - percent)) / 100;
    }

    private static String dimensionName(String key) {
        return switch (key) {
            case "minecraft:overworld" -> "主世界";
            case "minecraft:the_nether" -> "下界";
            case "minecraft:the_end" -> "末地";
            default -> key;
        };
    }

    private static String number(int n) { return String.format(Locale.ROOT, "%,d", n); }
    private static String decimal(double n) { return String.format(Locale.ROOT, "%.1f", n); }
    private static String latency(Group group) { return group.rttMillis() < 0 ? "--" : group.rttMillis() + " ms"; }
    private static String memory(Group group) { return group.freeMiB() < 0 ? "--" : decimal(group.freeMiB() / 1024.0) + " GiB"; }
    private static String memorySize(long bytes) {
        return bytes < 1024L * 1024 * 1024 ? (bytes >> 20) + " MiB" : decimal(bytes / (double) (1L << 30)) + " GiB";
    }
}
