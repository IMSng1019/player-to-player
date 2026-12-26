package imsng.player_to_player.monitor;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;
import net.minecraft.resources.ResourceLocation;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * 管理面板只读快照。只传玩家名、游戏内区块坐标与聚合读数；组编号仅在本帧内有效。
 * 地图按行合并连续色块，空白区域不随世界探索范围占用网络带宽。
 */
public record MonitorSnapshot(Summary summary, Grid grid) {
    public static final int WIDTH = 161, HEIGHT = 97, CELLS = WIDTH * HEIGHT;
    public static final int MAX_GROUPS = 200, MAX_MARKERS = 512, MIXED = 255, OTHER = 254;
    public static final int MAX_COORD = 1_875_000;
    public enum Phase { ACTIVE, CONNECTING, MERGING, SPLITTING, REDIRECTING, FROZEN, OFFLINE }

    public record View(String dimension, int x, int z, int span) {
        public View {
            checkDimension(dimension);
            if (x < -MAX_COORD || z < -MAX_COORD || x > MAX_COORD || z > MAX_COORD
                    || span < 1 || span > 256 || Integer.bitCount(span) != 1)
                throw new IllegalArgumentException("地图中心或比例越界");
        }
        public int index(int chunkX, int chunkZ) {
            long column = Math.floorDiv((long) chunkX - x, span) + WIDTH / 2;
            long row = Math.floorDiv((long) chunkZ - z, span) + HEIGHT / 2;
            return column < 0 || row < 0 || column >= WIDTH || row >= HEIGHT ? -1 : (int) (row * WIDTH + column);
        }
        public int chunkX(int column) { return x + (column - WIDTH / 2) * span; }
        public int chunkZ(int row) { return z + (row - HEIGHT / 2) * span; }
        public ControlMessage request() {
            return ControlMessage.of(MessageType.MONITOR_SNAPSHOT, JsonUtil.GSON.toJsonTree(this).getAsJsonObject());
        }
    }

    /** 管理端仅见序号与中心本机的确认距今时间。0 表示等待第一帧或缺少同代副本采样。 */
    public record FrameStatus(long confirmed, int ageMillis, long replica, boolean worker) {
        public FrameStatus {
            if (confirmed < 0 || replica < 0 || replica > confirmed || worker && replica == 0
                    || (confirmed == 0 ? ageMillis != -1 : ageMillis < 0))
                throw new IllegalArgumentException("时间帧诊断无效");
        }
    }

    public record Group(String name, int members, int claimed, int tickMicros, int pending,
                        int rttMillis, int freeMiB, int direct, int relayed, int replicas, int warm,
                        long score, String dimension, int x, int z, Phase phase, FrameStatus frames) {
        public Group {
            checkName(name);
            if (dimension != null) checkDimension(dimension);
            if (members < 0 || claimed < 0 || pending < 0 || phase == null)
                throw new IllegalArgumentException("组统计无效");
        }
    }

    public record Marker(String name, int group, int x, int z, boolean primary) {
        public Marker { checkName(name); }
    }

    public record Summary(View view, List<String> dimensions, int players, int groupCount, int claimed,
                          int direct, int relayed, int pending, int transitions, int segments,
                          int hotChunks, long segmentBytes, int protectedTransactions,
                          List<Group> groups, List<Marker> markers) {
        public Summary {
            dimensions = List.copyOf(dimensions);
            groups = List.copyOf(groups);
            markers = List.copyOf(markers);
            if (groups.size() > MAX_GROUPS || markers.size() > MAX_MARKERS || dimensions.size() > 128
                    || view == null || !dimensions.contains(view.dimension()) || players < 0 || claimed < 0
                    || groupCount < groups.size()) throw new IllegalArgumentException("面板汇总越界");
            dimensions.forEach(MonitorSnapshot::checkDimension);
            for (var marker : markers) if (marker.group() <= 0 || marker.group() > groups.size())
                throw new IllegalArgumentException("成员标记无效");
        }
    }

    private static void checkDimension(String value) {
        if (value == null || value.length() > 256 || ResourceLocation.tryParse(value) == null)
            throw new IllegalArgumentException("无效的维度");
    }

    private static void checkName(String value) {
        if (value == null || value.isEmpty() || value.length() > 32 || value.chars().anyMatch(
                code -> code == 167 || Character.isISOControl(code))) throw new IllegalArgumentException("无效的名称");
    }

    /** 低八位为组号，高位为同一可见范围内的冲突和写回标记，低倍率下多组占用显示混合色。 */
    public static final class Grid {
        private static final int CONFLICT = 1 << 8;
        private static final int WRITING = 1 << 9;
        private final short[] values = new short[CELLS];

        public int ownerAt(int index) { return values[index] & 255; }
        public void owner(int index, int owner) {
            if (index < 0) return;
            int previous = ownerAt(index);
            if (previous != 0 && previous != owner) owner = MIXED;
            values[index] = (short) ((values[index] & ~255) | owner);
        }
        public void conflict(int index) { if (index >= 0) values[index] |= CONFLICT; }
        public void writing(int index) { if (index >= 0) values[index] |= WRITING; }

        byte[] encode() {
            ByteBuffer out = ByteBuffer.allocate(CELLS * 4);
            for (int i = 0; i < CELLS; ) {
                short value = values[i];
                int end = i + 1;
                while (end < CELLS && values[end] == value) ++end;
                out.putShort((short) (end - i)).putShort(value);
                i = end;
            }
            return Arrays.copyOf(out.array(), out.position());
        }

        static Grid decode(byte[] bytes, int groups) {
            if (bytes.length % 4 != 0 || bytes.length > CELLS * 4)
                throw new IllegalArgumentException("地图长度无效");
            Grid grid = new Grid();
            var input = ByteBuffer.wrap(bytes);
            int at = 0;
            while (input.hasRemaining()) {
                int run = Short.toUnsignedInt(input.getShort());
                short value = input.getShort();
                int owner = value & 255;
                if (run == 0 || at + run > CELLS || (value & ~(255 | CONFLICT | WRITING)) != 0
                        || (owner > groups && owner != OTHER && owner != MIXED))
                    throw new IllegalArgumentException("地图连续段无效");
                Arrays.fill(grid.values, at, at + run, value);
                at += run;
            }
            if (at != CELLS) throw new IllegalArgumentException("地图被截断");
            return grid;
        }
    }

    public int ownerAt(int at) { return grid.ownerAt(at); }
    public boolean conflictAt(int at) { return (grid.values[at] & Grid.CONFLICT) != 0; }
    public boolean writingAt(int at) { return (grid.values[at] & Grid.WRITING) != 0; }

    public ControlMessage reply(ControlMessage request) {
        JsonObject data = JsonUtil.GSON.toJsonTree(summary).getAsJsonObject();
        data.addProperty("accepted", true);
        return request.reply(MessageType.MONITOR_SNAPSHOT, data, grid.encode());
    }

    public static MonitorSnapshot decode(ControlMessage message) {
        if (message.type() != MessageType.MONITOR_SNAPSHOT || !JsonUtil.getBoolean(message.json(), "accepted", false))
            throw new IllegalArgumentException("没有可用的监测数据");
        Summary summary = JsonUtil.GSON.fromJson(message.json(), Summary.class);
        return new MonitorSnapshot(summary, Grid.decode(message.binary(), summary.groups().size()));
    }
}
