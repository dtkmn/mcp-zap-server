package mcp.server.zap.core.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import mcp.server.zap.core.service.queue.ScanJobRouting;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.ScanJobStartTarget;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
    void queueTickAndStatusLeaveTenThousandFinishedJobsInStorage() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        try (var safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class))) {
            // Keep the archived job we read on the normal write path and copy the rest in one statement.
            ScanJob archived = job("archived-9999");
            archived.markSucceeded(100);
            store.upsertAll(List.of(archived));
            try (var connection = TestPostgresJobStore.dataSource().getConnection();
                 var sql = connection.createStatement()) {
                // A terminal row from another version makes even one full-table deserialization observable.
                sql.executeUpdate("""
                        INSERT INTO scan_jobs (job_id, job_type, parameters_json, status, attempt_count, max_attempts,
                                               created_at, completed_at, last_known_progress, queue_position, updated_at)
                        SELECT 'archived-' || n, CASE WHEN n = 0 THEN 'UNKNOWN_TO_THIS_VERSION' ELSE job_type END,
                               parameters_json, status, attempt_count, max_attempts, created_at, completed_at,
                               last_known_progress, queue_position, updated_at
                        FROM scan_jobs CROSS JOIN generate_series(0, 9998) AS ids(n)
                        WHERE job_id = 'archived-9999'
                        """);
            }
            ActiveScanService engine = mock(ActiveScanService.class);
            var queue = queue(store, engine);
            try {
                queue.configureLaunchSafety(safety);
                ScanJob running = job("job-7");
                running.claim(GuardedQueueTestSupport.workerId(queue), Instant.now(), Instant.now().plusSeconds(60));
                store.upsertAll(List.of(running));
                var target = new ScanJobStartTarget(running.getId(), running.getType(),
                        running.getParameters(), ScanJobClaimToken.from(running));
                var launch = safety.newAttempt(target);
                try {
                    launch.beforeDispatch();
                    launch.accepted("7", GuardedQueueTestSupport.observedOrigin(launch));
                } finally {
                    launch.finished();
                }
                ScanJob accepted = store.loadStrict("job-7").orElseThrow();
                TestPostgresJobStore.saveObservation(accepted, ScanEngineObservation.EngineState.RUNNING, 41);

                queue.processQueueOnceForTesting();
                assertThat(queue.getScanJobStatus("job-7")).contains("Status: RUNNING", "Progress: 41%");
                assertThatThrownBy(() -> queue.completedReportJob("job-7"))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("successfully completed");
                assertThat(queue.getScanJobStatus("archived-9999")).contains("Status: SUCCEEDED");
                assertThat(queue.cancelScanJob("archived-9999")).contains("already terminal with status SUCCEEDED");
                assertThat(store.loadStrict("job-7").orElseThrow().getLastKnownProgressPercent()).isEqualTo(41);
                TestPostgresJobStore.advanceObservation(accepted.acceptanceOrigin(), ScanEngineObservation.EngineState.FINISHED);

                queue.processQueueOnceForTesting();
                queue.processQueueOnceForTesting(); // The idle path must also leave archived records alone.
                assertThat(store.listUnfinished()).isEmpty();
                assertThat(queue.getScanJobStatus("job-7")).contains("Status: SUCCEEDED");
                assertThat(queue.completedReportJob("job-7").getLaunchAttempt()).isEqualTo(accepted.getLaunchAttempt());
                verifyNoInteractions(engine);
                assertThat(store.countByStatus(ScanJobStatus.SUCCEEDED)).isEqualTo(10_001L);
            } finally {
                queue.shutdownExecutor();
            }
        }
    }

    @Test
    void statusAndReportFetchOnlyTheRequestedRowAndEnforceAccess() {
        ScanJobStore store = mock(ScanJobStore.class);
        ActiveScanService engine = mock(ActiveScanService.class);
        var queue = queue(store, engine);
        var source = job("source");
        source.beginLaunch(new ScanJob.LaunchAttempt("attempt", "controller", CREATED, 0));
        source.markRunning("0");
        source.markSucceeded(100);
        try {
            queue.setScanJobAccessBoundary(job -> true);
            assertThatThrownBy(() -> queue.getScanJobStatus("source"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("No scan job found for ID: source");
            verify(store).loadStrict("source");
            verifyNoMoreInteractions(store);

            clearInvocations(store);
            when(store.loadStrict("source")).thenReturn(Optional.of(source));
            assertThat(queue.getScanJobStatus("source")).contains("Job ID: source", "Status: SUCCEEDED");
            assertThat(queue.completedReportJob("source")).isSameAs(source);
            verify(store, times(2)).loadStrict("source");
            verifyNoMoreInteractions(store);

            clearInvocations(store);
            queue.setScanJobAccessBoundary(job -> false);
            assertThatThrownBy(() -> queue.getScanJobStatus("source"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("No scan job found for ID: source");
            assertReportHidden(queue);
            verify(store, times(2)).loadStrict("source");
            verifyNoMoreInteractions(store);

            // Even a permissive extension cannot let a different client or workspace claim the report.
            queue.setScanJobAccessBoundary(job -> true);
            var resolver = mock(ClientWorkspaceResolver.class);
            queue.setClientWorkspaceResolver(resolver);
            when(resolver.resolveWorkspaceId(source.getRequesterId())).thenReturn("shared");
            when(resolver.resolveCurrentWorkspaceId()).thenReturn("shared");
            when(resolver.resolveCurrentClientId()).thenReturn("another-client");
            assertReportHidden(queue);
            when(resolver.resolveCurrentClientId()).thenReturn(source.getRequesterId());
            when(resolver.resolveCurrentWorkspaceId()).thenReturn("elsewhere");
            assertReportHidden(queue);
            verifyNoInteractions(engine);
        } finally {
            queue.shutdownExecutor();
        }
    }

    @Test
    void onlyVisibleClientReceiptsWithAnObservationIdReadCompanionEvidence() {
        ScanJobStore store = mock(ScanJobStore.class);
        var queue = queue(store, mock(ActiveScanService.class));
        var instance = UUID.randomUUID();
        var session = UUID.randomUUID();
        var run = UUID.randomUUID();
        var old = new ScanJob("old", ScanJobType.CLIENT_SPIDER, Map.of(), CREATED, 1);
        var bound = new ScanJob("bound", ScanJobType.CLIENT_SPIDER, Map.of(), CREATED, 1);
        for (var job : List.of(old, bound)) {
            var origin = new ScanJob.AcceptanceOrigin(instance, session, job == bound ? run : null);
            job.beginLaunch(new ScanJob.LaunchAttempt(job.getId(), "issuer", CREATED, 0).withAcceptanceOrigin(origin));
            job.markRunning("7");
            job.markSucceeded(100);
            when(store.loadStrict(job.getId())).thenReturn(Optional.of(job));
        }
        when(store.loadEngineObservation(bound)).thenReturn(Optional.of(new ScanEngineObservation(
                instance, session, run, "clientSpider", "7", ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN,
                42, null, 1, CREATED, CREATED, "observer")));
        when(store.updateLaunchAttempt(eq("bound"), eq("bound"), eq(0L), any())).thenAnswer(call -> {
            UnaryOperator<ScanJob> correction = call.getArgument(3);
            return Optional.of(correction.apply(bound));
        });
        try {
            queue.setScanJobAccessBoundary(job -> true);
            assertThat(queue.getScanJobStatus("old"))
                    .contains("Status: STOPPED\nOutcome: UNCONFIRMED", "Progress: 100%")
                    .doesNotContain("Engine Observation", "Status: SUCCEEDED");
            assertThat(queue.getScanJobStatus("bound"))
                    .contains("Status: STOPPED\nOutcome: UNCONFIRMED", "Progress: 42%")
                    .doesNotContain("Status: SUCCEEDED", "Queue Status:");
            verify(store).loadStrict("old");
            verify(store).loadStrict("bound");
            verify(store).loadEngineObservation(bound);
            verify(store).updateLaunchAttempt(eq("bound"), eq("bound"), eq(0L), any());
            assertThat(bound.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
            assertThat(bound.getLastKnownProgress()).isEqualTo(42);
            verifyNoMoreInteractions(store);

            clearInvocations(store);
            queue.setScanJobAccessBoundary(job -> false);
            assertThatThrownBy(() -> queue.getScanJobStatus("bound")).isInstanceOf(IllegalArgumentException.class);
            verify(store).loadStrict("bound");
            verifyNoMoreInteractions(store);
        } finally {
            queue.shutdownExecutor();
        }
    }

    private static void assertReportHidden(ScanJobQueueService queue) {
        assertThatThrownBy(() -> queue.completedReportJob("source"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("No scan job found for ID: source");
    }

    @Test
    void matchingStopBlocksAnExportEvenBeforeTheFirstStatusRead() {
        var store = TestPostgresJobStore.freshStore();
        var engine = mock(ActiveScanService.class);
        var queue = queue(store, engine);
        try {
            var job = job("conflict");
            job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "issuer", CREATED, 0)
                    .withAcceptanceOrigin(TestPostgresJobStore.newOrigin()));
            job.markRunning("7");
            job.markSucceeded(100);
            store.upsertAll(List.of(job));
            TestPostgresJobStore.saveObservation(job, ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
            assertThatThrownBy(() -> queue.completedReportJob(job.getId()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("successfully completed");
            assertThat(queue.cancelScanJob(job.getId())).contains("already terminal with status STOPPED");
            assertThat(queue.getScanJobStatus(job.getId())).contains("Status: STOPPED", "Progress: 35%");
            verifyNoInteractions(engine);
        } finally {
            queue.shutdownExecutor();
        }
    }

    @Test
    void successfulStatusAloneCannotEstablishReportOwnership() {
        ScanJobStore store = mock(ScanJobStore.class);
        var queue = queue(store, mock(ActiveScanService.class));
        var job = new ScanJob("job", ScanJobType.ACTIVE_SCAN_AS_USER, Map.of(), CREATED, 1);
        when(store.loadStrict("job")).thenReturn(Optional.of(job));
        try {
            job.markRunning("7");
            job.markSucceeded(100);
            assertThatThrownBy(() -> queue.completedReportJob("job")).hasMessageContaining("launch receipt");
            job.restoreLaunchAttempt(new ScanJob.LaunchAttempt("attempt", "legacy-unverified", CREATED, 0));
            assertThatThrownBy(() -> queue.completedReportJob("job")).hasMessageContaining("launch receipt");

            job.restoreLaunchAttempt(new ScanJob.LaunchAttempt("attempt", "controller", CREATED, 0));
            assertThat(queue.completedReportJob("job")).isSameAs(job);
            for (String id : List.of("07", "-1", "2147483648")) {
                job.markRunning(id);
                job.markSucceeded(100);
                assertThatThrownBy(() -> queue.completedReportJob("job")).hasMessageContaining("launch receipt");
            }
            job.markRunning("7");
            job.requestCancellation(CREATED, CREATED.plusSeconds(5));
            job.markSucceeded(100);
            assertThatThrownBy(() -> queue.completedReportJob("job")).hasMessageContaining("successfully completed");
        } finally {
            queue.shutdownExecutor();
        }
    }

    private static ScanJob job(String id) {
        return new ScanJob(id, ScanJobType.ACTIVE_SCAN, Map.of(), CREATED, 1);
    }

    private static ScanJobQueueService queue(ScanJobStore store, ActiveScanService engine) {
        return new ScanJobQueueService(engine, mock(SpiderScanService.class), mock(UrlValidationService.class),
                new ScanLimitProperties(), 1, false, store);
    }
}
