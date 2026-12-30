package mcp.server.zap.core.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.model.ResolvedScanStatus.ControlState;
import mcp.server.zap.core.model.ResolvedScanStatus.DisplayStatus;
import mcp.server.zap.core.model.ResolvedScanStatus.Outcome;
import mcp.server.zap.core.model.ResolvedScanStatus.ProgressMode;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;

class ResolvedScanStatusTest {
    private static final Instant NOW = Instant.parse("2026-12-25T04:00:00Z");

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = {"ACTIVE_SCAN", "ACTIVE_SCAN_AS_USER", "SPIDER_SCAN", "SPIDER_SCAN_AS_USER"})
    void onlyAnExactStopOverridesApparentSuccessEvenWhenTheStopWasBuffered(ScanJobType type) {
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var job = new ScanJob("conflict", type, Map.of(), NOW.minusSeconds(120), 2);
        job.beginLaunch(new ScanJob.LaunchAttempt("launch", "node", NOW.minusSeconds(100), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        String component = ScanEngineObservation.expectedComponent(type);
        var stop = stopped(origin, component, "7", 35, NOW);
        assertThat(ResolvedScanStatus.resolve(job, stop, NOW).status()).isEqualTo(DisplayStatus.STOPPED);
        job.markSucceeded(100);
        for (Integer pct : new Integer[]{0, 35, 100, null}) {
            var resolved = ResolvedScanStatus.resolve(job, stopped(origin, component, "7", pct, NOW), NOW);
            assertThat(resolved.status()).isEqualTo(DisplayStatus.STOPPED);
            assertThat(resolved.outcome()).isEqualTo(Outcome.UNCONFIRMED);
            assertThat(resolved.progressPercent()).isEqualTo(pct);
            assertThat(resolved.controlState()).isEqualTo(ControlState.RELEASED);
        }
        for (var other : List.of(
                stopped(origin, component, "8", 35, NOW),
                stopped(origin, "clientSpider", "7", 35, NOW),
                stopped(origin, component, "7", 35, NOW.plusSeconds(1)),
                stopped(new ScanJob.AcceptanceOrigin(origin.instanceId(), origin.sessionId(), UUID.randomUUID()),
                        component, "7", 35, NOW))) {
            assertThat(ResolvedScanStatus.resolve(job, other, NOW).status()).isEqualTo(DisplayStatus.SUCCEEDED);
        }
        job.markFailed("recorded failure");
        assertThat(ResolvedScanStatus.resolve(job, stop, NOW).status()).isEqualTo(DisplayStatus.FAILED);
        job.markCancelled();
        assertThat(ResolvedScanStatus.resolve(job, stop, NOW).status()).isEqualTo(DisplayStatus.CANCELLED);
    }

    @Test
    void stopWithoutAMeasurementClearsEarlierProgressOnBothObservationPaths() {
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var job = new ScanJob("stop", ScanJobType.ACTIVE_SCAN, Map.of(), NOW.minusSeconds(60), 2);
        job.beginLaunch(new ScanJob.LaunchAttempt("launch", "node", NOW.minusSeconds(30), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        job.updateProgress(35);
        var unknown = stopped(origin, "ascan", "7", null, NOW);
        var zero = stopped(origin, "ascan", "7", 0, NOW);
        assertThat(job.applyObservedEnd(unknown, NOW)).isTrue();
        assertThat(ResolvedScanStatus.resolve(job, null, NOW).progressPercent()).isNull();

        job.markSucceeded(100);
        job.correctObservedStop(unknown, NOW);
        assertThat(ResolvedScanStatus.resolve(job, null, NOW).progressPercent()).isNull();
        assertThat(job.needsStopCorrection(unknown, NOW)).isFalse();
        assertThat(job.needsStopCorrection(zero, NOW)).isTrue();
        job.correctObservedStop(zero, NOW);
        assertThat(ResolvedScanStatus.resolve(job, null, NOW).progressPercent()).isZero();
        assertThat(job.needsStopCorrection(zero, NOW)).isFalse();
        assertThat(job.needsStopCorrection(unknown, NOW)).isTrue();
    }

    @Test
    void jsonKeepsOneNullableProgressFieldAndNeverLeaksTheStorageDefault() {
        var mapper = new ObjectMapper();
        var job = new ScanJob("json", ScanJobType.ACTIVE_SCAN, Map.of(), NOW, 1);
        job.markRunning("7");
        job.updateProgress(0);
        var zero = mapper.valueToTree(job);
        assertThat(zero.path("lastKnownProgress").isInt()).isTrue();
        assertThat(zero.path("lastKnownProgress").asInt()).isZero();
        assertThat(zero.has("lastKnownProgressPercent")).isFalse();
        assertThat(zero.has("zeroProgressMeasured")).isFalse();
        assertThat(zero.has("updatedAt")).isFalse();

        job.updateProgress(50);
        job.markStopped(null);
        assertThat(mapper.valueToTree(job).path("lastKnownProgress").isNull()).isTrue();
    }

    @Test
    void measuredZeroSurvivesLossOfTrackingButDoesNotCarryOverToAnotherAttempt() {
        var job = new ScanJob("retry", ScanJobType.SPIDER_SCAN, Map.of(), NOW, 2);
        job.markRunning("7");
        job.updateProgress(0);
        job.markTrackingLost();
        assertThat(ResolvedScanStatus.resolve(job, null, NOW).progressPercent()).isZero();
        job.markQueuedForRetry(NOW.plusSeconds(1), "retry");
        job.markRunning("8");
        job.markTrackingLost();
        assertThat(ResolvedScanStatus.resolve(job, null, NOW).progressPercent()).isNull();
    }

    private ScanEngineObservation stopped(ScanJob.AcceptanceOrigin origin, String component, String nativeId,
                                          Integer progress, Instant recorded) {
        return new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                component, nativeId, EngineState.STOPPED_OUTCOME_UNKNOWN, progress, null, 3,
                NOW.minusSeconds(60), recorded, "observer");
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = {"ACTIVE_SCAN", "ACTIVE_SCAN_AS_USER", "SPIDER_SCAN", "SPIDER_SCAN_AS_USER"})
    void activeAndHttpSpiderSucceededMapsToConfirmedComplete(ScanJobType type) {
        ScanJob job = new ScanJob("ok-" + type, type, Map.of(), NOW.minusSeconds(30), 2);
        job.markRunning("7");
        job.markSucceeded(100);

        ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, null, NOW);
        assertThat(resolved.status()).isEqualTo(DisplayStatus.SUCCEEDED);
        assertThat(resolved.outcome()).isEqualTo(Outcome.CONFIRMED_COMPLETE);
        assertThat(resolved.controlState()).isEqualTo(ControlState.RELEASED);
        assertThat(resolved.progressPercent()).isEqualTo(100);
        assertThat(resolved.progressMode()).isEqualTo(ProgressMode.PERCENTAGE);
        assertThat(resolved.projectedFromObservation()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = {"CLIENT_SPIDER", "AJAX_SPIDER"})
    void browserCrawlersMapStoppedAndLegacySucceededUniformlyToStoppedUnconfirmed(ScanJobType type) {
        ScanJob stopped = new ScanJob("stopped-" + type, type, Map.of(), NOW.minusSeconds(30), 2);
        stopped.markRunning(type == ScanJobType.AJAX_SPIDER ? "ajax-spider:1" : "7");
        stopped.markStopped(100);

        ScanJob legacySucceeded = new ScanJob("legacy-" + type, type, Map.of(), NOW.minusSeconds(30), 2);
        legacySucceeded.markRunning(type == ScanJobType.AJAX_SPIDER ? "ajax-spider:2" : "8");
        legacySucceeded.markSucceeded(100);

        for (ScanJob job : java.util.List.of(stopped, legacySucceeded)) {
            ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, null, NOW);
            assertThat(resolved.status()).isEqualTo(DisplayStatus.STOPPED);
            assertThat(resolved.outcome()).isEqualTo(Outcome.UNCONFIRMED);
            assertThat(resolved.controlState()).isEqualTo(ControlState.RELEASED);
            assertThat(resolved.projectedFromObservation()).isFalse();
            if (type == ScanJobType.AJAX_SPIDER) {
                assertThat(resolved.progressPercent()).isNull();
                assertThat(resolved.progressMode()).isEqualTo(ProgressMode.UNAVAILABLE_AJAX);
            } else {
                assertThat(resolved.progressPercent()).isEqualTo(100);
                assertThat(resolved.progressMode()).isEqualTo(ProgressMode.PERCENTAGE);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void heldJobsProjectFreshRunningAndTerminalObservationsUniformlyAcrossAllScanTypes(ScanJobType type) {
        UUID instanceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        String component = ScanEngineObservation.expectedComponent(type);
        boolean ajax = type == ScanJobType.AJAX_SPIDER;
        String scanId = ajax ? "ajax-spider:9" : "9";

        ScanJob held = new ScanJob("held-" + type, type, Map.of(), NOW.minusSeconds(60), 2);
        held.beginLaunch(new ScanJob.LaunchAttempt("attempt-1", "mcp-a", NOW.minusSeconds(59), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        held.markRunning(scanId);
        held.markLaunchUnknown("Launch owner is no longer live");

        // Fresh RUNNING observation projects RUNNING + HELD_OWNERSHIP_UNRESOLVED for all 4 families.
        ScanEngineObservation running = new ScanEngineObservation(
                instanceId, sessionId, runId, component, ajax ? null : scanId,
                EngineState.RUNNING, ajax ? null : 58, null, 2L, NOW.minusSeconds(2), NOW.minusSeconds(1), "obs");
        ResolvedScanStatus runningView = ResolvedScanStatus.resolve(held, running, NOW);
        assertThat(runningView.status()).isEqualTo(DisplayStatus.RUNNING);
        assertThat(runningView.outcome()).isEqualTo(Outcome.NONE);
        assertThat(runningView.controlState()).isEqualTo(ControlState.HELD_OWNERSHIP_UNRESOLVED);
        assertThat(runningView.projectedFromObservation()).isTrue();
        assertThat(runningView.progressPercent()).isEqualTo(ajax ? null : 58);

        // Terminal STOPPED_OUTCOME_UNKNOWN projects STOPPED + UNCONFIRMED + HELD for all 4 families.
        ScanEngineObservation stopped = new ScanEngineObservation(
                instanceId, sessionId, runId, component, ajax ? null : scanId,
                EngineState.STOPPED_OUTCOME_UNKNOWN, ajax ? null : 71, null, 3L, NOW.minusSeconds(2), NOW.minusSeconds(1), "obs");
        ResolvedScanStatus stoppedView = ResolvedScanStatus.resolve(held, stopped, NOW);
        assertThat(stoppedView.status()).isEqualTo(DisplayStatus.STOPPED);
        assertThat(stoppedView.outcome()).isEqualTo(Outcome.UNCONFIRMED);
        assertThat(stoppedView.controlState()).isEqualTo(ControlState.HELD_OWNERSHIP_UNRESOLVED);
        assertThat(stoppedView.projectedFromObservation()).isTrue();
        assertThat(stoppedView.progressPercent()).isEqualTo(ajax ? null : 71);

        // Terminal FINISHED (for non-browser engines) projects FINISHED + CONFIRMED_COMPLETE + HELD (never SUCCEEDED).
        if (!type.hasUnconfirmedNativeStop()) {
            ScanEngineObservation finished = new ScanEngineObservation(
                    instanceId, sessionId, runId, component, scanId,
                    EngineState.FINISHED, 100, null, 4L, NOW.minusSeconds(2), NOW.minusSeconds(1), "obs");
            ResolvedScanStatus finishedView = ResolvedScanStatus.resolve(held, finished, NOW);
            assertThat(finishedView.status()).isEqualTo(DisplayStatus.FINISHED);
            assertThat(finishedView.outcome()).isEqualTo(Outcome.CONFIRMED_COMPLETE);
            assertThat(finishedView.controlState()).isEqualTo(ControlState.HELD_OWNERSHIP_UNRESOLVED);
            assertThat(finishedView.projectedFromObservation()).isTrue();
            assertThat(finishedView.progressPercent()).isEqualTo(100);
        }

        // MISSING observation never projects RUNNING or terminal status.
        ScanEngineObservation missing = new ScanEngineObservation(
                instanceId, sessionId, runId, component, ajax ? null : scanId,
                EngineState.MISSING, ajax ? null : 58, null, 5L, NOW.minusSeconds(2), NOW.minusSeconds(1), "obs");
        ResolvedScanStatus missingView = ResolvedScanStatus.resolve(held, missing, NOW);
        assertThat(missingView.status()).isEqualTo(DisplayStatus.START_OUTCOME_UNKNOWN);
        assertThat(missingView.projectedFromObservation()).isFalse();
        assertThat(missingView.progressMode()).isEqualTo(ProgressMode.UNKNOWN_HELD);

        // Requesting a stop preserves the last verified running view and the slot.
        if (!ajax) {
            held.requestCancellation(NOW, NOW.plusSeconds(30));
            assertThat(ResolvedScanStatus.resolve(held, running, NOW)).isEqualTo(runningView);
        }
    }

    @Test
    void trackingLostAndOperatorConfirmedStopPreserveUnconfirmedOutcome() {
        ScanJob job = new ScanJob("lost", ScanJobType.ACTIVE_SCAN, Map.of(), NOW.minusSeconds(60), 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-1", "mcp-a", NOW.minusSeconds(59), 0));
        job.markRunning("7");
        job.updateProgress(33);
        job.markTrackingLost();

        ResolvedScanStatus lost = ResolvedScanStatus.resolve(job, null, NOW);
        assertThat(lost.status()).isEqualTo(DisplayStatus.TRACKING_LOST);
        assertThat(lost.outcome()).isEqualTo(Outcome.UNCONFIRMED);
        assertThat(lost.controlState()).isEqualTo(ControlState.TRACKING_LOST);
        assertThat(lost.progressPercent()).isEqualTo(33);

        job.confirmTrackingLostStopped(new ScanJob.StopConfirmation("op-1", "Verified stopped on ZAP"));
        ResolvedScanStatus confirmed = ResolvedScanStatus.resolve(job, null, NOW);
        assertThat(confirmed.status()).isEqualTo(DisplayStatus.CANCELLED);
        assertThat(confirmed.outcome()).isEqualTo(Outcome.UNCONFIRMED);
        assertThat(confirmed.controlState()).isEqualTo(ControlState.RELEASED);
        assertThat(confirmed.progressMode()).isEqualTo(ProgressMode.LAST_KNOWN_OR_UNKNOWN);
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, mode = EnumSource.Mode.EXCLUDE, names = "AJAX_SPIDER")
    void heldRunShowsObservedProgressUntilEitherClockGoesStale(ScanJobType type) {
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var job = new ScanJob("held", type, Map.of(), NOW.minusSeconds(90), 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "worker", NOW.minusSeconds(80), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        job.updateProgress(35);
        job.markTrackingLost();

        Instant cutoff = NOW.minusSeconds(15);
        for (Integer percent : new Integer[] {0, 82, 100, null}) {
            var sample = running(job, origin, percent, cutoff, NOW);
            var fresh = ResolvedScanStatus.resolve(job, sample, NOW);
            assertThat(fresh.status()).isEqualTo(DisplayStatus.RUNNING);
            assertThat(fresh.progressPercent()).isEqualTo(percent);
            assertThat(fresh.outcome()).isEqualTo(Outcome.NONE);
            assertThat(fresh.controlState()).isEqualTo(ControlState.TRACKING_LOST);
            assertThat(fresh.projectedFromObservation()).isTrue();

            for (var aged : List.of(sample, running(job, origin, percent, NOW, cutoff))) {
                var stale = ResolvedScanStatus.resolve(job, aged, NOW.plusNanos(1));
                assertThat(stale.status()).isEqualTo(DisplayStatus.TRACKING_LOST);
                assertThat(stale.controlState()).isEqualTo(ControlState.TRACKING_LOST);
                assertThat(stale.outcome()).isEqualTo(Outcome.UNCONFIRMED);
                assertThat(stale.progressMode()).isEqualTo(ProgressMode.LAST_KNOWN_OR_UNKNOWN);
                assertThat(stale.progressPercent()).isEqualTo(percent == null ? 35 : percent);
                assertThat(stale.projectedFromObservation()).isFalse();
            }
        }

        var other = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), origin.sessionId(), origin.observationRunId());
        for (var invalid : List.of(running(job, other, 97, NOW, NOW),
                running(job, origin, 97, NOW.plusNanos(1), NOW),
                running(job, origin, 97, NOW, NOW.plusNanos(1)))) {
            var held = ResolvedScanStatus.resolve(job, invalid, NOW);
            assertThat(held.status()).isEqualTo(DisplayStatus.TRACKING_LOST);
            assertThat(held.progressPercent()).isEqualTo(35);
        }
        assertThat(job.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        assertThat(job.getLastKnownProgress()).isEqualTo(35);
    }

    private static ScanEngineObservation running(ScanJob job, ScanJob.AcceptanceOrigin origin, Integer progress,
                                                  Instant source, Instant recorded) {
        return new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                ScanEngineObservation.expectedComponent(job.getType()), "7", EngineState.RUNNING,
                progress, null, 2, source, recorded, "observer");
    }
}
