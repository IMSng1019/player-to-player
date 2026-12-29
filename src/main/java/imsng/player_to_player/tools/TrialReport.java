package imsng.player_to_player.tools;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * Java 17 独立离线工具，无需 Minecraft、Fabric 或其他类路径。只输出白名单指标与数值，
 * 不输出输入路径、玩家资料、地址、会话号、原始异常或聊天。一次传入同一轮测试的不同日志。
 * 日志只用于诊断，不作为身份、写权或完整性证明。
 */
public final class TrialReport {
    private static final String MARKER = "[P2P-DIAG] event=";
    private static final Set<String> EVENTS = Set.of(
            "punch_ready", "punch_timeout", "punch_failed", "punch_skipped", "punch_rejected",
            "relay_ready", "relay_failed", "upgrade_direct", "upgrade_fallback", "control_exception",
            "direct_backup_ready", "direct_fallback", "direct_restored", "play_bound",
            "upgrade_relay_ready", "upgrade_unconfirmed", "upgrade_expired",
            "worker_prewarm_hit", "worker_prewarm_fallback", "worker_prewarm_failed",
            "merge_committed", "merge_withdrawn", "merge_aborted", "merge_drain_incomplete", "merge_source_released",
            "split_committed", "split_cancelled", "split_resume_timeout", "recovery_prepare",
            "recovery_committed", "recovery_unavailable", "tick_commit_failed", "tick_rejected",
            "shadow_activated", "orphan_saved", "orphan_capture_failed", "exit_committed", "exit_cleaned");
    private static final Set<String> WORKFLOWS = Set.of("join", "merge", "split", "primary_exit", "primary_lost");
    private final TreeMap<String, Long> counts = new TreeMap<>();
    private final TreeMap<String, List<Long>> timings = new TreeMap<>();

    private static final String CLOCK = "(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]";
    private final String from, until;

    private TrialReport(String window) {
        if (window == null) {
            from = until = null;
            return;
        }
        if (!window.matches(CLOCK + "-" + CLOCK)) throw new IllegalArgumentException("时间范围格式非法");
        from = window.substring(0, 8);
        until = window.substring(9);
        if (from.equals(until)) throw new IllegalArgumentException("时间范围不能为空");
    }

    public static void main(String[] args) {
        boolean window = args.length > 0 && args[0].startsWith("--window=");
        if (args.length == 0 || window && args.length < 2) {
            System.err.println("用法 java -cp <模组.jar> imsng.player_to_player.tools.TrialReport [--window=HH:mm:ss-HH:mm:ss] <日志文件> ...");
            System.exit(2);
        }
        try {
            var files = Arrays.stream(args).skip(window ? 1 : 0).map(Path::of).toArray(Path[]::new);
            System.out.print(summarize(window ? args[0].substring("--window=".length()) : null, files));
        } catch (IOException | RuntimeException invalid) {
            // 文件系统异常通常携带机器名、账户或路径。分享报告时不应泄露这些信息。
            System.err.println("无法生成报告。请检查时间范围、文件权限和压缩日志是否完整。");
            System.exit(1);
        }
    }

    static String summarize(Path... files) throws IOException {
        return summarize(null, files);
    }

    static String summarize(String window, Path... files) throws IOException {
        TrialReport report = new TrialReport(window);
        for (Path file : files) report.read(file);
        var result = new StringBuilder("p2p_trial_v15 files=").append(files.length).append('\n');
        report.counts.forEach((key, count) -> result.append(key).append('=').append(count).append('\n'));
        report.timings.forEach((key, values) -> {
            Collections.sort(values);
            result.append(key).append(" n=").append(values.size())
                    .append(" p50=").append(nearestRank(values, 50))
                    .append(" p95=").append(nearestRank(values, 95))
                    .append(" max=").append(values.get(values.size() - 1));
            if ("merge_freeze_ms".equals(key) || "split_freeze_ms".equals(key))
                result.append(" under_300=").append(values.stream().filter(v -> v < 300).count());
            result.append('\n');
        });
        return result.toString();
    }

    private static long nearestRank(List<Long> sorted, int percent) {
        return sorted.get((int) (((long) sorted.size() * percent + 99) / 100) - 1);
    }

    private void read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("需要普通文件");
        var stream = new Stream();
        try (var raw = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
             var data = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gz")
                     ? new GZIPInputStream(raw) : raw;
             var reader = new InputStreamReader(data, StandardCharsets.UTF_8)) {
            // 只读 ASCII 事件名和数字，Windows 旧控制台的本地编码不影响识别。限制单行内存。
            char[] part = new char[8192];
            StringBuilder line = new StringBuilder();
            for (int n; (n = reader.read(part)) != -1;) {
                for (int i = 0; i < n; ++i) {
                    if (part[i] == '\n') {
                        stream.accept(line.toString());
                        line.setLength(0);
                    } else if (part[i] != '\r' && line.length() < 8192) line.append(part[i]);
                }
            }
            if (!line.isEmpty()) stream.accept(line.toString());
            stream.finish();
        }
    }

    /** 一份文件一套状态。切换计算进程、截断或跨文件时不猜测缺失的结束时间。 */
    private final class Stream {
        private String transfer = "";
        private long started = -1;
        private long retired = -1;
        private long playersSaved = -1, drained = -1, saved = -1, unloadWrites;
        private boolean invalidOrder;
        private long split = -1;
        // 只有同一笔从 freeze_begin 到 tail_ack 的完整记录才能进入分项统计。
        private final TreeMap<String, Long> phases = new TreeMap<>();

        void finish() {
            if (retired >= 0) increment("incomplete_retirement", 1);
            if (split >= 0) increment("incomplete_split_freeze", 1);
            split = retired = started = playersSaved = drained = saved = -1;
            unloadWrites = 0;
            invalidOrder = false;
            phases.clear();
            transfer = "";
        }

        void accept(String line) {
            if (line.contains("[CHAT]")) return;
            if (from != null) {
                // 使用游戏日志行首本机时钟，左闭右开。跨午夜窗口由当天尾和次日头组成。
                if (line.length() < 10 || line.charAt(0) != '[' || line.charAt(9) != ']'
                        || line.charAt(3) != ':' || line.charAt(6) != ':') {
                    if (line.contains(MARKER) || line.contains("freeze.total_ms=")) increment("skipped_no_clock", 1);
                    return;
                }
                var clock = line.substring(1, 9);
                boolean started = clock.compareTo(from) >= 0;
                boolean beforeEnd = clock.compareTo(until) < 0;
                if (!(from.compareTo(until) < 0 ? started && beforeEnd : started || beforeEnd)) return;
            }
            int at = line.indexOf(MARKER);
            if (at < 0) {
                if ((retired >= 0 || split >= 0) && line.contains("freeze.total_ms=")) {
                    long duration = number(line, "freeze.total_ms");
                    if (split >= 0 && duration >= split) {
                        sample("split_freeze_ms", duration);
                        split = -1;
                    } else if (retired >= 0 && duration >= retired) {
                        sample("merge_freeze_ms", duration);
                        sample("merge_authority_retired_ms", retired);
                        sample("merge_after_retirement_ms", duration - retired);
                        // 原版停服期间的标记从冻结开始累计。按完整链求差，避免旧版日志、跨进程
                        // 或缺少中间步骤时把某段计为零。卸载列数按实际调用次数汇总多维度记录。
                        if (!invalidOrder && retired <= playersSaved && playersSaved <= drained
                                && drained <= saved && saved <= duration) {
                            sample("merge_retired_to_players_ms", playersSaved - retired);
                            sample("merge_vanilla_drain_ms", drained - playersSaved);
                            sample("merge_vanilla_save_ms", saved - drained);
                            sample("merge_vanilla_close_ms", duration - saved);
                            if (unloadWrites > 0) sample("merge_unload_writes", unloadWrites);
                        }
                        retired = -1;
                    }
                    finish();
                }
                return;
            }
            var data = line.substring(at);
            String event = field(data, "event");
            if (EVENTS.contains(event)) increment(event, 1);
            switch (event) {
                case "worker_init" -> finish();
                case "relay_ready" -> {
                    if ("true".equals(field(data, "sealed"))) increment("relay_sealed", 1);
                }
                case "timing" -> {
                    String name = field(data, "workflow");
                    String phase = field(data, "phase");
                    long elapsed = number(data, "total_ms");
                    if ("playable".equals(phase) && WORKFLOWS.contains(name))
                        sample(name + "_playable_ms", elapsed);
                    // 旧主从收到 COMMIT 到允许收尾的间隔。它与全体成员落地、旧服完整冻结单独计量。
                    if ("merge".equals(name) && "source_drained".equals(phase))
                        sample("merge_source_wait_ms", number(data, "phase_ms"));
                    if (!"presync".equals(name)) return;
                    if ("freeze_begin".equals(phase)) {
                        transfer = field(data, "id");
                        phases.clear();
                        started = elapsed;
                    } else if (started >= 0 && !transfer.isEmpty() && transfer.equals(field(data, "id"))) {
                        String key = switch (phase) {
                            case "frozen_validated" -> "merge_frozen_validation_ms";
                            case "final_chunks_captured" -> "merge_frozen_columns_ms";
                            case "uploads_drained" -> "merge_upload_wait_ms";
                            case "checkpoint_staged" -> "merge_final_stage_ms";
                            case "tail_ack" -> "merge_peer_ack_ms";
                            default -> null;
                        };
                        if (key != null) phases.put(key, number(data, "phase_ms"));
                        if ("tail_ack".equals(phase)) {
                            sample("merge_tail_ms", elapsed - started);
                            // 旧日志缺少两段屏障标记，不能把整个等待算成区块序列化耗时。
                            if (elapsed >= started && phases.size() == 5 && phases.values().stream().allMatch(v -> v >= 0))
                                phases.forEach(TrialReport.this::sample);
                            started = -1;
                        } else if ("failed".equals(phase)) started = -1;
                    }
                }
                case "freeze_stage" -> {
                    String phase = field(data, "phase");
                    if ("authority_retired".equals(phase)) {
                        finish();
                        retired = number(data, "elapsed_ms");
                    } else if ("split_commit".equals(phase)) {
                        finish();
                        split = number(data, "elapsed_ms");
                    } else if ("split_rollback".equals(phase)) finish();
                    else if (retired >= 0) {
                        long time = number(data, "elapsed_ms");
                        switch (phase) {
                            case "players_saved" -> {
                                invalidOrder |= playersSaved >= 0 || time < retired;
                                playersSaved = time;
                            }
                            case "vanilla_drained" -> {
                                invalidOrder |= drained >= 0 || playersSaved < 0 || time < playersSaved;
                                drained = time;
                            }
                            case "vanilla_saved" -> {
                                invalidOrder |= saved >= 0 || drained < 0 || time < drained;
                                saved = time;
                            }
                        }
                    }
                }
                case "retired_pack" -> {
                    long writes = number(data, "columns");
                    if (retired >= 0 && playersSaved >= 0 && drained < 0 && "unload".equals(field(data, "phase"))
                            && writes > 0 && writes <= Integer.MAX_VALUE) unloadWrites += writes;
                }
                case "worker_cache_reclaimed" -> sample("worker_cache_cleanup_ms", number(data, "elapsed_ms"));
                case "tick_mode_end" -> {
                    increment("ended_worker_commits", number(data, "commits"));
                    increment("ended_worker_deferred", number(data, "deferred"));
                }
                case "tick_confirmed" -> sample("sampled_tick_ack_ms", number(data, "elapsed_ms"));
                case "worker_ready" -> sample("worker_ready_ms", number(data, "elapsed_ms"));
                case "retired_environment_done" -> sample("retired_environment_ms", number(data, "elapsed_ms"));
                case "retired_cleanup_done" -> sample("retired_cleanup_ms", number(data, "elapsed_ms"));
                case "merge_committed" -> sample("merge_center_ms", number(data, "total_ms"));
                case "merge_drained" -> sample("merge_all_arrived_ms", number(data, "total_ms"));
                case "merge_commit_cost" -> {
                    for (String phase : List.of("seal", "wait", "validate", "checkpoint", "ownership", "send"))
                        sample("merge_" + phase + "_ms", number(data, phase + "_ms"));
                }
                case "split_committed" -> sample("split_center_ms", number(data, "total_ms"));
            }
        }
    }

    private void increment(String key, long value) {
        if (value >= 0) counts.merge(key, value, Math::addExact);
    }

    private void sample(String name, long value) {
        if (value >= 0) timings.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
    }

    private static String field(String line, String key) {
        int offset = line.indexOf(" " + key + "=");
        if (offset < 0) return "";
        int from = offset + key.length() + 2;
        int end = line.indexOf(' ', from);
        return line.substring(from, end < 0 ? line.length() : end);
    }

    private static long number(String line, String key) {
        String text = field(line, key);
        if (text.isEmpty() || text.length() > 15 || !text.chars().allMatch(ch -> ch >= '0' && ch <= '9')) return -1;
        return Long.parseLong(text);
    }
}
