package imsng.player_to_player.monitor;

/** 面板相机按区块计算；坐标向下取整，鼠标缩放时保持指针下的列，拖动不累积取整误差。 */
public final class MonitorCamera {
    private MonitorSnapshot.View view;
    private int zoom = -1;

    public MonitorCamera(String dimension, int x, int z) { focus(dimension, x, z); }

    public MonitorSnapshot.View view() { return view; }
    public int pixels() {
        return switch (zoom) {
            case -3 -> 8;
            case -2 -> 6;
            case -1 -> 4;
            default -> 3;
        };
    }

    public void focus(String dimension, int x, int z) {
        view = new MonitorSnapshot.View(dimension, clip(x), clip(z), 1 << Math.max(0, zoom));
    }

    private static int clip(int value) {
        return Math.max(-MonitorSnapshot.MAX_COORD, Math.min(MonitorSnapshot.MAX_COORD, value));
    }

    private int offset(int delta) {
        return Math.floorDiv(delta + pixels() / 2, pixels()) * (1 << Math.max(0, zoom));
    }

    public int chunkX(int dx) { return view.x() + offset(dx); }
    public int chunkZ(int dz) { return view.z() + offset(dz); }

    public void zoomBy(int steps, int dx, int dz) {
        int x = chunkX(dx), z = chunkZ(dz);
        zoom = Math.max(-3, Math.min(8, zoom + steps));
        focus(view.dimension(), x - offset(dx), z - offset(dz));
    }

    public void dragFrom(MonitorSnapshot.View start, int dx, int dz) {
        focus(start.dimension(), start.x() - offset(dx), start.z() - offset(dz));
    }

    /** 以所有可见玩家的包围盒为中心，留出边缘给主端名字；极远坐标限制到最大缩放。 */
    public void fit(int minX, int minZ, int maxX, int maxZ, int width, int height) {
        zoom = -1;
        while (zoom < 8) {
            int step = 1 << Math.max(0, zoom);
            if (((long) maxX - minX + 10) * pixels() <= (long) (width - 18) * step
                    && ((long) maxZ - minZ + 10) * pixels() <= (long) (height - 28) * step) break;
            zoom++;
        }
        focus(view.dimension(), minX + (maxX - minX) / 2, minZ + (maxZ - minZ) / 2);
    }
}
