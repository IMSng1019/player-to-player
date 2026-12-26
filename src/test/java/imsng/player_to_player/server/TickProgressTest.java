package imsng.player_to_player.server;

import imsng.player_to_player.compute.RuntimeLoad;
import imsng.player_to_player.monitor.MonitorSnapshot;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class TickProgressTest {
    @Test void aDifferentSourceOrUncommittedFutureIsNeverReportedAsConfirmed() {
        long stamp = System.nanoTime();
        UUID lease = UUID.randomUUID(), source = UUID.randomUUID();
        var committed = new TickHandlers.Progress(source, 802, stamp);
        long sampled = stamp + TimeUnit.MILLISECONDS.toNanos(153);
        assertEquals(new MonitorSnapshot.FrameStatus(802, 153, 704, true),
                committed.view(new RuntimeLoad.ReplicaPoint(lease, source, 704, true), sampled));
        var none = new MonitorSnapshot.FrameStatus(802, 153, 0, false);
        assertEquals(none, committed.view(new RuntimeLoad.ReplicaPoint(lease, source, 803, true), sampled));
        assertEquals(none, committed.view(new RuntimeLoad.ReplicaPoint(lease, UUID.randomUUID(), 17, true), sampled));
        assertEquals(none, committed.view(null, sampled));
        assertThrows(IllegalArgumentException.class, () -> new MonitorSnapshot.FrameStatus(5, 0, 6, true));
        assertThrows(IllegalArgumentException.class, () -> new MonitorSnapshot.FrameStatus(0, -1, 0, true));
    }
}
