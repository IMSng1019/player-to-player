package imsng.player_to_player.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class TrialReportTest {
    @TempDir Path root;

    @Test void distinguishSourceWaitFromAllArrivalsAndPlayable() throws Exception {
        String report = TrialReport.summarize(Files.writeString(root.resolve("client.log"), """
                [main/INFO]: [P2P-DIAG] event=timing workflow=merge id=test phase=source_drained phase_ms=1115 total_ms=1445
                [main/INFO]: [P2P-DIAG] event=timing workflow=split id=test phase=source_drained phase_ms=954 total_ms=988
                [main/INFO]: [P2P-DIAG] event=timing workflow=merge id=test phase=playable phase_ms=299 total_ms=2343
                [main/INFO]: [P2P-DIAG] event=merge_source_released tx=test waiting_followers=1 total_ms=437
                [main/INFO]: [P2P-DIAG] event=merge_drained tx=test total_ms=2346
                [main/INFO]: [P2P-DIAG] event=merge_drained tx=test total_ms=invalid
                """));
        assertTrue(report.contains("merge_source_wait_ms n=1 p50=1115"), report);
        assertTrue(report.contains("merge_playable_ms n=1 p50=2343"), report);
        assertTrue(report.contains("merge_all_arrived_ms n=1 p50=2346"), report);
        assertTrue(report.contains("merge_source_released=1"), report);
        assertFalse(report.contains("tx=test"));
    }

    @Test void breakDownOnlyCompleteOrderedRetirementsAndKeepCacheWorkSeparate() throws Exception {
        String report = TrialReport.summarize(Files.writeString(root.resolve("worker.log"), """
                [main/INFO]: [P2P-DIAG] event=worker_cache_reclaimed elapsed_ms=683
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=109
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=players_saved elapsed_ms=142
                [main/INFO]: [P2P-DIAG] event=retired_pack phase=unload columns=72 elapsed_ms=84
                [main/INFO]: [P2P-DIAG] event=retired_pack phase=unload columns=3 elapsed_ms=5
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=vanilla_drained elapsed_ms=238
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=vanilla_saved elapsed_ms=307
                [main/INFO]: freeze.total_ms=329
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=11
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=players_saved elapsed_ms=42
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=vanilla_drained elapsed_ms=12
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=vanilla_saved elapsed_ms=82
                [main/INFO]: freeze.total_ms=99
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=11
                [main/INFO]: [P2P-DIAG] event=retired_pack phase=unload columns=100 elapsed_ms=85
                [main/INFO]: [P2P-DIAG] event=worker_init
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=55
                [main/INFO]: freeze.total_ms=75
                """));
        assertTrue(report.contains("merge_freeze_ms n=3"), report);
        assertTrue(report.contains("merge_retired_to_players_ms n=1 p50=33"), report);
        assertTrue(report.contains("merge_vanilla_drain_ms n=1 p50=96"), report);
        assertTrue(report.contains("merge_vanilla_save_ms n=1 p50=69"), report);
        assertTrue(report.contains("merge_vanilla_close_ms n=1 p50=22"), report);
        assertTrue(report.contains("merge_unload_writes n=1 p50=75"), report);
        assertTrue(report.contains("worker_cache_cleanup_ms n=1 p50=683"), report);
        assertTrue(report.contains("incomplete_retirement=1"));
    }

    @Test void countOnlyCompleteRetiredWorkersAndNeverEchoRawData() throws Exception {
        Path worker = Files.writeString(root.resolve("private-machine-name.log"), """
                [Render thread/INFO]: [CHAT] PrivatePlayer verification-text
                [main/INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=freeze_begin total_ms=234
                [main/INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=tail_ack total_ms=327
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=127
                [main/INFO]: [P2P-DIAG] event=tick_mode_end group=user-secret commits=700 deferred=49 failed=false
                [Server thread/INFO]: 世界冻结结束: freeze.total_ms=268
                [Server thread/INFO]: 世界冻结结束: freeze.total_ms=530
                [main/INFO]: [P2P-DIAG] event=timing workflow=primary_lost id=x phase=playable total_ms=5012
                [main/INFO]: [P2P-DIAG] event=timing workflow=merge id=y phase=playable total_ms=2100
                [main/INFO]: [P2P-DIAG] event=secret_uncounted cause=private-message
                [main/INFO]: [P2P-DIAG] event=punch_ready verified=true
                [main/INFO]: [P2P-DIAG] event=merge_commit_cost tx=private wait_ms=21 checkpoint_ms=57 ownership_ms=4
                [main/INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=199
                """);
        Path second = Files.writeString(root.resolve("another.log"), """
                [Server thread/INFO]: freeze.total_ms=1
                [main/INFO]: [P2P-DIAG] event=shadow_restore sequence=12 hits=45 bytes=300
                [main/INFO]: [P2P-DIAG] event=timing workflow=merge id=secret phase=playable total_ms=nope
                [main/INFO]: [P2P-DIAG] event=merge_aborted tx=another-secret
                """);
        String report = TrialReport.summarize(worker, second);
        assertTrue(report.contains("merge_freeze_ms n=1 p50=268 p95=268 max=268 under_300=1"), report);
        assertTrue(report.contains("merge_tail_ms n=1 p50=93"), report);
        assertTrue(report.contains("primary_lost_playable_ms n=1 p50=5012"), report);
        assertTrue(report.contains("merge_playable_ms n=1 p50=2100"), report);
        assertTrue(report.contains("incomplete_retirement=1"), report);
        assertTrue(report.contains("merge_aborted=1"), report);
        assertTrue(report.contains("punch_ready=1"), report);
        assertTrue(report.contains("merge_wait_ms n=1 p50=21"), report);
        assertTrue(report.contains("merge_checkpoint_ms n=1 p50=57"), report);
        assertTrue(report.contains("merge_ownership_ms n=1 p50=4"), report);
        assertTrue(report.contains("ended_worker_commits=700"), report);
        assertTrue(report.contains("ended_worker_deferred=49"), report);
        for (String sensitive : new String[]{"PrivatePlayer", "secret", "private", "another", "verification-text", "世界"})
            assertFalse(report.contains(sensitive));
    }

    @Test void nearestRankDoesNotHideSlowOutliersAndAcceptsRotatedLogs() throws Exception {
        Path archive = root.resolve("worked.log.1.gz");
        try (var out = new GZIPOutputStream(Files.newOutputStream(archive))) {
            for (int i = 1; i <= 20; ++i) {
                out.write(("[INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=5\n"
                        + "[INFO]: freeze.total_ms=" + (i == 20 ? 610 : 280 + i) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        }
        var result = TrialReport.summarize(archive);
        assertTrue(result.contains("merge_freeze_ms n=20 p50=290 p95=299 max=610 under_300=19"), result);
        assertThrows(IOException.class, () -> TrialReport.summarize(root));
        assertThrows(IOException.class, () -> TrialReport.summarize(root.resolve("absent.log")));
    }

    @Test void selectOneTimeWindowAcrossMidnightWithoutMixingOtherBuilds() throws Exception {
        var log = Files.writeString(root.resolve("several.log"), """
                [17:12:31] [INFO]: [P2P-DIAG] event=merge_aborted
                [23:41:02] [INFO]: [P2P-DIAG] event=merge_committed total_ms=265
                [00:12:10] [INFO]: [P2P-DIAG] event=merge_committed total_ms=320
                [01:00:00] [INFO]: [P2P-DIAG] event=merge_aborted
                [main/INFO]: [P2P-DIAG] event=merge_aborted
                """);
        var result = TrialReport.summarize("23:41:02-01:00:00", log);
        assertEquals(1, result.lines().filter(line -> line.contains("merge_committed=2")).count());
        assertFalse(result.contains("merge_aborted"));
        assertTrue(result.contains("skipped_no_clock=1"));
        assertTrue(TrialReport.summarize("00:00:00-00:15:00", log).contains("merge_committed=1"));
        for (String bad : new String[]{"24:00:00-00:02:01", "00:00:00-00:00:00", "12:59:61-00:03:00"})
            assertThrows(IllegalArgumentException.class, () -> TrialReport.summarize(bad, log));
    }

    @Test void separateSuccessfulSplitsAndCompletedOverlapFromAbortsOrOldLogs() throws Exception {
        Path worker = Files.writeString(root.resolve("overlap.log"), """
                [INFO]: [P2P-DIAG] event=freeze_stage phase=split_rollback elapsed_ms=123
                [INFO]: freeze.total_ms=124
                [INFO]: [P2P-DIAG] event=freeze_stage phase=split_commit elapsed_ms=177
                [INFO]: freeze.total_ms=178
                [INFO]: freeze.total_ms=730
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=freeze_begin phase_ms=0 total_ms=10
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=frozen_validated phase_ms=5 total_ms=15
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=final_chunks_captured phase_ms=32 total_ms=47
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=b phase=uploads_drained phase_ms=700 total_ms=747
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=uploads_drained phase_ms=2 total_ms=49
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=checkpoint_staged phase_ms=10 total_ms=59
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=a phase=tail_ack phase_ms=7 total_ms=66
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=old phase=freeze_begin total_ms=410
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=old phase=final_chunks_captured phase_ms=54 total_ms=464
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=old phase=tail_ack phase_ms=3 total_ms=467
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=failed phase=freeze_begin total_ms=140
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=failed phase=frozen_validated phase_ms=15 total_ms=155
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=failed phase=uploads_drained phase_ms=42 total_ms=197
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=failed phase=failed phase_ms=1 total_ms=198
                [INFO]: [P2P-DIAG] event=relay_ready session=secret sealed=true
                [INFO]: [P2P-DIAG] event=relay_ready session=early
                """);
        String output = TrialReport.summarize(worker);
        assertTrue(output.contains("split_freeze_ms n=1 p50=178 p95=178 max=178 under_300=1"), output);
        assertFalse(output.contains("merge_freeze_ms"), output);
        assertTrue(output.contains("merge_tail_ms n=2 p50=56 p95=57"), output);
        assertTrue(output.contains("merge_frozen_validation_ms n=1 p50=5"), output);
        assertTrue(output.contains("merge_frozen_columns_ms n=1 p50=32"), output);
        assertTrue(output.contains("merge_upload_wait_ms n=1 p50=2"), output);
        assertTrue(output.contains("merge_final_stage_ms n=1 p50=10"), output);
        assertTrue(output.contains("merge_peer_ack_ms n=1 p50=7"), output);
        assertTrue(output.contains("relay_ready=2"), output);
        assertTrue(output.contains("relay_sealed=1"), output);
        assertFalse(output.contains("secret"));
    }

    @Test void neverPairTwoMergesOrTreatAnUnfinishedRunAsZeroLatency() throws Exception {
        Path worker = Files.writeString(root.resolve("mixed.log"), """
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=before phase=freeze_begin total_ms=15
                [INFO]: [P2P-DIAG] event=timing workflow=presync id=after phase=tail_ack total_ms=25
                [INFO]: [P2P-DIAG] event=freeze_stage phase=authority_retired elapsed_ms=50
                [INFO]: [P2P-DIAG] event=worker_init
                [INFO]: freeze.total_ms=560
                """);
        var output = TrialReport.summarize(worker);
        assertFalse(output.contains("merge_tail_ms"));
        assertFalse(output.contains("merge_freeze_ms"));
        assertTrue(output.contains("incomplete_retirement=1"));
    }
}
