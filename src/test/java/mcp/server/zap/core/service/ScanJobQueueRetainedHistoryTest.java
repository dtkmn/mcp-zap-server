package mcp.server.zap.core.service;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ScanJobQueueRetainedHistoryTest {
    private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void queueTickAndStatusLeaveTenThousandFinishedJobsInStorage(@TempDir Path temp) throws Exception {
        Path database = temp.toRealPath().resolve("state/scan-jobs.sqlite");
        try (var store = new SqliteScanJobStore(database, JsonMapper.builder().build());
             var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri());
             var sql = connection.createStatement();
             var safety = new ScanJobLaunchSafety(store)) {
            store.upsertAll(IntStream.range(0, 10_000).mapToObj(i -> {
                ScanJob archived = job("archived-" + i, Map.of());
                archived.markSucceeded(100);
                return archived;
            }).toList());
            // A terminal row from another version makes even one full-table deserialization observable.
            sql.executeUpdate("UPDATE scan_jobs SET job_type = 'UNKNOWN_TO_THIS_VERSION' WHERE job_id = 'archived-0'");
            ActiveScanService engine = mock(ActiveScanService.class);
            when(engine.getActiveScanProgressPercent("7")).thenReturn(41, 100);
            var queue = queue(store, engine);
            try {
                queue.configureLaunchSafety(safety);
                ScanJob running = job("job-7", Map.of());
                running.markRunning("7");
                store.upsertAll(List.of(running));

                queue.processQueueOnceForTesting();
                assertThat(queue.getScanJobStatus("job-7")).contains("Status: RUNNING", "Progress: 41%");
                assertThat(queue.getScanJobStatus("archived-9999")).contains("Status: SUCCEEDED");
                assertThat(queue.cancelScanJob("archived-9999")).contains("already terminal with status SUCCEEDED");
                verify(engine).getActiveScanProgressPercent("7");

                queue.processQueueOnceForTesting();
                queue.processQueueOnceForTesting(); // The idle path must also leave archived records alone.
                assertThat(store.listUnfinished()).isEmpty();
                assertThat(queue.getScanJobStatus("job-7")).contains("Status: SUCCEEDED");
                verify(engine, times(2)).getActiveScanProgressPercent("7");
                try (var result = sql.executeQuery("SELECT count(*) FROM scan_jobs WHERE status = 'SUCCEEDED'")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getInt(1)).isEqualTo(10_001);
                }
            } finally {
                queue.shutdownExecutor();
            }
        }
    }

    @Test
    void statusFetchesOnlyTheRequestedRowAndItsVisibleUnresolvedCleanup() {
        ScanJobStore store = mock(ScanJobStore.class);
        ActiveScanService engine = mock(ActiveScanService.class);
        var queue = queue(store, engine);
        var source = job("source", Map.of());
        source.markSucceeded(100);
        var visible = job("visible-cleanup", Map.of(ScanJob.CLEANUP_OF_JOB_ID, "source"));
        var hidden = job("hidden-cleanup", Map.of(ScanJob.CLEANUP_OF_JOB_ID, "source"));
        when(store.loadStrict("source")).thenReturn(Optional.of(source));
        when(store.listUnresolvedCleanupJobs("source")).thenReturn(List.of(visible, hidden));
        try {
            queue.setScanJobAccessBoundary(job -> !job.getId().equals(hidden.getId()));
            assertThat(queue.getScanJobStatus("source")).contains("Status: SUCCEEDED",
                    "Unresolved cleanup jobs: visible-cleanup").doesNotContain("hidden-cleanup");
            verify(store).loadStrict("source");
            verify(store).listUnresolvedCleanupJobs("source");
            verifyNoMoreInteractions(store);

            clearInvocations(store);
            queue.setScanJobAccessBoundary(job -> false);
            assertThatThrownBy(() -> queue.getScanJobStatus("source"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("No scan job found for ID: source");
            verify(store).loadStrict("source");
            verifyNoMoreInteractions(store);
            verifyNoInteractions(engine);
        } finally {
            queue.shutdownExecutor();
        }
    }

    private static ScanJob job(String id, Map<String, String> parameters) {
        return new ScanJob(id, ScanJobType.ACTIVE_SCAN, parameters, CREATED, 1);
    }

    private static ScanJobQueueService queue(ScanJobStore store, ActiveScanService engine) {
        return new ScanJobQueueService(engine, mock(SpiderScanService.class), mock(UrlValidationService.class),
                new ScanLimitProperties(), 1, false, store);
    }
}
