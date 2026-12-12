package mcp.server.zap.core.model;

import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ScanJobTrackingLossTest {
    @ParameterizedTest
    @CsvSource({
            "SPIDER_SCAN,,35",
            "SPIDER_SCAN, ' ', 35",
            "AJAX_SPIDER, ajax-spider:123, 35",
            "ACTIVE_SCAN, 7, -1",
            "CLIENT_SPIDER, 7, 101"
    })
    void bothTransitionAndRestoreRejectInvalidTrackingLoss(ScanJobType type, String scanId, int progress) {
        ScanJob running = restore(ScanJobStatus.RUNNING, type, scanId, progress);
        assertThrows(IllegalStateException.class, running::markTrackingLost);
        assertEquals(ScanJobStatus.RUNNING, running.getStatus());
        assertThrows(IllegalArgumentException.class, () -> restore(ScanJobStatus.TRACKING_LOST, type, scanId, progress));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 100})
    void validTrackingLossRetainsSavedIdAndProgress(int progress) {
        ScanJob job = restore(ScanJobStatus.RUNNING, ScanJobType.SPIDER_SCAN, "7", progress);
        job.markTrackingLost();
        ScanJob restored = restore(job.getStatus(), job.getType(), job.getZapScanId(), job.getLastKnownProgress());
        assertEquals(ScanJobStatus.TRACKING_LOST, restored.getStatus());
        assertEquals("7", restored.getZapScanId());
        assertEquals(progress, restored.getLastKnownProgress());
    }

    private static ScanJob restore(ScanJobStatus status, ScanJobType type, String scanId, int progress) {
        return ScanJob.restore("job", type, Map.of(), Instant.EPOCH, 3, status, 1, scanId,
                null, Instant.EPOCH, null, null, progress, 0);
    }
}
