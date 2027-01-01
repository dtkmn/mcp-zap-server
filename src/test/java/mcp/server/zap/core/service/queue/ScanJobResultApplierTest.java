package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ResolvedScanStatus;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class ScanJobResultApplierTest {

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void observedStopSurvivesNativeHundredInEitherOrderAndStoreReopen(ScanJobType type) {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);
        Integer pct = type == ScanJobType.AJAX_SPIDER ? null : 35;
        for (boolean delayed : List.of(false, true)) {
            ScanJob job = observedJob("stop-" + delayed, type);
            store.upsertAll(List.of(job));
            var hundred = ScanJobPollResult.success(pollTarget(job), 100);
            if (delayed) {
                applier.applyPollResult(hundred, Instant.now().plusSeconds(30));
                var pending = store.loadStrict(job.getId()).orElseThrow();
                assertThat(pending.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(pending.getClaimOwnerId()).isEqualTo("node-a");
                assertThat(pending.getLastKnownProgress()).isLessThan(100);
            }
            TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, pct);
            applier.applyPollResult(hundred, Instant.now().plusSeconds(30));
            var reader = TestPostgresJobStore.sameDatabaseStore();
            ScanJob stored = reader.loadStrict(job.getId()).orElseThrow();
            assertThat(stored.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
            assertThat(stored.getClaimOwnerId()).isNull();
            assertThat(stored.getLastKnownProgress()).isEqualTo(pct == null ? 0 : pct);
            assertThat(stored.getLastKnownProgressPercent()).isEqualTo(pct);
            assertThat(ResolvedScanStatus.resolve(stored, null, Instant.now()).progressPercent()).isEqualTo(pct);
            var view = ResolvedScanStatus.resolve(stored, reader.loadEngineObservation(stored).orElseThrow(), Instant.now());
            assertThat(view.outcome()).isEqualTo(ResolvedScanStatus.Outcome.UNCONFIRMED);
            assertThat(view.progressPercent()).isEqualTo(pct);
        }
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE_SCAN,RUNNING,RUNNING", "ACTIVE_SCAN,FINISHED,SUCCEEDED",
            "ACTIVE_SCAN,MISSING,TRACKING_LOST", "SPIDER_SCAN,CANCELLED,RUNNING",
            "SPIDER_SCAN,INTERRUPTED,INTERRUPTED"})
    void onlyAffirmativeCompletionCanConfirmAnObservedRunAtNativeHundred(
            ScanJobType type, EngineState state, ScanJobStatus expected) {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("terminal", type);
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, state, state == EngineState.FINISHED ? 100 : 42);
        resultApplier(store, "node-a", 3, 2).applyPollResult(
                ScanJobPollResult.success(pollTarget(job), 100), Instant.now().plusSeconds(30));
        var result = store.loadStrict(job.getId()).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(expected);
        if (expected == ScanJobStatus.SUCCEEDED) {
            assertThat(result.getLastKnownProgress()).isEqualTo(100);
        } else {
            assertThat(result.getLastKnownProgress()).isLessThan(100);
        }
        if (expected == ScanJobStatus.RUNNING) {
            assertThat(result.getClaimOwnerId()).isEqualTo("node-a");
            assertThat(result.getClaimFenceId()).isEqualTo(job.getClaimFenceId());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inFlightClientPollCannotReplaceAStopRequestWithCancellationOrTrackingLoss(boolean lost) {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("pending-client", ScanJobType.CLIENT_SPIDER);
        var target = pollTarget(job);
        Instant now = Instant.now();
        job.requestCancellation(now, now.plusSeconds(30));
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, 35);
        var stale = lost ? ScanJobPollResult.trackingLost(target) : ScanJobPollResult.success(target, 100);
        resultApplier(store, "node-a", 3, 2).applyPollResult(stale, now.plusSeconds(30));

        var pending = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, pending.getStatus());
        assertTrue(pending.isCancellationPending());
        assertThat(pending.getLastKnownProgress()).isLessThan(100);
        assertEquals(job.getClaimFenceId(), pending.getClaimFenceId());
    }

    @Test
    void aStopAfterUnconfirmedCancellationDoesNotProveTheRequestSucceeded() {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("unconfirmed-stop", ScanJobType.CLIENT_SPIDER);
        job.requestCancellation(Instant.now().minusSeconds(60), Instant.now().minusSeconds(30));
        job.scheduleCancellationRetry(null, "Cancellation unconfirmed");
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        resultApplier(store, "node-a", 3, 2).applyPollResult(
                ScanJobPollResult.success(pollTarget(job), 100), Instant.now().plusSeconds(30));
        var stopped = store.loadStrict(job.getId()).orElseThrow();
        assertThat(stopped.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
        assertThat(stopped.getLastKnownProgress()).isEqualTo(35);
    }

    private ScanJob observedJob(String id, ScanJobType type) {
        var job = runningJob(id, type, 3, type == ScanJobType.AJAX_SPIDER ? "ajax-spider:1" : "7");
        return job.restoreLaunchAttempt(new ScanJob.LaunchAttempt("attempt-" + id, "node-a", Instant.now(), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())));
    }

    @ParameterizedTest
    @CsvSource({"true,STOPPED_OUTCOME_UNKNOWN,35,STOPPED", "true,FINISHED,100,SUCCEEDED",
            "true,INTERRUPTED,35,INTERRUPTED", "false,INTERRUPTED,35,INTERRUPTED",
            "false,STOPPED_OUTCOME_UNKNOWN,35,STOPPED", "false,FINISHED,100,SUCCEEDED",
            "true,RUNNING,28,TRACKING_LOST", "false,RUNNING,28,RUNNING"})
    void aReplacedOrUnavailableEndpointCannotEraseTheOriginalSessionsTerminalEvidence(
            boolean lost, EngineState state, int percent, ScanJobStatus expected) {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("original", ScanJobType.ACTIVE_SCAN);
        job.updateProgress(28);
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, state, percent);
        var applier = resultApplier(store, "node-a", 3, 2);
        try (var safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class))) {
            applier.setLaunchSafety(safety);
            var result = lost ? ScanJobPollResult.trackingLost(pollTarget(job))
                    : ScanJobPollResult.failure(pollTarget(job), "instance unavailable");
            applier.applyPollResult(result, Instant.now().plusSeconds(30));
        }
        var stored = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(expected, stored.getStatus());
        assertEquals(percent, stored.getLastKnownProgress());
        assertEquals(job.acceptanceOrigin(), stored.acceptanceOrigin());
    }

    @Test
    void aClaimAndNativeNumberCannotAuthorizeAPollForADifferentOrigin() {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("job-7", ScanJobType.ACTIVE_SCAN);
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.FINISHED, 100);
        var applier = resultApplier(store, "node-a", 3, 2);
        var origin = job.acceptanceOrigin();
        for (var stale : new ScanJob.AcceptanceOrigin[] {
                null,
                new ScanJob.AcceptanceOrigin(UUID.randomUUID(), origin.sessionId(), origin.observationRunId()),
                new ScanJob.AcceptanceOrigin(origin.instanceId(), UUID.randomUUID(), origin.observationRunId()),
                new ScanJob.AcceptanceOrigin(origin.instanceId(), origin.sessionId(), UUID.randomUUID())}) {
            var other = new ScanJobPollTarget(job.getId(), job.getType(), "7", ScanJobClaimToken.from(job), stale);
            applier.applyPollResult(ScanJobPollResult.success(other, 100), Instant.now().plusSeconds(30));
            assertThat(store.loadStrict(job.getId()).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.RUNNING);
        }
        applier.applyPollResult(ScanJobPollResult.success(pollTarget(job), 100), Instant.now().plusSeconds(30));
        assertThat(store.loadStrict(job.getId()).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.SUCCEEDED);
    }

    @Test
    void marksRunningJobSucceededWhenPollCompletes() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("job-complete", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.success(pollTarget(job), 100), Instant.now().plusSeconds(30));

        ScanJob completedJob = store.load("job-complete").orElseThrow();
        assertEquals(ScanJobStatus.SUCCEEDED, completedJob.getStatus());
        assertEquals(100, completedJob.getLastKnownProgress());
        assertNull(completedJob.getClaimOwnerId());
    }

    @Test
    void keepsRunningJobClaimedWhenPollFails() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("job-retry", ScanJobType.ACTIVE_SCAN, 3, "7");
        job.updateProgress(42);
        Instant originalClaimExpiresAt = job.getClaimExpiresAt();
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.failure(pollTarget(job), "Runtime status check failed: read timed out"), Instant.now().plusSeconds(30));

        ScanJob preservedJob = store.load("job-retry").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, preservedJob.getStatus());
        assertEquals("7", preservedJob.getZapScanId());
        assertEquals("Runtime status check failed: read timed out", preservedJob.getLastError());
        assertNull(preservedJob.getNextAttemptAt());
        assertEquals(42, preservedJob.getLastKnownProgress());
        assertEquals("node-a", preservedJob.getClaimOwnerId());
        assertEquals(originalClaimExpiresAt, preservedJob.getClaimExpiresAt());
    }

    @Test
    void clearsTransientPollErrorWhenRunningPollRecovers() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("job-recovered", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.failure(pollTarget(job), "status failed"), Instant.now().plusSeconds(30));

        ScanJob failedPollJob = store.load("job-recovered").orElseThrow();
        assertEquals("status failed", failedPollJob.getLastError());

        applier.applyPollResult(ScanJobPollResult.success(pollTarget(failedPollJob), 42), Instant.now().plusSeconds(30));

        ScanJob recoveredJob = store.load("job-recovered").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, recoveredJob.getStatus());
        assertEquals(42, recoveredJob.getLastKnownProgress());
        assertNull(recoveredJob.getLastError());
    }

    @Test
    void clearsTransientPollErrorWhenPollCompletes() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("job-completed-after-error", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.failure(pollTarget(job), "status failed"), Instant.now().plusSeconds(30));

        ScanJob failedPollJob = store.load("job-completed-after-error").orElseThrow();
        assertEquals("status failed", failedPollJob.getLastError());

        applier.applyPollResult(ScanJobPollResult.success(pollTarget(failedPollJob), 100), Instant.now().plusSeconds(30));

        ScanJob completedJob = store.load("job-completed-after-error").orElseThrow();
        assertEquals(ScanJobStatus.SUCCEEDED, completedJob.getStatus());
        assertNull(completedJob.getLastError());
        assertNull(completedJob.getClaimOwnerId());
    }

    @Test
    void ignoresStalePollResultAfterSameWorkerReclaimedRunningJob() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("job-stale-poll", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        Instant firstClaimAt = Instant.now().minusSeconds(90);
        job.claim("node-a", firstClaimAt, firstClaimAt.plusSeconds(30));
        ScanJobPollTarget staleTarget = pollTarget(job);
        Instant reclaimedAt = postgresNow().minusSeconds(5);
        job.claim("node-a", reclaimedAt, reclaimedAt.plusSeconds(60));
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.success(staleTarget, 100), Instant.now().plusSeconds(30));

        ScanJob unchangedJob = store.load("job-stale-poll").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, unchangedJob.getStatus());
        assertEquals(0, unchangedJob.getLastKnownProgress());
        assertEquals(reclaimedAt, unchangedJob.getClaimHeartbeatAt());
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void successfulStartResultsNeverReadOrRewriteTheSavedReceipt(ScanJobType type) {
        ScanJobStore store = mock(ScanJobStore.class);
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);
        ScanJobStartTarget target = new ScanJobStartTarget("job-7", type, Map.of(),
                new ScanJobClaimToken("node-a", "original-fence"));
        ScanJobStartResult success = ScanJobStartResult.success(target, "7");

        applier.applyStartResult(success);
        applier.applyStartResult(success);

        verifyNoInteractions(store);
    }

    @Test
    void pollPersistenceFailureDoesNotStopOrOverwriteAlreadySavedReceipt() {
        FailingUpdateScanJobStore store = new FailingUpdateScanJobStore();
        ScanJob runningJob = runningJob("job-poll-write-fails", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        ScanJob queuedJob = queuedClaimedJob("job-start-after-poll-failure", ScanJobType.SPIDER_SCAN, 2, "node-a");
        recordReceipt(queuedJob, "spider-orphan");
        store.upsertAll(List.of(runningJob, queuedJob));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        assertThrows(IllegalStateException.class, () ->
                applier.applyPollResult(ScanJobPollResult.success(pollTarget(runningJob), 100), Instant.now().plusSeconds(30)));
        applier.applyStartResult(new ScanJobStartResult(
                "job-start-after-poll-failure",
                ScanJobType.SPIDER_SCAN,
                ScanJobClaimToken.from(queuedJob),
                true,
                "spider-orphan",
                null
        ));

        assertEquals(ScanJobStatus.RUNNING, store.load("job-start-after-poll-failure").orElseThrow().getStatus());
    }

    @Test
    void acceptsResultAfterLeaseRenewalPreservesClaimFence() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("job-renewed-result", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        ScanJobPollTarget dispatchedTarget = pollTarget(job);
        store.upsertAll(List.of(job));
        Instant renewedAt = postgresNow();
        Instant renewedUntil = renewedAt.plusSeconds(90);
        store.renewClaims(
                "node-a",
                List.of("job-renewed-result"),
                renewedAt,
                renewedUntil
        );

        ScanJob renewedJob = store.load("job-renewed-result").orElseThrow();
        assertEquals(dispatchedTarget.claimToken(), ScanJobClaimToken.from(renewedJob));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.success(dispatchedTarget, 42), renewedAt.plusSeconds(30));

        ScanJob completedJob = store.load("job-renewed-result").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, completedJob.getStatus());
        assertEquals(42, completedJob.getLastKnownProgress());
        assertEquals(renewedUntil, completedJob.getClaimExpiresAt());
    }

    @Test
    void acceptsStartResultAfterLeaseRenewalPreservesClaimFence() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-renewed-start", ScanJobType.ACTIVE_SCAN, 3, "node-a");
        ScanJobClaimToken dispatchedToken = ScanJobClaimToken.from(job);
        store.upsertAll(List.of(job));
        Instant renewedAt = postgresNow();
        Instant renewedUntil = renewedAt.plusSeconds(90);
        store.renewClaims(
                "node-a",
                List.of("job-renewed-start"),
                renewedAt,
                renewedUntil
        );

        ScanJob renewedJob = store.load("job-renewed-start").orElseThrow();
        assertEquals(dispatchedToken, ScanJobClaimToken.from(renewedJob));

        recordReceipt(renewedJob, "active-renewed");
        store.upsertAll(List.of(renewedJob));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyStartResult(new ScanJobStartResult(
                "job-renewed-start",
                ScanJobType.ACTIVE_SCAN,
                dispatchedToken,
                true,
                "active-renewed",
                null
        ));

        ScanJob runningJob = store.load("job-renewed-start").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, runningJob.getStatus());
        assertEquals("active-renewed", runningJob.getZapScanId());
        assertEquals(renewedUntil, runningJob.getClaimExpiresAt());
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void busyDeferralsPreserveAttemptsAndFirstWaitTimeWhileUsingFamilyBackoff(ScanJobType type) {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-busy", type, 3, "node-a");
        job.incrementAttempts();
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = busyResultApplier(store, Duration.ofMinutes(3));
        long initialBackoffMs = type.isActiveFamily() ? 2000 : 1000;

        applier.applyStartResult(ScanJobStartResult.busy(startTarget(job), "Engine is busy"));

        ScanJob waitingJob = store.load(job.getId()).orElseThrow();
        Instant firstWaitAt = waitingJob.getBusyWaitStartedAt();
        assertEquals(ScanJobStatus.QUEUED, waitingJob.getStatus());
        assertEquals(1, waitingJob.getAttempts());
        assertEquals(1, waitingJob.getBusyWaitCount());
        assertNotNull(firstWaitAt);
        assertEquals(firstWaitAt.plusMillis(initialBackoffMs), waitingJob.getNextAttemptAt());
        assertEquals("Engine is busy", waitingJob.getLastError());
        assertNull(waitingJob.getClaimOwnerId());
        assertNull(waitingJob.getClaimFenceId());

        Instant beforeSecondResult = Instant.now();
        waitingJob.claim("node-a", beforeSecondResult, beforeSecondResult.plusSeconds(30));
        store.upsertAll(List.of(waitingJob));
        applier.applyStartResult(ScanJobStartResult.busy(startTarget(waitingJob), "Engine is still busy"));
        Instant afterSecondResult = Instant.now();

        ScanJob stillWaitingJob = store.load(job.getId()).orElseThrow();
        assertEquals(1, stillWaitingJob.getAttempts());
        assertEquals(2, stillWaitingJob.getBusyWaitCount());
        assertEquals(firstWaitAt, stillWaitingJob.getBusyWaitStartedAt());
        assertThat(stillWaitingJob.getNextAttemptAt()).isBetween(
                beforeSecondResult.plusMillis(initialBackoffMs * 2),
                afterSecondResult.plusMillis(initialBackoffMs * 2));
        assertNull(stillWaitingJob.getClaimOwnerId());
    }

    @Test
    void startAfterBusyDeferralConsumesOnlyTheRealAttemptAndClearsWaitingState() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-ready", ScanJobType.AJAX_SPIDER, 2, "node-a");
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = busyResultApplier(store, Duration.ofMinutes(3));
        applier.applyStartResult(ScanJobStartResult.busy(startTarget(job), "Engine is busy"));

        ScanJob waitingJob = store.load(job.getId()).orElseThrow();
        assertEquals(0, waitingJob.getAttempts());
        Instant now = Instant.now();
        waitingJob.claim("node-a", now, now.plusSeconds(30));
        recordReceipt(waitingJob, "ajax-spider:1");
        store.upsertAll(List.of(waitingJob));
        applier.applyStartResult(ScanJobStartResult.success(startTarget(waitingJob), "ajax-spider:1"));

        ScanJob startedJob = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, startedJob.getStatus());
        assertEquals(1, startedJob.getAttempts());
        assertEquals("ajax-spider:1", startedJob.getZapScanId());
        assertNull(startedJob.getBusyWaitStartedAt());
        assertEquals(0, startedJob.getBusyWaitCount());
        assertNull(startedJob.getNextAttemptAt());
        assertNull(startedJob.getLastError());
        assertEquals("node-a", startedJob.getClaimOwnerId());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 3000})
    void busyTimeoutFailsWithoutConsumingStartupAttempts(long maximumWaitMs) {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-timeout", ScanJobType.AJAX_SPIDER, 2, "node-a");
        job.incrementAttempts();
        if (maximumWaitMs > 0) {
            Instant now = Instant.now();
            job.markWaitingForEngine(now.minusSeconds(10), now, "Engine is busy");
            job.claim("node-a", now, now.plusSeconds(30));
        }
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = busyResultApplier(store, Duration.ofMillis(maximumWaitMs));

        applier.applyStartResult(ScanJobStartResult.busy(startTarget(job), "Engine is still busy"));

        ScanJob failedJob = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.FAILED, failedJob.getStatus());
        assertEquals(1, failedJob.getAttempts());
        assertThat(failedJob.getLastError()).contains("Engine busy wait timed out after " + maximumWaitMs + " ms",
                "Engine is still busy");
        assertNull(failedJob.getNextAttemptAt());
        assertNull(failedJob.getClaimOwnerId());
    }

    @Test
    void lateBusyResultDoesNotReviveCancelledJob() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-cancelled", ScanJobType.AJAX_SPIDER, 2, "node-a");
        ScanJobStartResult lateResult = ScanJobStartResult.busy(startTarget(job), "Engine is busy");
        job.markCancelled();
        store.upsertAll(List.of(job));

        busyResultApplier(store, Duration.ofMinutes(3)).applyStartResult(lateResult);

        ScanJob cancelledJob = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.CANCELLED, cancelledJob.getStatus());
        assertEquals(0, cancelledJob.getAttempts());
        assertNull(cancelledJob.getBusyWaitStartedAt());
        assertNull(cancelledJob.getNextAttemptAt());
    }

    @Test
    void pollDispatchedBeforeCancellationCannotCompletePendingCancellation() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("ajax-pending-poll", ScanJobType.AJAX_SPIDER, 2, "ajax-spider:1");
        ScanJobPollResult stalePoll = ScanJobPollResult.success(pollTarget(job), 100);
        Instant now = postgresNow();
        job.requestCancellation(now, now.plusSeconds(30));
        job.scheduleCancellationRetry(now.plusSeconds(1), "Stop not yet accepted");
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyPollResult(stalePoll, now.plusSeconds(60));

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, preserved.getStatus());
        assertTrue(preserved.isCancellationPending());
        assertEquals(now.plusSeconds(30), preserved.getCancelDeadlineAt());
        assertEquals("Stop not yet accepted", preserved.getLastError());
        assertEquals(0, preserved.getLastKnownProgress());
        assertEquals("node-a", preserved.getClaimOwnerId());
    }

    @Test
    void explicitBusyLaunchConfirmsCancellationWithoutSendingGlobalStop() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("ajax-cancel-rejected", ScanJobType.AJAX_SPIDER, 2, "node-a");
        ScanJobStartResult rejected = ScanJobStartResult.busy(startTarget(job), "scan_in_progress");
        Instant now = Instant.now();
        job.requestCancellation(now, now.plusSeconds(30));
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyStartResult(rejected);

        ScanJob cancelled = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isCancellationRequested());
        assertEquals(0, cancelled.getAttempts());
        assertNull(cancelled.getClaimOwnerId());
        assertNull(cancelled.getCancelNextAttemptAt());
    }

    @Test
    void ambiguousLaunchFailurePreservesCancellationAndAjaxReservation() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("ajax-cancel-ambiguous", ScanJobType.AJAX_SPIDER, 2, "node-a");
        ScanJobStartResult failed = ScanJobStartResult.failure(startTarget(job), "dispatch timed out");
        Instant now = postgresNow();
        job.beginLaunch(new ScanJob.LaunchAttempt("unknown-attempt", "controller", now, 0));
        job.markLaunchUnknown("dispatch timed out");
        job.requestCancellation(now, now.plusSeconds(30));
        ScanJob next = new ScanJob("ajax-next", ScanJobType.AJAX_SPIDER, Map.of(), now, 2);
        store.upsertAll(List.of(job, next));

        resultApplier(store, "node-a", 3, 2).applyStartResult(failed);

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, preserved.getStatus());
        assertTrue(preserved.isCancellationPending());
        assertEquals(now.plusSeconds(30), preserved.getCancelDeadlineAt());
        assertEquals(1, preserved.getAttempts());
        assertEquals("node-a", preserved.getClaimOwnerId());
        assertNull(preserved.getNextAttemptAt());
        assertThat(preserved.getLastError()).contains("dispatch timed out");
        assertTrue(store.claimQueuedJobs("node-b", now.plusSeconds(1), now.plusSeconds(60), 1, 3).isEmpty());
    }

    @Test
    void unconfirmedCancellationSurvivesPollingErrorsUntilStoppedIsObserved() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = runningJob("ajax-unconfirmed", ScanJobType.AJAX_SPIDER, 2, "ajax-spider:1");
        Instant now = Instant.now();
        job.requestCancellation(now.minusSeconds(40), now.minusSeconds(10));
        job.scheduleCancellationRetry(null, "Unable to confirm cancellation; scan may still be running");
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);
        ScanJobPollTarget poll = pollTarget(job);

        applier.applyPollResult(ScanJobPollResult.failure(poll, "status unavailable"), now.plusSeconds(60));

        ScanJob unconfirmed = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, unconfirmed.getStatus());
        assertTrue(unconfirmed.isCancellationRequested());
        assertFalse(unconfirmed.isCancellationPending());
        assertEquals("Unable to confirm cancellation; scan may still be running", unconfirmed.getLastError());
        assertEquals(1, unconfirmed.getCancelAttemptCount());

        applier.applyPollResult(ScanJobPollResult.success(poll, 100), now.plusSeconds(60));

        ScanJob cancelled = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isCancellationRequested());
        assertNull(cancelled.getLastError());
        assertNull(cancelled.getClaimOwnerId());
    }

    private void recordReceipt(ScanJob job, String scanId) {
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-" + job.getId(), "controller", Instant.now(), 0));
        job.markRunning(scanId);
    }

    private ScanJobPollTarget pollTarget(ScanJob job) {
        return new ScanJobPollTarget(job.getId(), job.getType(), job.getZapScanId(),
                ScanJobClaimToken.from(job), job.acceptanceOrigin());
    }

    private ScanJobStartTarget startTarget(ScanJob job) {
        return new ScanJobStartTarget(job.getId(), job.getType(), job.getParameters(), ScanJobClaimToken.from(job));
    }

    private ScanJobResultApplier busyResultApplier(PostgresScanJobStore store, Duration maximumWait) {
        return new ScanJobResultApplier(store, "node-a",
                new ScanJobClaimManager(store, "node-a", ScanJobClaimMetrics.noop()),
                new ScanJobRetryPolicy(3, 2000, 8000, 2),
                new ScanJobRetryPolicy(2, 1000, 4000, 2), maximumWait);
    }

    private ScanJobResultApplier resultApplier(
            ScanJobStore store,
            String workerNodeId,
            int activeMaxAttempts,
            int spiderMaxAttempts
    ) {
        ScanJobClaimManager claimManager = new ScanJobClaimManager(store, workerNodeId, ScanJobClaimMetrics.noop());
        return new ScanJobResultApplier(
                store,
                workerNodeId,
                claimManager,
                new ScanJobRetryPolicy(activeMaxAttempts, 0, 0, 1.0),
                new ScanJobRetryPolicy(spiderMaxAttempts, 0, 0, 1.0)
        );
    }

    private static Instant postgresNow() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private ScanJob runningJob(String id, ScanJobType type, int maxAttempts, String scanId) {
        Instant claimAt = postgresNow().minusSeconds(5);
        ScanJob job = new ScanJob(
                id,
                type,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"),
                Instant.parse("2026-05-06T00:00:00Z"),
                maxAttempts
        );
        job.incrementAttempts();
        job.markRunning(scanId);
        job.claim("node-a", claimAt, claimAt.plusSeconds(60));
        return job;
    }

    private ScanJob queuedClaimedJob(String id, ScanJobType type, int maxAttempts, String workerNodeId) {
        Instant claimAt = Instant.now().minusSeconds(5);
        ScanJob job = new ScanJob(
                id,
                type,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"),
                Instant.parse("2026-05-06T00:00:00Z"),
                maxAttempts
        );
        job.claim(workerNodeId, claimAt, claimAt.plusSeconds(60));
        return job;
    }

    private static class FailingUpdateScanJobStore extends PostgresScanJobStore {
        FailingUpdateScanJobStore() {
            super(TestPostgresJobStore.dataSource(), TestPostgresJobStore.defaultProperties(),
                    new tools.jackson.databind.ObjectMapper());
            TestPostgresJobStore.truncate();
        }
        @Override
        public Optional<ScanJob> updateClaimedJob(
                String jobId,
                ScanJobClaimToken claimToken,
                Instant now,
                UnaryOperator<ScanJob> updater
        ) {
            throw new IllegalStateException("durable write failed");
        }
    }
}
