package mcp.server.zap.core.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import org.junit.jupiter.api.Test;

class ScanEngineObservationTest {
    private static final Instant NOW = Instant.parse("2026-12-20T12:00:30Z");

    @Test
    void matchesExactFiveTupleForHttpClientAndAjaxAndRejectsAnyMismatch() {
        UUID instanceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();

        ScanJob httpJob = jobWithOrigin(ScanJobType.SPIDER_SCAN, "7", instanceId, sessionId, runId);
        ScanEngineObservation httpObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 45, null, 3L, NOW.minusSeconds(2), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(httpObs.matches(httpJob)).isTrue();

        // Reject mismatched instance, session, runId, component, nativeScanId.
        assertThat(new ScanEngineObservation(
                UUID.randomUUID(), sessionId, runId, "spider", "7",
                EngineState.RUNNING, 45, null, 3L, NOW, NOW, "mcp_zap_observer").matches(httpJob)).isFalse();
        assertThat(new ScanEngineObservation(
                instanceId, UUID.randomUUID(), runId, "spider", "7",
                EngineState.RUNNING, 45, null, 3L, NOW, NOW, "mcp_zap_observer").matches(httpJob)).isFalse();
        assertThat(new ScanEngineObservation(
                instanceId, sessionId, UUID.randomUUID(), "spider", "7",
                EngineState.RUNNING, 45, null, 3L, NOW, NOW, "mcp_zap_observer").matches(httpJob)).isFalse();
        assertThat(new ScanEngineObservation(
                instanceId, sessionId, runId, "clientSpider", "7",
                EngineState.RUNNING, 45, null, 3L, NOW, NOW, "mcp_zap_observer").matches(httpJob)).isFalse();
        assertThat(new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "8",
                EngineState.RUNNING, 45, null, 3L, NOW, NOW, "mcp_zap_observer").matches(httpJob)).isFalse();

        // Client Spider exact match.
        ScanJob clientJob = jobWithOrigin(ScanJobType.CLIENT_SPIDER, "2", instanceId, sessionId, runId);
        ScanEngineObservation clientObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "clientSpider", "2",
                EngineState.STOPPED_OUTCOME_UNKNOWN, 100, null, 5L, NOW, NOW, "mcp_zap_observer");
        assertThat(clientObs.matches(clientJob)).isTrue();

        // Active Scan exact match (both standard and as-user).
        ScanJob activeJob = jobWithOrigin(ScanJobType.ACTIVE_SCAN, "11", instanceId, sessionId, runId);
        ScanJob activeUserJob = jobWithOrigin(ScanJobType.ACTIVE_SCAN_AS_USER, "11", instanceId, sessionId, runId);
        ScanEngineObservation activeObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "ascan", "11",
                EngineState.FINISHED, 100, null, 6L, NOW, NOW, "mcp_zap_observer");
        assertThat(activeObs.matches(activeJob)).isTrue();
        assertThat(activeObs.matches(activeUserJob)).isTrue();
        assertThat(activeObs.matches(httpJob)).isFalse();

        // Browser crawlers cannot construct confirmed FINISHED observations.
        assertThatThrownBy(() -> new ScanEngineObservation(
                instanceId, sessionId, runId, "clientSpider", "2",
                EngineState.FINISHED, 100, null, 5L, NOW, NOW, "mcp_zap_observer"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScanEngineObservation(
                instanceId, sessionId, runId, "ajaxSpider", null,
                EngineState.FINISHED, null, null, 5L, NOW, NOW, "mcp_zap_observer"))
                .isInstanceOf(IllegalArgumentException.class);

        // AJAX Spider exact match requires null nativeScanId AND null progressPercent.
        ScanJob ajaxJob = jobWithOrigin(ScanJobType.AJAX_SPIDER, "ajax-spider:local", instanceId, sessionId, runId);
        ScanEngineObservation validAjax = new ScanEngineObservation(
                instanceId, sessionId, runId, "ajaxSpider", null,
                EngineState.RUNNING, null, 12, 2L, NOW, NOW, "mcp_zap_observer");
        assertThat(validAjax.matches(ajaxJob)).isTrue();

        ScanEngineObservation ajaxWithNativeId = new ScanEngineObservation(
                instanceId, sessionId, runId, "ajaxSpider", "0",
                EngineState.RUNNING, null, 12, 2L, NOW, NOW, "mcp_zap_observer");
        assertThat(ajaxWithNativeId.matches(ajaxJob)).isFalse();

        ScanEngineObservation ajaxWithInventedPercent = new ScanEngineObservation(
                instanceId, sessionId, runId, "ajaxSpider", null,
                EngineState.RUNNING, 50, 12, 2L, NOW, NOW, "mcp_zap_observer");
        assertThat(ajaxWithInventedPercent.matches(ajaxJob)).isFalse();

        // Old receipt without observationRunId never matches.
        ScanJob oldReceiptJob = jobWithOrigin(ScanJobType.SPIDER_SCAN, "7", instanceId, sessionId, null);
        assertThat(httpObs.matches(oldReceiptJob)).isFalse();
    }

    @Test
    void freshnessUsesBothSourceSampleTimeAndDbRecordedTime() {
        UUID instanceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();

        // Fresh live sample: both sourceObservedAt and dbRecordedAt are recent.
        var fresh = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.RUNNING, 40, null, 2L, NOW.minusSeconds(3), NOW.minusSeconds(2), "mcp_zap_observer");
        assertThat(fresh.formatFreshness(NOW, Duration.ofSeconds(15))).isEqualTo("fresh");

        // Buffered old sample flushed after a DB outage: dbRecordedAt is 1s ago, but sourceObservedAt is 25s ago -> STALE!
        var bufferedStale = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.RUNNING, 40, null, 2L, NOW.minusSeconds(25), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(bufferedStale.formatFreshness(NOW, Duration.ofSeconds(15)))
                .isEqualTo("stale (25s since source sample)");
        ScanJob job = jobWithOrigin(ScanJobType.SPIDER_SCAN, "1", instanceId, sessionId, runId);
        assertThat(bufferedStale.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();
        Instant cutoff = bufferedStale.dbRecordedAt().plus(ScanEngineObservation.DEFAULT_STALE_AFTER);
        assertThat(bufferedStale.blocksStopConfirmation(job, cutoff)).isTrue();
        assertThat(bufferedStale.blocksStopConfirmation(job, cutoff.plusNanos(1))).isFalse();

        // Terminal sample without significant flush lag.
        var terminal = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.FINISHED, 100, null, 5L, NOW.minusSeconds(20), NOW.minusSeconds(19), "mcp_zap_observer");
        assertThat(terminal.formatFreshness(NOW, Duration.ofSeconds(15))).isEqualTo("terminal");

        // Terminal sample flushed after a long DB outage notes buffered flush delay.
        var terminalBuffered = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.FINISHED, 100, null, 5L, NOW.minusSeconds(30), NOW.minusSeconds(2), "mcp_zap_observer");
        assertThat(terminalBuffered.formatFreshness(NOW, Duration.ofSeconds(15)))
                .isEqualTo("terminal (buffered flush delay: 28s)");

        // Stale DB arrival even with recent source sample is also stale (not fresh).
        var staleDb = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.RUNNING, 40, null, 2L, NOW.minusSeconds(2), NOW.minusSeconds(20), "mcp_zap_observer");
        assertThat(staleDb.formatFreshness(NOW, Duration.ofSeconds(15)))
                .isEqualTo("stale (20s since database record)");
        assertThat(staleDb.isCurrentRunning(NOW, Duration.ofSeconds(15))).isFalse();

        // Future sourceObservedAt OR future dbRecordedAt must be flagged invalid and NEVER pass isCurrentRunning!
        var futureSource = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.RUNNING, 40, null, 2L, NOW.plusSeconds(1), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(futureSource.hasFutureTimestamp(NOW)).isTrue();
        assertThat(futureSource.isCurrentRunning(NOW, Duration.ofSeconds(15))).isFalse();
        assertThat(futureSource.formatFreshness(NOW, Duration.ofSeconds(15)))
                .isEqualTo("invalid (future timestamp)");

        var futureDb = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.RUNNING, 40, null, 2L, NOW.minusSeconds(1), NOW.plusSeconds(1), "mcp_zap_observer");
        assertThat(futureDb.hasFutureTimestamp(NOW)).isTrue();
        assertThat(futureDb.isCurrentRunning(NOW, Duration.ofSeconds(15))).isFalse();
        assertThat(futureDb.formatFreshness(NOW, Duration.ofSeconds(15)))
                .isEqualTo("invalid (future timestamp)");

        var futureTerminal = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "1",
                EngineState.FINISHED, 100, null, 5L, NOW.plusSeconds(10), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(futureTerminal.formatFreshness(NOW, Duration.ofSeconds(15)))
                .isEqualTo("invalid (future timestamp)");
    }

    @Test
    void isCurrentRunningForRequiresExactMatchAndNonFutureFreshRunningSample() {
        UUID instanceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        ScanJob job = jobWithOrigin(ScanJobType.SPIDER_SCAN, "7", instanceId, sessionId, runId);

        var validRunning = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.minusSeconds(2), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(validRunning.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isTrue();

        // Exact 15-second freshness boundary: inclusive at 15s, stale at 15s + 1ns for both source and DB timestamps.
        var exactBoundarySource = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.minusSeconds(15), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(exactBoundarySource.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isTrue();
        assertThat(exactBoundarySource.formatFreshness(NOW, Duration.ofSeconds(15))).isEqualTo("fresh");

        var justPastBoundarySource = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.minusSeconds(15).minusNanos(1), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(justPastBoundarySource.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();
        assertThat(justPastBoundarySource.formatFreshness(NOW, Duration.ofSeconds(15))).startsWith("stale");

        var exactBoundaryDb = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.minusSeconds(1), NOW.minusSeconds(15), "mcp_zap_observer");
        assertThat(exactBoundaryDb.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isTrue();
        assertThat(exactBoundaryDb.formatFreshness(NOW, Duration.ofSeconds(15))).isEqualTo("fresh");

        var justPastBoundaryDb = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.minusSeconds(1), NOW.minusSeconds(15).minusNanos(1), "mcp_zap_observer");
        assertThat(justPastBoundaryDb.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();
        assertThat(justPastBoundaryDb.formatFreshness(NOW, Duration.ofSeconds(15))).startsWith("stale");

        var stale = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.minusSeconds(16), NOW.minusSeconds(1), "mcp_zap_observer");
        assertThat(stale.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();

        var futureSource = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.plusMillis(1), NOW, "mcp_zap_observer");
        assertThat(futureSource.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();

        var futureDb = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW, NOW.plusMillis(1), "mcp_zap_observer");
        assertThat(futureDb.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();

        var missing = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.MISSING, 42, null, 5L, NOW.minusSeconds(1), NOW, "mcp_zap_observer");
        assertThat(missing.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();

        var finished = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.FINISHED, 100, null, 6L, NOW.minusSeconds(1), NOW, "mcp_zap_observer");
        assertThat(finished.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();

        var stoppedUnknown = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                EngineState.STOPPED_OUTCOME_UNKNOWN, 50, null, 6L, NOW.minusSeconds(1), NOW, "mcp_zap_observer");
        assertThat(stoppedUnknown.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();

        var mismatchedRun = new ScanEngineObservation(
                instanceId, sessionId, UUID.randomUUID(), "spider", "7",
                EngineState.RUNNING, 42, null, 4L, NOW.minusSeconds(1), NOW, "mcp_zap_observer");
        assertThat(mismatchedRun.isCurrentRunningFor(job, NOW, Duration.ofSeconds(15))).isFalse();
    }

    @Test
    void rejectsInvalidSequenceProgressAndActivityBounds() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> new ScanEngineObservation(
                id, id, id, "spider", "1", EngineState.RUNNING, 10, null, 0L, NOW, NOW, "role"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScanEngineObservation(
                id, id, id, "spider", "1", EngineState.RUNNING, 101, null, 1L, NOW, NOW, "role"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScanEngineObservation(
                id, id, id, "ajaxSpider", null, EngineState.RUNNING, null, -1, 1L, NOW, NOW, "role"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ScanJob jobWithOrigin(ScanJobType type, String scanId,
                                         UUID instanceId, UUID sessionId, UUID runId) {
        ScanJob job = new ScanJob("job-1", type, Map.of(), NOW.minusSeconds(30), 2);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-1", "controller-a", NOW.minusSeconds(29), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        job.markRunning(scanId);
        return job;
    }
}
