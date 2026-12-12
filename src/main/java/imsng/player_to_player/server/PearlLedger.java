package imsng.player_to_player.server;

import imsng.player_to_player.util.JsonUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 一颗珍珠的各次交接回执和当前持有者同文件替换，不能出现新回执配上旧持有者。
 * 原版允许珍珠在未加载区块停留任意长时间。按 UUID 按需读盘，不扫描历史文件，
 * 不用在线时间或最近访问次数推断实体已经消失。只有待确认的交接留在内存。
 */
final class PearlLedger {
    record Flight(UUID thrower, UUID life, String dimension, UUID holder, UUID hop) {
        Flight heldBy(UUID group) {
            return new Flight(thrower, life, dimension, group, hop);
        }
    }

    /** 失败的交接也要记住它是从哪一跳出发的，后续重试成功后旧源副本即失效。 */
    record Decision(UUID source, UUID target, UUID previousHop, Boolean committed) {}

    /** 已消费时去掉抛出者和生命编号，只保留识别重放所需的事务信息。 */
    record Entry(int format, UUID world, UUID pearl, Map<UUID, Decision> decisions,
                 Flight flight, Boolean consumed) {
        Entry withFlight(Flight next) {
            return new Entry(format, world, pearl, decisions, next, false);
        }

        Entry landed() {
            return new Entry(format, world, pearl, decisions, null, true);
        }

        private boolean valid() {
            if (format != 1 || consumed == null || decisions == null || decisions.isEmpty()) {
                return false;
            }
            boolean hasCommit = false;
            for (var step : decisions.entrySet()) {
                Decision d = step.getValue();
                if (step.getKey() == null || d == null || d.source == null || d.target == null
                        || d.source.equals(d.target) || d.committed == null) {
                    return false;
                }
                hasCommit |= d.committed;
            }
            if (flight == null) {
                return consumed == hasCommit;
            }
            Decision current = decisions.get(flight.hop);
            return !consumed && flight.holder != null && flight.thrower != null
                    && flight.dimension != null && !flight.dimension.isBlank()
                    && current != null && current.committed;
        }
    }

    private final Path root;
    private final UUID world;

    PearlLedger(Path registryDir, UUID world) {
        // registry 目录由世界实例标记统一隔离。子目录再绑定实例，防止手工复制文件串服。
        this.root = registryDir.resolve("pearls").resolve(world.toString());
        this.world = world;
    }

    private Path file(UUID pearl) {
        String id = pearl.toString();
        return root.resolve(id.substring(0, 2)).resolve(id + ".json");
    }

    Entry read(UUID id) throws IOException {
        Path path = file(id);
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            return new Entry(1, world, id, new LinkedHashMap<>(), null, false);
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("珍珠记录不是普通文件 " + path);
        }
        try {
            Entry entry = JsonUtil.readFile(path, Entry.class);
            if (entry == null || !world.equals(entry.world) || !id.equals(entry.pearl) || !entry.valid()) {
                throw new IOException("珍珠记录格式或世界实例不匹配 " + path);
            }
            return entry;
        } catch (RuntimeException malformed) {
            // 损坏不等于历史为空，不能因此重新接收一颗已落地的珍珠。
            throw new IOException("珍珠记录损坏 " + path, malformed);
        }
    }

    void save(Entry entry) throws IOException {
        if (!world.equals(entry.world) || !entry.valid()) {
            throw new IOException("珍珠状态转换无效 " + entry.pearl);
        }
        JsonUtil.writeFileAtomic(file(entry.pearl), entry);
    }
}
